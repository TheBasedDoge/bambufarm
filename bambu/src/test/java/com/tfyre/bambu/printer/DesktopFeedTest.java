package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.security.DesktopFeedServletAccess;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class DesktopFeedTest {

    @Test
    void feedHasOneRecordPerLineAndNoStraySeparators() {
        final OffsetDateTime now = OffsetDateTime.parse("2026-12-10T15:49:03-05:00");
        final List<DesktopFeedService.Row> rows = List.of(
                new DesktopFeedService.Row("P1S-1", FarmStatusService.Tone.OK, "PRINTING", "Pen|tray", 42, 75, "Pen|tray · free in 1h 15m"),
                new DesktopFeedService.Row("H2D", FarmStatusService.Tone.QUIET, "IDLE", "", 0, 0, "Free · nothing queued"));
        final List<NotificationService.LogEntry> alerts = List.of(new NotificationService.LogEntry(1, "2026-12-10T20:10:00Z",
                "failure_detected", "P1S-2", "**Spaghetti** on\nP1S-2", false, ""));
        final String out = DesktopFeedService.format(now, FarmStatusService.Tone.OK, "Next free: P1S-1 in 1h · 3 waiting",
                new DesktopFeedService.Orders(5, 1, 2, 1), 3, 7, 1, 1, rows, alerts);
        final String[] lines = out.split("\n");
        assertEquals("v|1", lines[0]);
        assertEquals("time|15:49|2026-12-10T15:49:03-05:00", lines[1]);
        assertEquals("farm|OK|Next free: P1S-1 in 1h · 3 waiting", lines[2]);
        assertEquals("stats|5|1|2|1|3|7|1|1", lines[3]);
        assertEquals("p|P1S-1|OK|PRINTING|Pen/tray|42|75|Pen/tray · free in 1h 15m||-1", lines[4]);
        assertEquals("p|H2D|QUIET|IDLE||0|0|Free · nothing queued||-1", lines[5]);
        assertEquals("a|15:10|P1S-2|failure_detected|Spaghetti on P1S-2", lines[6]);
        assertEquals("end", lines[7]);
    }

    @Test
    void traysListEveryUnitSlotThenTheExternalSpool() {
        // unit 0: slots 0 and 2 loaded (2 without a colour yet); unit 1: slot 5; external spool, printing from slot 5
        final DesktopFeedService.Trays t = DesktopFeedService.trays(
                java.util.Map.of(0, "PLA", 2, "PETG", 5, "ASA", BambuConst.AMS_TRAY_VIRTUAL, "TPU"),
                java.util.Map.of(0, "FF0000FF", 5, "00aa11FF", BambuConst.AMS_TRAY_VIRTUAL, "000000FF"), 5);
        assertEquals("FF0000,-,?,-,-,00AA11,-,-,x000000", t.list());
        assertEquals(5, t.active());
        assertEquals(8, DesktopFeedService.trays(java.util.Map.of(0, "PLA", 2, "PETG", 5, "ASA", BambuConst.AMS_TRAY_VIRTUAL, "TPU"),
                java.util.Map.of(), BambuConst.AMS_TRAY_VIRTUAL).active());
        assertEquals(new DesktopFeedService.Trays("", -1), DesktopFeedService.trays(java.util.Map.of(), java.util.Map.of(), 3));
    }

    @Test
    void jobNamesLoseTheirExtensions() {
        assertEquals("Desk V2 Organizer", DesktopFeedService.jobName("Desk V2 Organizer.gcode.3mf"));
        assertEquals("Lamp plate", DesktopFeedService.jobName("Lamp plate.3mf"));
        assertEquals("Spool", DesktopFeedService.jobName("Spool.gcode"));
    }

    @Test
    void longFieldsAreCut() {
        assertEquals("abcdefg...", DesktopFeedService.clean("abcdefghijklmnop", 10));
        assertEquals("", DesktopFeedService.clean(null, 10));
    }

    @Test
    void onlyTheRightBearerTokenIsAllowed() {
        final String token = "0123456789abcdef0123456789abcdef";
        assertTrue(DesktopFeedServletAccess.allowed("Bearer " + token, token));
        assertTrue(DesktopFeedServletAccess.allowed("bearer " + token + " ", token));
        assertFalse(DesktopFeedServletAccess.allowed("Bearer " + token + "x", token));
        assertFalse(DesktopFeedServletAccess.allowed(token, token));
        assertFalse(DesktopFeedServletAccess.allowed(null, token));
    }
}
