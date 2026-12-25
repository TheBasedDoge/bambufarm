package com.tfyre.bambu.view;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** A slow page's log line names the place it was stuck in; a quick one's says nothing. */
class StallWatchTest {

    private static void waitsHere(final long ms) throws InterruptedException {
        Thread.sleep(ms);
    }

    @Test
    void namesThePlaceItWaitedIn() throws Exception {
        StallWatch.begin();
        waitsHere(1800);
        final String said = StallWatch.end();
        assertTrue(said.contains("StallWatchTest.waitsHere"), said);
    }

    @Test
    void saysNothingAboutAQuickOne() throws Exception {
        StallWatch.begin();
        waitsHere(20);
        assertEquals("", StallWatch.end());
        assertEquals("", StallWatch.end(), "nothing begun");
    }
}
