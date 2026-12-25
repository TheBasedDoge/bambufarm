package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.printer.BambuConst.GCodeState;
import com.tfyre.bambu.printer.DispatchQueueService.StartVerdict;
import java.lang.reflect.Field;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Findings 1-3 of the 18 Dec 2026 review: the start check, and the last gate before a job is sent. */
class DispatchSafetyTest {

    // --- 1. A paused print is not a failed start --------------------------------------------------------------

    /** RUNNING at 20 s, PAUSE at 80 s, the check at 91 s: started, and the plate stays assigned. */
    @Test
    void aPrintPausedAtTheCheckStarted() {
        assertEquals(StartVerdict.STARTED, DispatchQueueService.judgeStart(GCodeState.PAUSE, true));
        // Even when history's 10 s poll missed the RUNNING moment, PAUSE itself says it began.
        assertEquals(StartVerdict.STARTED, DispatchQueueService.judgeStart(GCodeState.PAUSE, false));
    }

    @Test
    void aPrinterThatCantBeSeenIsNotAFailedStart() {
        assertEquals(StartVerdict.UNKNOWN, DispatchQueueService.judgeStart(GCodeState.OFFLINE, false));
        assertEquals(StartVerdict.UNKNOWN, DispatchQueueService.judgeStart(GCodeState.UNKNOWN, false));
        assertEquals(StartVerdict.UNKNOWN, DispatchQueueService.judgeStart(null, false));
    }

    /** Began and already ended (a short print, or one that failed early - onJobEnded's to retry, not ours). */
    @Test
    void aPrintThatBeganAndEndedStarted() {
        assertEquals(StartVerdict.STARTED, DispatchQueueService.judgeStart(GCodeState.FINISH, true));
        assertEquals(StartVerdict.STARTED, DispatchQueueService.judgeStart(GCodeState.FAILED, true));
    }

    @Test
    void anIdlePrinterThatNeverBeganDidNotStart() {
        assertEquals(StartVerdict.NOT_STARTED, DispatchQueueService.judgeStart(GCodeState.IDLE, false));
        // The FINISH left over from the PREVIOUS print is not evidence.
        assertEquals(StartVerdict.NOT_STARTED, DispatchQueueService.judgeStart(GCodeState.FINISH, false));
        assertEquals(StartVerdict.STARTED, DispatchQueueService.judgeStart(GCodeState.RUNNING, false));
        assertEquals(StartVerdict.STARTED, DispatchQueueService.judgeStart(GCodeState.PREPARE, false));
    }

    @Test
    void historyCountsOnlyPrintsThatBeganAfterTheCommand() throws Exception {
        final PrintHistoryService h = new PrintHistoryService();
        final Instant sent = Instant.parse("2026-12-18T20:00:00Z");
        assertFalse(h.startedSince("H2D", sent));

        jobs(h).add(job("H2D", sent.minusSeconds(3600), "Finished")); // the print before
        assertFalse(h.startedSince("H2D", sent));

        jobs(h).add(job("P1S", sent.plusSeconds(30), "Finished")); // another printer
        assertFalse(h.startedSince("H2D", sent));

        jobs(h).add(job("H2D", sent.plusSeconds(30), "Failed")); // began after the command, already ended
        assertTrue(h.startedSince("H2D", sent));
    }

    @Test
    void historyCountsAPrintUnderWay() throws Exception {
        final PrintHistoryService h = new PrintHistoryService();
        final Instant sent = Instant.parse("2026-12-18T20:00:00Z");
        running(h).put("H2D", new PrintHistoryService.RunningJob("a.3mf", OffsetDateTime.ofInstant(sent.plusSeconds(20),
                ZoneOffset.UTC), 0, "auto-start", null));
        assertTrue(h.startedSince("H2D", sent));
        assertFalse(h.startedSince("H2D", sent.plusSeconds(60)));
    }

    // --- 2/3. Everything checked before the bed check is checked again after it --------------------------------

