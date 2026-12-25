package com.tfyre.bambu.view;

import io.quarkus.logging.Log;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Says what a slow page was waiting for. A page that takes over a second gets its thread looked at while it is still
 * stuck, and the log line that reports it names the place: knowing only that a page took 15 seconds (Printers,
 * 2026-12-22) says nothing about why.
 */
final class StallWatch {

    private static final long LOOK_AFTER_MS = 800;
    private static final long LOOK_EVERY_MS = 400;
    /** Something that never reported back, such as a page that failed to open, is let go of after this. */
    private static final long FORGET_AFTER_MS = 120_000;

    private static final class Watched {

        final long since = System.nanoTime();
        volatile String place;
        volatile int looks;
    }

    private static final Map<Thread, Watched> ACTIVE = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService LOOKER = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread t = new Thread(r, "page-stall-watch");
        t.setDaemon(true);
        return t;
    });

    static {
        LOOKER.scheduleWithFixedDelay(StallWatch::look, LOOK_EVERY_MS, LOOK_EVERY_MS, TimeUnit.MILLISECONDS);
    }

    private StallWatch() {
    }

    /** This thread starts on a page. */
    static void begin() {
        ACTIVE.put(Thread.currentThread(), new Watched());
    }

    /** Done: where it was seen waiting, as the end of a sentence, or "" when it was quick. */
    static String end() {
        final Watched w = ACTIVE.remove(Thread.currentThread());
        return w == null || w.place == null ? "" : ". Seen waiting in " + w.place;
    }

    private static void look() {
        try {
            ACTIVE.forEach((thread, w) -> {
                final long ms = (System.nanoTime() - w.since) / 1_000_000;
                if (ms > FORGET_AFTER_MS) {
                    ACTIVE.remove(thread, w);
                } else if (ms > LOOK_AFTER_MS) {
                    final String place = place(thread.getStackTrace());
                    if (!place.isEmpty() && (w.place == null || !w.place.contains(place)) && w.looks++ < 3) {
                        w.place = w.place == null ? place : w.place + "; then " + place;
                    }
                }
            });
        } catch (RuntimeException ex) {
            Log.debugf("StallWatch: %s", ex.getMessage()); // an exception out of here would end the watching
        }
    }

    /** The innermost places in this app's own code, with what it had called: "LibraryFileInfo.look:118 (stat0) < FilesView.card:631". */
    static String place(final StackTraceElement[] stack) {
        final List<StackTraceElement> ours = Arrays.stream(stack)
                .filter(e -> e.getClassName().startsWith("com.tfyre.") && !e.getClassName().contains("_Subclass")
                        && !e.getClassName().contains("_ClientProxy") && !e.getClassName().equals(StallWatch.class.getName()))
                .limit(3).toList();
        if (ours.isEmpty()) {
            return "";
        }
        final StringBuilder s = new StringBuilder();
        for (final StackTraceElement e : ours) {
            s.append(s.isEmpty() ? "" : " < ").append(e.getClassName().substring(e.getClassName().lastIndexOf('.') + 1))
                    .append('.').append(e.getMethodName()).append(':').append(e.getLineNumber());
            if (e == ours.get(0) && e != stack[0]) {
                s.append(" (").append(stack[0].getMethodName()).append(')');
            }
        }
        return s.toString();
    }
}
