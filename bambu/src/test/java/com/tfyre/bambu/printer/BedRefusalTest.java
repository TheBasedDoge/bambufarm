package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class BedRefusalTest {

    private static final Instant T0 = Instant.parse("2026-12-11T21:54:56Z");

    @Test
    void aiSawEmptyButPixelRefusedIsDoubtful() {
        // P1P, 2026-12-11 23:38, word for word
        final String d = "Bed NOT clear - BLOCKED by pixel check (mean 6.37 > limit 6.0 (worst block 19.64, not gating)). "
                + "AI said: Objects: none\nConfidence: 100\nReason: The surface appears to have typical bed markings but no "
                + "distinct 3D printed objects are present.";
        assertTrue(DispatchQueueService.doubt(d).isPresent());
        assertTrue(DispatchQueueService.doubt(d).get().contains("pixel 6.37"), DispatchQueueService.doubt(d).get());
    }

    @Test
    void anObjectTheAiSawIsNotDoubtfulOnItsFace() {
        // P1S, 2026-12-12 16:08 - wrong, but it reads like any real part; the second occasion catches it instead
        assertFalse(DispatchQueueService.doubt("Objects: what looks like a partially printed round object\nConfidence: 1\n"
                + "Reason: There's a round shape rising above the bed surface").isPresent());
        assertFalse(DispatchQueueService.doubt("Bed NOT clear - BLOCKED by pixel check (mean 7.1 > limit 6.0). AI said: "
                + "Objects: an organizer\nConfidence: 0").isPresent());
        assertFalse(DispatchQueueService.doubt(null).isPresent());
    }

    @Test
    void retriesForTheSameWaitingJobAreOneOccasion() {
        DispatchQueueService.Refusals r = DispatchQueueService.next(null, T0);
        for (int i = 1; i <= 20; i++) {
            r = DispatchQueueService.next(r, T0.plus(Duration.ofMinutes(3L * i))); // every 3 min for an hour
        }
        assertEquals(1, r.occasions());
    }

    @Test
    void aRefusalAfterAQuietHourIsASecondOccasion() {
        // P1S: refused Dec 11 16:54, again Dec 12 16:08
        DispatchQueueService.Refusals r = DispatchQueueService.next(null, T0);
        r = DispatchQueueService.next(r, T0.plus(Duration.ofMinutes(23 * 60 + 14)));
        assertEquals(2, r.occasions());
        assertEquals(T0, r.first());
    }

    @Test
    void verdictIsOneShortLine() {
        assertEquals("Objects: a round object", DispatchQueueService.lastVerdict("Objects: a round object\nConfidence: 1\nReason: x"));
        assertEquals(140, DispatchQueueService.lastVerdict("x".repeat(300)).length());
    }
}
