package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * "This print is still paused" - an urgent alert that repeats until the print is resumed or stopped.
 * <p>
 * 2026-12-23: P1P paused on an extrusion error minutes into an order's organizer. The one alert went out at 14:58 and
 * was missed; the print sat paused for more than 26 hours and nothing said so again.
 * <p>
 * First reminder {@link #AFTER} the pause began, then every {@link #REPEAT}, whatever paused it. Not inside the
 * bed-waiting quiet window (Automation page) - it is urgent (@here), so it goes out when the window ends instead.
 * When the pause began is kept in {@code data/bambu-paused.json}, so a restart does not start the wait over.
 */
@ApplicationScoped
public class PausedPrintService {

    static final Duration AFTER = Duration.ofMinutes(30);
    static final Duration REPEAT = Duration.ofHours(1);
    private static final String STORE_FILENAME = "bambu-paused.json";

    /** Epoch seconds. {@code reminded} is 0 until the first reminder. */
    public record Pause(long since, long reminded) {
    }

    /** One look at a printer: the pause to remember (null = not paused), and whether to remind now. */
    record Step(Pause pause, boolean remind) {
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    BambuPrinters printers;
    @Inject
    BedWaitingService bedWaiting;
    @Inject
    NotificationService notifications;
    @Inject
    PrintHistoryService history;
    @Inject
    PrintAiService ai;

    private final Map<String, Pause> paused = new HashMap<>();

    private Path path() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve(STORE_FILENAME);
    }

    @PostConstruct
    void load() {
        try {
            final Map<String, Pause> saved = JsonStore.read(mapper, path(), new TypeReference<Map<String, Pause>>() {
            }).value();
            if (saved != null) {
                paused.putAll(saved);
            }
        } catch (IOException ex) {
            Log.warnf("PausedPrintService: could not read %s: %s", path(), ex.getMessage());
        }
    }

    static Step step(final Pause known, final BambuConst.GCodeState state, final Instant now, final boolean quiet) {
        if (state == BambuConst.GCodeState.OFFLINE || state == BambuConst.GCodeState.UNKNOWN) {
            // Losing sight of a printer (every restart begins that way) says nothing about its print.
            return new Step(known, false);
        }
        if (state != BambuConst.GCodeState.PAUSE) {
            return new Step(null, false);
        }
        final long t = now.getEpochSecond();
        final Pause p = known == null ? new Pause(t, 0) : known;
        final boolean due = t - p.since() >= AFTER.toSeconds()
                && (p.reminded() == 0 || t - p.reminded() >= REPEAT.toSeconds());
        return due && !quiet ? new Step(new Pause(p.since(), t), true) : new Step(p, false);
    }

    @Scheduled(every = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void check() {
        final Instant now = Instant.now();
        final boolean quiet = bedWaiting.quiet(LocalTime.now());
        final Map<String, Pause> before = Map.copyOf(paused);
        final List<BambuPrinters.PrinterDetail> remind = new java.util.ArrayList<>();
        for (final BambuPrinters.PrinterDetail pd : printers.getPrintersDetail()) {
            final Step s = step(paused.get(pd.name()), pd.printer().getGCodeState(), now, quiet);
            if (s.pause() == null) {
                paused.remove(pd.name());
            } else {
                paused.put(pd.name(), s.pause());
            }
            if (s.remind()) {
                remind.add(pd);
            }
        }
        if (!before.equals(paused)) {
            try {
                JsonStore.write(mapper, path(), paused);
            } catch (IOException ex) {
                Log.errorf("PausedPrintService: could not write %s: %s", path(), ex.getMessage());
            }
        }
        // Last: a camera frame can take 10 s, and one printer's trouble must not keep another's reminder back.
        for (final BambuPrinters.PrinterDetail pd : remind) {
            try {
                notifications.notifyEvent("print_paused", pd.name(), message(pd, now), ai.getSnapshot(pd.name()).orElse(null));
            } catch (RuntimeException ex) {
                Log.errorf(ex, "PausedPrintService: %s: could not send the reminder: %s", pd.name(), ex.getMessage());
            }
        }
    }

    private String message(final BambuPrinters.PrinterDetail pd, final Instant now) {
        final BambuPrinter p = pd.printer();
        final long minutes = (now.getEpochSecond() - paused.get(pd.name()).since()) / 60;
        final String file = p.getSubtaskName().filter(s -> !s.isBlank())
                .or(() -> p.getLastPrintFile().filter(s -> !s.isBlank())).orElse("its print");
        final StringBuilder why = new StringBuilder();
        if (p.getPrintError() != 0) {
            HmsCodes.printError(p.getModel(), p.getPrintError()).ifPresent(e -> why.append("\n").append(e));
        }
        p.getActiveHmsErrors().forEach(e -> why.append("\n").append(e));
        return "%s is STILL PAUSED - %s has been waiting %s%s. Resume it or stop it; this repeats every hour until you do.%s"
                .formatted(pd.name(), file, DispatchQueueService.formatMinutes((int) minutes),
                        history.runningOrder(pd.name()).map(o -> " (" + o.label() + ")").orElse(""), why);
    }
}
