package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** A farm without Ollama asks for the bed, with the button that is really on the page, and never mentions AI. */
class AutoStartWithoutAiTest {

    @Test
    void aFinishedPrintAsksForBedCleared() {
        for (final BambuConst.GCodeState state : new BambuConst.GCodeState[]{BambuConst.GCodeState.FINISH, BambuConst.GCodeState.FAILED}) {
            final AutoStartService.BedRequest ask = AutoStartService.bedRequest(state, false, 1);
            assertTrue(ask.status().contains("press Bed cleared"), ask.status());
            assertEquals("Take the part off the bed and press Bed cleared to start the next print (1 job waiting)", ask.message());
        }
    }

    @Test
    void withoutABedClearedButtonItAsksForStartNext() {
        // Marked earlier (the pass ran out), or just switched on: neither shows the Bed cleared button
        assertTrue(AutoStartService.bedRequest(BambuConst.GCodeState.FINISH, true, 2).message().contains("press Start next"));
        assertTrue(AutoStartService.bedRequest(BambuConst.GCodeState.IDLE, false, 2).message().endsWith("(2 jobs waiting)"));
    }

    @Test
    void neverPresentsTheMissingAiAsAProblem() {
        for (final BambuConst.GCodeState state : BambuConst.GCodeState.values()) {
            for (final boolean marked : new boolean[]{true, false}) {
                final AutoStartService.BedRequest ask = AutoStartService.bedRequest(state, marked, 1);
                assertFalse((ask.status() + ask.message()).matches("(?s).*(\\bAI\\b|Ollama|paused|unavailable).*"), ask.toString());
            }
        }
    }

    @Test
    void waitingOrdersSayWhatToDo() {
        assertTrue(DispatchQueueService.sendByHand(1).startsWith("1 order job is waiting for you: pick a printer under \"Send to\""));
        assertTrue(DispatchQueueService.clearABed(1).startsWith("1 order job is waiting for a clear bed: press Bed cleared"));
        assertTrue(DispatchQueueService.sendByHand(2).startsWith("2 order jobs are waiting"));
    }
}
