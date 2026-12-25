package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.model.BambuMessage;
import com.tfyre.bambu.model.Print;
import com.tfyre.bambu.printer.BambuConst.GCodeState;
import com.tfyre.bambu.printer.BedClearService.Look;
import com.tfyre.bambu.printer.BedClearService.Mark;
import com.tfyre.bambu.printer.BedClearService.Verdict;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** "Bed cleared" across app restarts and lost connections. */
class BedClearRestartTest {

    private static final long MARKED = 1_000_000;
    private static final long SEEN = MARKED + 3600;
    private static final Mark MARK = new Mark(MARKED, SEEN, "bracket", "500");

    @TempDir
    Path dir;

    private GCodeState state = GCodeState.FINISH;
    private boolean reported = true;
    private String job = "bracket";
    private Optional<BambuPrinter.Message> full = Optional.empty();

    // --- the rule -------------------------------------------------------------------------------------------------

    @Test
    void aShortRestartKeepsTheMark() {
        assertEquals(Verdict.KEEP, after(120, look(GCodeState.FINISH, "bracket", "", 0)));
        assertEquals(Verdict.KEEP, after(120, look(GCodeState.FAILED, "bracket", "500", 120)));
    }

    @Test
    void nothingIsDecidedBeforeThePrinterHasReported() {
        assertEquals(Verdict.WAIT, after(120, new Look(GCodeState.IDLE, false, "", "", null)));
        assertEquals(Verdict.WAIT, after(120, look(GCodeState.OFFLINE, "bracket", "", 0)));
        assertEquals(Verdict.WAIT, after(120, look(GCodeState.FINISH, "", "", 0)));
    }

    @Test
    void anotherPrintDropsIt() {
        assertEquals(Verdict.DROP, after(120, look(GCodeState.RUNNING, "bracket", "", 0)));
        assertEquals(Verdict.DROP, after(120, look(GCodeState.PAUSE, "bracket", "", 0)));
        assertEquals(Verdict.DROP, after(120, look(GCodeState.FINISH, "organizer", "", 0)));
        assertEquals(Verdict.DROP, after(120, look(GCodeState.FINISH, "bracket", "900", 120)));
    }

    /** The same file printed again while the app was down: only the start time tells. */
    @Test
    void afterALongOutageOnlyTheSamePrintKeepsIt() {
        assertEquals(Verdict.WAIT, after(7200, look(GCodeState.FINISH, "bracket", "", 0)));
        assertEquals(Verdict.KEEP, after(7200, look(GCodeState.FINISH, "bracket", "500", 7200)));
        assertEquals(Verdict.DROP, after(7200, look(GCodeState.FINISH, "bracket", "900", 7200)));
        assertEquals(Verdict.DROP, after(7200, look(GCodeState.FINISH, "bracket", "", 7200)));
        assertEquals(Verdict.DROP, BedClearService.decide(new Mark(MARKED, SEEN, "bracket", ""),
                look(GCodeState.FINISH, "bracket", "900", 7200), Instant.ofEpochSecond(SEEN + 7200)));
    }

    /** Full statuses come every 10 minutes, so the last one can still be from the print before the marked one. */
    @Test
    void aStatusFromBeforeTheMarkSaysNothingAboutTheStart() {
        final Look old = new Look(GCodeState.FINISH, true, "bracket", "100", Instant.ofEpochSecond(MARKED - 60));
        assertEquals(Verdict.KEEP, after(10, old));
        assertEquals(Verdict.WAIT, after(7200, old));
    }

    // --- the service ----------------------------------------------------------------------------------------------

    @Test
    void theMarkSurvivesARestartButTheCameraCheckIsBack() {
        final BedClearService before = newApp();
        assertTrue(before.markCleared("P1", "test"));
        assertTrue(before.isCleared("P1"));
        assertTrue(before.hasPass("P1"));

        reported = false;
        final BedClearService after = newApp();
        after.check();
        assertFalse(after.isCleared("P1"));
        reported = true;
        after.check();
        assertTrue(after.isCleared("P1"));
        assertFalse(after.hasPass("P1"));
    }

    @Test
    void aPrintSeenByTheAppIsForgottenOnDiskToo() {
        final BedClearService app = newApp();
        app.markCleared("P1", "test");
        state = GCodeState.RUNNING;
        assertFalse(app.isCleared("P1"));
        app.check();
        state = GCodeState.FINISH;
        final BedClearService after = newApp();
        after.check();
        assertFalse(after.isCleared("P1"));
    }

    @Test
    void anotherPrintWhileTheAppWasDownDropsIt() {
        newApp().markCleared("P1", "test");
        job = "organizer";
        final BedClearService after = newApp();
        after.check();
        assertFalse(after.isCleared("P1"));
    }

    @Test
    void theStartTimeIsLearnedAfterTheMark() {
        final BedClearService app = newApp();
        app.markCleared("P1", "test");
        full = Optional.of(status("500", OffsetDateTime.now().plusSeconds(5)));
        app.check();
        assertTrue(app.isCleared("P1"));
        full = Optional.of(status("900", OffsetDateTime.now().plusSeconds(6)));
        final BedClearService after = newApp();
        after.check();
        assertFalse(after.isCleared("P1"));
    }

    private static Verdict after(final long gap, final Look look) {
        return BedClearService.decide(MARK, look, Instant.ofEpochSecond(SEEN + gap));
    }

    /** @param fullAfter seconds after the printer was last seen that its full status came, 0 for none */
    private static Look look(final GCodeState state, final String job, final String start, final long fullAfter) {
        return new Look(state, true, job, start, fullAfter == 0 ? null : Instant.ofEpochSecond(SEEN + fullAfter));
    }

    private static BambuPrinter.Message status(final String start, final OffsetDateTime at) {
        return new BambuPrinter.Message(at.withOffsetSameInstant(ZoneOffset.UTC),
                BambuMessage.newBuilder().setPrint(Print.newBuilder().setGcodeStartTime(start)).build(), "");
    }

    private BedClearService newApp() {
        final BedClearService s = new BedClearService();
        s.mapper = new ObjectMapper();
        s.config = (BambuConfig) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{BambuConfig.class},
                (p, m, a) -> dir.resolve("bambu-maintenance.json").toString());
        final BambuPrinter printer = (BambuPrinter) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{BambuPrinter.class}, (p, m, a) -> switch (m.getName()) {
                    case "getGCodeState" -> state;
                    case "hasReportedState" -> reported;
                    case "getReportedJob" -> reported ? Optional.of(job) : Optional.empty();
                    case "getFullStatus" -> full;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        s.printers = (BambuPrinters) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{BambuPrinters.class},
                (p, m, a) -> Optional.of(printer));
        s.load();
        return s;
    }
}
