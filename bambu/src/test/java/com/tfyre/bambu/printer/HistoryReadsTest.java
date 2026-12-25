package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Showing a page must not wait for the history to finish saving: that froze the Overview for seconds. */
class HistoryReadsTest {

    @Test
    void pagesReadWhileASaveIsUnderWay() throws Exception {
        final PrintHistoryService history = new PrintHistoryService();
        final CountDownLatch saving = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        final Thread save = new Thread(() -> {
            synchronized (history) { // what a save holds
                saving.countDown();
                try {
                    done.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        save.start();
        try {
            assertTrue(saving.await(5, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                assertEquals(0, history.getJobs().size());
                assertEquals(0, history.getStats().size());
                assertEquals(0, history.getTodayStats().finished());
                assertTrue(history.running("P1S").isEmpty());
                assertTrue(history.runningOrder("P1S").isEmpty());
                assertTrue(history.inFlightShown("etsy", "1").isEmpty());
            });
        } finally {
            done.countDown();
            save.join(5000);
        }
    }
}
