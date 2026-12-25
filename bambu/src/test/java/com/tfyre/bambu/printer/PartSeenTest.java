package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PartSeenTest {

    private static final Instant START = Instant.parse("2026-12-16T03:21:00Z"); // an H2D print, 22:21 local

    private static PrintAiService.CheckRecord presence(final String printer, final Instant at, final boolean partThere, final String layer) {
        return new PrintAiService.CheckRecord(at, printer, "presence", "scheduled", null, partThere, OllamaService.Severity.OK,
                layer + ": Problems: none\nConfidence: 100\nReason: x", null, null);
    }

    private static PrintAiService.CheckRecord bed(final String printer, final Instant at) {
        return new PrintAiService.CheckRecord(at, printer, "bed-clear", "finish", null, true, OllamaService.Severity.OK,
                "Objects: none", null, 3.81);
    }

    @Test
    void thePartSeenAtLayer264CountsAsPrinted() {
        // newest first, as getHistory() returns it - the bed check that missed the part is newer
        final List<PrintAiService.CheckRecord> h = List.of(
                bed("H2D", Instant.parse("2026-12-16T08:40:00Z")),
                presence("H2D", Instant.parse("2026-12-16T08:26:33Z"), true, "Layer 264 of 284"),
                presence("H2D", Instant.parse("2026-12-16T08:06:35Z"), true, "Layer 245 of 284"));
        final Optional<String> seen = PrintHistoryService.partSeen(h, "H2D", START);
        assertTrue(seen.isPresent());
        assertTrue(seen.get().startsWith("at layer 264 of 284 ("), seen.get());
    }

    @Test
    void aClogTheLastPresenceCheckMissedIsStillEmpty() {
        final List<PrintAiService.CheckRecord> h = List.of(
                presence("H2D", Instant.parse("2026-12-16T08:26:33Z"), false, "Layer 264 of 284"),
                presence("H2D", Instant.parse("2026-12-16T08:06:35Z"), true, "Layer 245 of 284"));
        assertFalse(PrintHistoryService.partSeen(h, "H2D", START).isPresent());
    }

    @Test
    void anEarlierJobsOrAnotherPrintersCheckDoesNotCount() {
        final List<PrintAiService.CheckRecord> h = List.of(
                presence("P1S-3", Instant.parse("2026-12-16T08:26:33Z"), true, "Layer 200 of 255"),
                presence("H2D", Instant.parse("2026-12-16T00:11:13Z"), true, "Layer 233 of 382")); // before START
        assertFalse(PrintHistoryService.partSeen(h, "H2D", START).isPresent());
        assertFalse(PrintHistoryService.partSeen(h, "H2D", null).isPresent());
    }

    @Test
    void aShortJobWithNoPresenceCheckIsJudgedByTheBedCheckAlone() {
        assertEquals(Optional.empty(), PrintHistoryService.partSeen(List.of(bed("H2D", Instant.parse("2026-12-16T08:40:00Z"))), "H2D", START));
    }
}
