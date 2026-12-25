package com.tfyre.bambu.view;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.UIDetachedException;
import io.quarkus.logging.Log;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The once-a-second live refresh every page runs, done so that one slow tick cannot hold up the app.
 * <p>
 * A page's refresh runs inside {@code ui.access}, i.e. with the browser session locked - and Vaadin runs a queued
 * access task on whichever thread next unlocks the session, which can be the web server's I/O thread (seen in the
 * logs on 2026-10-10: the Automation page's refresh stuck on a slow disk check froze every request for up to 67 s).
 * So:
 * <ul>
 * <li>fixed delay, not fixed rate: a tick that overruns does not leave the next ones queued up behind it;</li>
 * <li>at most one tick waiting for the session: while the last one hasn't run yet (slow browser, busy session),
 * new ones are skipped instead of piling up;</li>
 * <li>every tick is timed, and one slower than {@link #SLOW_MS} is logged with the page's name - at most once a
 * minute per page - so slowness shows up in the log as a page name instead of a feeling.</li>
 * </ul>
 */
public final class RefreshTicker {

    public static final long SLOW_MS = 250;
    private static final long WARN_EVERY_MS = 60_000;
    private static final Map<String, Long> lastWarn = new ConcurrentHashMap<>();

    private RefreshTicker() {
    }

    /**
     * Ends the refresh of a page that is gone. Its own onDetach can't be relied on: when the login has expired, the
     * role check on the view refuses that call too, and the page went on reading the farm every second until a restart.
     */
    private static void stop(final ScheduledFuture<?> refresh) {
        if (refresh != null) { // null only on the very first tick; the next one ends it
            refresh.cancel(false);
        }
    }

    public static ScheduledFuture<?> start(final ScheduledExecutorService ses, final UI ui, final String page,
            final Duration interval, final Runnable tick) {
        final AtomicBoolean waiting = new AtomicBoolean();
        final long period = Math.max(1000, interval.toMillis());
        final AtomicReference<ScheduledFuture<?>> self = new AtomicReference<>();
        final ScheduledFuture<?> future = ses.scheduleWithFixedDelay(() -> {
            if (!waiting.compareAndSet(false, true)) {
                return;
            }
            try {
                ui.access(() -> {
                    final long started = System.nanoTime();
                    StallWatch.begin();
                    try {
                        tick.run();
                    } finally {
                        waiting.set(false);
                        report(page, "refresh", (System.nanoTime() - started) / 1_000_000);
                    }
                });
            } catch (UIDetachedException ex) {
                waiting.set(false);
                stop(self.get());
            } catch (RuntimeException ex) {
                waiting.set(false);
                Log.warnf("RefreshTicker: %s: could not schedule a refresh: %s", page, ex.getMessage());
            }
        }, 0, period, TimeUnit.MILLISECONDS);
        self.set(future);
        return future;
    }

    /**
     * The same, for a page with a lot to read: {@code gather} runs first, on the timer's own thread with nothing
     * locked, and only {@code draw} holds the session. Services save to disk while they hold the lock their readers
     * need, so a page that read them inside {@link UI#access} froze for as long as the slowest save or print start
     * (up to 6 s on the Overview, 2026-12-21).
     */
    public static <T> ScheduledFuture<?> start(final ScheduledExecutorService ses, final UI ui, final String page,
            final Duration interval, final Supplier<T> gather, final Consumer<T> draw) {
        final AtomicBoolean waiting = new AtomicBoolean();
        final long period = Math.max(1000, interval.toMillis());
        final AtomicReference<ScheduledFuture<?>> self = new AtomicReference<>();
        final ScheduledFuture<?> future = ses.scheduleWithFixedDelay(() -> {
            if (!waiting.compareAndSet(false, true)) {
                return;
            }
            try {
                final T data = gather.get();
                ui.access(() -> {
                    final long started = System.nanoTime();
                    StallWatch.begin();
                    try {
                        draw.accept(data);
                    } finally {
                        waiting.set(false);
                        report(page, "refresh", (System.nanoTime() - started) / 1_000_000);
                    }
                });
            } catch (UIDetachedException ex) {
                waiting.set(false);
                stop(self.get());
            } catch (RuntimeException ex) {
                // One bad read must not end the schedule: an exception out of here would stop the page for good
                waiting.set(false);
                Log.warnf(ex, "RefreshTicker: %s: could not refresh: %s", page, ex.getMessage());
            }
        }, 0, period, TimeUnit.MILLISECONDS);
        self.set(future);
        return future;
    }

    /** How long each part of a {@code gather} took, so the log can say which one was slow. Used by one thread. */
    public static final class Timings {

        private final Map<String, Long> millis = new LinkedHashMap<>();
        private final long started = System.nanoTime();

        public <T> T time(final String part, final Supplier<T> read) {
            final long from = System.nanoTime();
            try {
                return read.get();
            } finally {
                millis.merge(part, (System.nanoTime() - from) / 1_000_000, Long::sum);
            }
        }

        /** Logs the slow parts when the whole took over {@link #SLOW_MS}; at most once a minute per page. */
        public void report(final String page) {
            final long total = (System.nanoTime() - started) / 1_000_000;
            if (total >= SLOW_MS && due(page + "data")) {
                Log.infof("Slow page data: %s took %d ms to read (in the background, the page stays usable): %s", page, total, slowest());
            }
        }

        /** "orders 1200 ms, profit 80 ms" - the parts that took at least 20 ms, slowest first. */
        String slowest() {
            final String s = millis.entrySet().stream().filter(e -> e.getValue() >= 20)
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .map(e -> e.getKey() + " " + e.getValue() + " ms").collect(java.util.stream.Collectors.joining(", "));
            return s.isEmpty() ? "nothing stands out" : s;
        }
    }

    private static boolean due(final String key) {
        final long now = System.currentTimeMillis();
        final Long last = lastWarn.get(key);
        if (last != null && now - last < WARN_EVERY_MS) {
            return false;
        }
        lastWarn.put(key, now);
        return true;
    }

    /** Logs a slow page build or refresh; quiet below {@link #SLOW_MS}. */
    public static void report(final String page, final String what, final long millis) {
        final String waiting = StallWatch.end();
        if (millis < SLOW_MS) {
            return;
        }
        if (!due(page + what)) {
            return;
        }
        Log.warnf("Slow page %s: %s took %d ms (the app waits on this; anything over %d ms is logged, once a minute per page)%s",
                what, page, millis, SLOW_MS, waiting);
    }

    /** A page is about to be built on this thread; {@link #report} ends it. */
    public static void building() {
        StallWatch.begin();
    }

    /** "Dashboard" for a CDI subclass such as Dashboard_Subclass. */
    public static String pageName(final Object view) {
        final String name = view.getClass().getSimpleName();
        final int cut = name.indexOf('_');
        return cut > 0 ? name.substring(0, cut) : name;
    }
}
