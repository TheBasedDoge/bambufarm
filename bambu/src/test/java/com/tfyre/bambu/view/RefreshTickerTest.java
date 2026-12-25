package com.tfyre.bambu.view;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.UIDetachedException;
import com.vaadin.flow.server.Command;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A page that reads a lot must not be locked while it reads. */
class RefreshTickerTest {

    private final ScheduledExecutorService ses = Executors.newScheduledThreadPool(2);

    @AfterEach
    void stop() {
        ses.shutdownNow();
    }

    /** Stands in for the session lock: remembers whether it is held. */
    private static final class LockedUi extends UI {

        final AtomicBoolean locked = new AtomicBoolean();

        @Override
        public Future<Void> access(final Command command) {
            locked.set(true);
            try {
                command.execute();
            } finally {
                locked.set(false);
            }
            return null;
        }
    }

    @Test
    void readsWithThePageUnlockedAndDrawsWithItLocked() throws Exception {
        final LockedUi ui = new LockedUi();
        final CountDownLatch reading = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch drawn = new CountDownLatch(1);
        final AtomicBoolean lockedWhileDrawing = new AtomicBoolean();
        RefreshTicker.start(ses, ui, "test", Duration.ofSeconds(1), () -> {
            reading.countDown();
            await(release);
            return "farm";
        }, s -> {
            lockedWhileDrawing.set(ui.locked.get());
            drawn.countDown();
        });
        assertTrue(reading.await(5, TimeUnit.SECONDS));
        assertFalse(ui.locked.get(), "the page is locked while the data is read");
        assertEquals(1, drawn.getCount());
        release.countDown();
        assertTrue(drawn.await(5, TimeUnit.SECONDS));
        assertTrue(lockedWhileDrawing.get());
    }

    @Test
    void oneFailedReadDoesNotStopTheRefreshing() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final List<Integer> drawn = new CopyOnWriteArrayList<>();
        final CountDownLatch second = new CountDownLatch(1);
        RefreshTicker.start(ses, new LockedUi(), "test", Duration.ofSeconds(1), () -> {
            if (reads.incrementAndGet() == 1) {
                throw new IllegalStateException("a file was being replaced");
            }
            return reads.get();
        }, n -> {
            drawn.add(n);
            second.countDown();
        });
        assertTrue(second.await(5, TimeUnit.SECONDS));
        assertEquals(2, drawn.get(0));
    }

    /** The page's own clean-up never runs when the login has expired, so the refresh has to end by itself. */
    @Test
    void stopsWhenThePageIsGone() {
        final UI gone = new UI() {
            @Override
            public Future<Void> access(final Command command) {
                throw new UIDetachedException();
            }
        };
        final AtomicInteger reads = new AtomicInteger();
        final ScheduledFuture<?> drawing = RefreshTicker.start(ses, gone, "test", Duration.ofSeconds(1), reads::incrementAndGet, n -> { });
        final ScheduledFuture<?> plain = RefreshTicker.start(ses, gone, "test", Duration.ofSeconds(1), () -> { });
        for (int i = 0; i < 50 && !(drawing.isDone() && plain.isDone()); i++) {
            sleep(100);
        }
        assertTrue(drawing.isCancelled());
        assertTrue(plain.isCancelled());
        assertTrue(reads.get() <= 2, "it went on reading: " + reads.get());
    }

    @Test
    void namesTheSlowPart() {
        final RefreshTicker.Timings t = new RefreshTicker.Timings();
        assertEquals("nothing stands out", t.slowest());
        assertEquals(7, t.time("orders", () -> {
            sleep(60);
            return 7;
        }));
        t.time("profit", () -> {
            sleep(25);
            return 1;
        });
        t.time("quick", () -> 1);
        assertTrue(t.slowest().matches("orders \\d+ ms, profit \\d+ ms"), t.slowest());
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleep(final long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
