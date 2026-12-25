package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class StoppedByPersonTest {

    private static final Instant STARTED = Instant.parse("2026-12-11T04:14:17Z");

    @Test
    void theAppsStopButtonDuringTheJobIsAPersonsStop() {
        // 2026-12-10 23:15 local: Stop pressed on P1S 46 s into a duplicate organizer - it must not be retried
        assertTrue(PrintQueueService.stoppedByPerson(0, Optional.of(STARTED.plusSeconds(46)), STARTED, false));
    }

    @Test
    void aCancelFromThePrinterOrHandyIsAPersonsStop() {
        assertTrue(PrintQueueService.stoppedByPerson(PrintQueueService.PRINT_ERROR_CANCELLED, Optional.empty(), STARTED, false));
    }

    @Test
    void aStopFromAnEarlierJobDoesNotCount() {
        assertFalse(PrintQueueService.stoppedByPerson(0, Optional.of(STARTED.minusSeconds(3600)), STARTED, false));
    }

    @Test
    void aStopAfterTheFailureCheckPausedItIsStillAFailureToRetry() {
        assertFalse(PrintQueueService.stoppedByPerson(PrintQueueService.PRINT_ERROR_CANCELLED, Optional.of(STARTED.plusSeconds(900)),
                STARTED, true));
    }

    @Test
    void anOrdinaryFailureIsNotAStop() {
        assertFalse(PrintQueueService.stoppedByPerson(0x0300400D, Optional.empty(), STARTED, false));
    }
}
