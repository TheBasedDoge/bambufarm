package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The digest's "Needs attention" rules, on the cases from the 2026-12-08 health check. */
class DigestAttentionTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-08T12:00:00-05:00");

    private static PrintHistoryService.PrintJob job(final String printer, final String file, final String ended,
            final long minutes, final String result) {
        final OffsetDateTime end = OffsetDateTime.parse(ended);
        return new PrintHistoryService.PrintJob(printer, file, end.minusMinutes(minutes), end, minutes * 60, result,
                0, null, null);
    }

    @Test
    void aJobFarSlowerThanItsFileUsuallyTakesIsNamed() {
        final List<PrintHistoryService.PrintJob> jobs = List.of(
                job("P1S-3", "Garden_Plant_Label.gcode.3mf", "2026-11-12T14:04:00-05:00", 296, "Finished"),
                job("P1S-3", "Garden_Plant_Label.gcode.3mf", "2026-11-19T16:31:00-05:00", 297, "Finished"),
                job("P1P", "Garden_Plant_Label.gcode.3mf", "2026-12-08T00:23:00-05:00", 965, "Finished"),
                // normal run, no flag
                job("P1S", "Kitchen_Spice_Rack.3mf", "2026-12-05T19:39:00-05:00", 355, "Finished"),
                job("P1S", "Kitchen_Spice_Rack.3mf", "2026-12-06T20:49:00-05:00", 354, "Finished"),
                job("P1S", "Kitchen_Spice_Rack.3mf", "2026-12-08T03:42:00-05:00", 354, "Finished"),
                // only one earlier run: not enough to know what is usual
                job("H2D", "Bird_House.gcode.3mf", "2026-12-06T03:30:00-05:00", 135, "Finished"),
                job("H2D", "Bird_House.gcode.3mf", "2026-12-07T21:35:00-05:00", 400, "Finished"));
        final List<String> out = DigestService.slowJobs(jobs, NOW.minusHours(24));
        assertEquals(List.of("P1P took 16h 5m for Garden_Plant_Label (usually 4h 56m) - check whether it sat paused"), out);
    }

    @Test
    void aSmallOverrunOnAShortPartStaysQuiet() {
        final List<PrintHistoryService.PrintJob> jobs = List.of(
                job("P1S", "Knob.gcode.3mf", "2026-12-01T10:00:00-05:00", 20, "Finished"),
                job("P1S", "Knob.gcode.3mf", "2026-12-02T10:00:00-05:00", 20, "Finished"),
                job("P1S", "Knob.gcode.3mf", "2026-12-08T10:00:00-05:00", 40, "Finished"));
        assertTrue(DigestService.slowJobs(jobs, NOW.minusHours(24)).isEmpty());
    }

    private static NotificationService.LogEntry err(final String printer, final String at, final String msg) {
        return new NotificationService.LogEntry(1, at, "error", printer, msg, false, "log only");
    }

    @Test
    void errorsOnTwoSeparateOccasionsAreNamedButOneRetryCycleIsNot() {
        final List<NotificationService.LogEntry> log = List.of(
                err("P1S-2", "2026-12-06T15:29:44-05:00", "Print error [0700-8011]: AMS filament ran out."),
                err("P1S-2", "2026-12-06T22:43:45-05:00", "Print error [0700-8006]: Unable to feed filament"),
                err("P1S-2", "2026-12-07T20:17:17-05:00", "Print error [0700-8006]: Unable to feed filament"),
                err("P1S-2", "2026-12-07T20:18:17-05:00", "Print error [0700-8006]: Unable to feed filament"),
                err("P1S-2", "2026-12-07T20:20:47-05:00", "Print error [0700-8006]: Unable to feed filament"),
                // one burst on another printer
                err("P1P", "2026-12-07T08:23:16-05:00", "Print error [0700-8007]: Extruding filament failed."),
                // outside the window
                err("H2D", "2026-12-01T08:00:00-05:00", "Print error [0300-4002]: x"),
                err("H2D", "2026-12-02T08:00:00-05:00", "Print error [0300-4002]: x"));
        final List<String> out = DigestService.repeatedErrors(log, NOW.minus(DigestService.ERROR_WINDOW));
        assertEquals(List.of("P1S-2 had printer errors on 2 separate occasions in 48h (0700-8006 ×4)"), out);
    }

    @Test
    void aHoldIsNamedOnceItIsADayOld() {
        final Instant now = Instant.parse("2026-12-08T17:00:00Z");
        final FaultHoldService.Hold old = new FaultHoldService.Hold("clog", "2026-12-03T05:50:00Z", FaultHoldService.MANUAL, "Automation");
        final FaultHoldService.Hold fresh = new FaultHoldService.Hold("clog", "2026-12-08T10:00:00Z", FaultHoldService.MANUAL, "Automation");
        assertEquals("P1S-3 has been held 5 days (clog)", DigestService.longHold("P1S-3", old, now).orElseThrow());
        assertTrue(DigestService.longHold("P1P", fresh, now).isEmpty());
    }
}