    @Test
    void sendsOnlyWhenNothingChangedDuringTheBedCheck() {
        assertEquals(Optional.empty(), DispatchQueueService.stillEligible(true, true, false, 0, true, "P1S"));
    }

    @Test
    void aJobQueuedByHandDuringTheCheckStopsTheSend() {
        // Operator queues A during B's check: startNext would start A on B's verdict. B goes back to the pool.
        assertTrue(DispatchQueueService.stillEligible(true, true, false, 1, true, "P1S").orElseThrow()
                .contains("own queue"));
    }

    @Test
    void aHoldOrASwitchTurnedOffDuringTheCheckStopsTheSend() {
        assertTrue(DispatchQueueService.stillEligible(true, true, true, 0, true, "P1S").orElseThrow().contains("hold"));
        assertTrue(DispatchQueueService.stillEligible(false, true, false, 0, true, "P1S").orElseThrow().contains("master"));
        assertTrue(DispatchQueueService.stillEligible(true, false, false, 0, true, "P1S").orElseThrow().contains("auto-queue"));
        assertTrue(DispatchQueueService.stillEligible(true, true, false, 0, false, "P1S").orElseThrow().contains("ready"));
    }

    @Test
    void autoStartChecksItsSwitchesAgainAfterTheBedCheck() {
        assertEquals(Optional.empty(), AutoStartService.switchedOff(true, true, false, "P1P"));
        assertTrue(AutoStartService.switchedOff(true, true, true, "P1P").orElseThrow().contains("hold"));
        assertTrue(AutoStartService.switchedOff(false, true, false, "P1P").orElseThrow().contains("master"));
        assertTrue(AutoStartService.switchedOff(true, false, false, "P1P").orElseThrow().contains("P1P"));
    }

    /** The upload worker only sends the entry it was given if that very entry is still first. */
    @Test
    void anEntryRemovedOrReplacedDuringTheUploadIsNotSent() {
        final PrintQueueService.QueueEntry mine = entry("a.3mf");
        final PrintQueueService.QueueEntry equalCopy = entry("a.3mf");
        assertEquals(mine, equalCopy); // records compare by value...
        assertTrue(PrintQueueService.isFirst(List.of(mine, entry("b.3mf")), mine));
        assertFalse(PrintQueueService.isFirst(List.of(equalCopy), mine)); // ...the check doesn't
        assertFalse(PrintQueueService.isFirst(List.of(entry("b.3mf"), mine), mine));
        assertFalse(PrintQueueService.isFirst(List.of(), mine));
        assertFalse(PrintQueueService.isFirst(null, mine));
    }

    // -------------------------------------------------------------------------------------------------------------

    static PrintQueueService.QueueEntry entry(final String file) {
        return new PrintQueueService.QueueEntry(new BambuPrinter.CommandPPF(file, 1, false, false, false, false, false,
                List.of()), 10, GcodeSource.LIBRARY, null, null);
    }

    private static PrintHistoryService.PrintJob job(final String printer, final Instant started, final String result) {
        final OffsetDateTime s = OffsetDateTime.ofInstant(started, ZoneOffset.UTC);
        return new PrintHistoryService.PrintJob(printer, "x.3mf", s, s.plusMinutes(1), 60, result, 0, "auto-start", null);
    }

    @SuppressWarnings("unchecked")
    private static List<PrintHistoryService.PrintJob> jobs(final PrintHistoryService h) throws Exception {
        final Field f = PrintHistoryService.class.getDeclaredField("jobs");
        f.setAccessible(true);
        return (ArrayList<PrintHistoryService.PrintJob>) f.get(h);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, PrintHistoryService.RunningJob> running(final PrintHistoryService h) throws Exception {
        final Field f = PrintHistoryService.class.getDeclaredField("running");
        f.setAccessible(true);
        return (Map<String, PrintHistoryService.RunningJob>) f.get(h);
    }
}
