package com.tfyre.bambu.printer;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Printers taken out of automatic work until a person says they are fixed - after a hardware fault, or by hand
 * ("clogged").
 * <p>
 * 2026-11-12: the H2D failed Auto Bed Leveling (0300-4002, eddy-current sensor alert 0300-2600) and auto-requeue
 * started the same job on it again six minutes later - the sensor was still dirty, so it failed the same way, and
 * that spent the job's one retry. A retry only helps when the cause might have gone away by itself (a tangle, a
 * blob, a flaky feed); a sensor, a motor or a homing failure needs hands.
 * <p>
 * 2026-11-22: the H2D sat held for nine days without anyone noticing - the hold showed only in an idle printer's
 * status line, a print started by hand hid it, and the release was the "Bed cleared" button. The same night P1P
 * clogged and its spools were unloaded just so nothing would start on it. So now: a hold is shown on every view
 * of the printer (printing or not), it is put on and taken off with its own Hold / Release hold buttons (and the
 * MCP hold_printer / release_printer tools), a held printer that starts printing raises one alert, and the
 * nightly digest lists the holds. "Bed cleared" no longer releases a hold - clearing a clogged printer's bed is not
 * the same as fixing it.
 * <p>
 * A held printer gets nothing from the dispatch pool or its own queue. Kept in {@code data/bambu-fault-holds.json}
 * so a restart does not quietly put a broken printer back to work.
 */
@ApplicationScoped
public class FaultHoldService {

    /**
     * @param reason what is wrong, in a few words ("clogged") or the fault text
     * @param since  ISO instant
     * @param kind   {@link #FAULT} (the app held it after a hardware fault), {@link #JAMS} (it kept jamming) or
     *               {@link #MANUAL}; null in holds written before 2026-11-22, which were all faults
     * @param by     who held it - a page, "MCP agent", or blank for the app itself
     */
    public record Hold(String reason, String since, String kind, String by) {

        @JsonIgnore
        public boolean manual() {
            return MANUAL.equals(kind);
        }

        /** Why it is held, by whom: "held by hand", "keeps jamming" or "hardware fault". */
        @JsonIgnore
        public String cause() {
            return manual() ? "held by hand" : JAMS.equals(kind) ? "keeps jamming" : "hardware fault";
        }

        /** "clogged" for a manual hold, "keeps jamming" or "hardware fault" for the app's own. */
        @JsonIgnore
        public String shortReason() {
            if (manual()) {
                return reason == null || reason.isBlank() ? "on hold" : reason;
            }
            return cause();
        }

        /** "since Nov 13" / "for 2h" - how long it has been held. */
        @JsonIgnore
        public String age() {
            try {
                final Instant at = Instant.parse(since);
                final Duration d = Duration.between(at, Instant.now());
                if (d.toHours() < 24) {
                    return "for " + DispatchQueueService.formatMinutes((int) Math.max(1, d.toMinutes()));
                }
                return "since " + SINCE.format(at.atZone(ZoneId.systemDefault()));
            } catch (RuntimeException ex) {
                return "";
            }
        }
    }

    public static final String FAULT = "fault";
    public static final String MANUAL = "manual";
    public static final String JAMS = "jams";
    private static final DateTimeFormatter SINCE = DateTimeFormatter.ofPattern("MMM d");

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    BambuPrinters printers;
    @Inject
    Instance<NotificationService> notifications;

    private final Map<String, Hold> holds = new ConcurrentHashMap<>();
    /**
     * Held printers already seen printing. The alert is for a print STARTED while held, once per print - not for
     * holding a printer mid-print, which is a deliberate "finish this, then nothing more".
     */
    private final Set<String> seenPrinting = ConcurrentHashMap.newKeySet();

    @PostConstruct
    void load() {
        final Path f = file();
        if (!Files.isRegularFile(f)) {
            return;
        }
        try {
            holds.putAll(mapper.readValue(f.toFile(), new TypeReference<Map<String, Hold>>() {
            }));
        } catch (IOException | RuntimeException ex) {
            Log.warnf("FaultHoldService: could not read %s: %s", f, ex.getMessage());
        }
    }

    /** The app's own hold after a hardware fault. */
    public void hold(final String printer, final String reason) {
        holds.put(printer, new Hold(reason, Instant.now().toString(), FAULT, ""));
        save();
        Log.warnf("FaultHoldService: %s held - %s", printer, reason);
    }

    /** The app's own hold on a printer that keeps jamming, which may well be in the middle of a print. */
    void holdForJams(final String printer, final String reason) {
        holds.put(printer, new Hold(reason, Instant.now().toString(), JAMS, ""));
        if (isPrinting(printer) || isPaused(printer)) {
            seenPrinting.add(printer);
        }
        save();
        Log.warnf("FaultHoldService: %s held - %s", printer, reason);
    }

    /** A person's hold ("clogged"). Replaces any hold already there. */
    public void holdManual(final String printer, final String reason, final String by) {
        final String r = reason == null || reason.isBlank() ? "on hold" : reason.strip();
        holds.put(printer, new Hold(r.length() > 80 ? r.substring(0, 80) : r, Instant.now().toString(), MANUAL,
                by == null ? "" : by));
        if (isPrinting(printer) || isPaused(printer)) {
            seenPrinting.add(printer);
        }
        save();
        Log.infof("FaultHoldService: %s held by hand (%s) - %s", printer, by, r);
    }

    public boolean isHeld(final String printer) {
        return holds.containsKey(printer);
    }

    public Optional<Hold> get(final String printer) {
        return Optional.ofNullable(holds.get(printer));
    }

    /** Every hold, printer name order. */
    public List<Map.Entry<String, Hold>> all() {
        return holds.entrySet().stream().sorted(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER)).toList();
    }

    /** "H2D (hardware fault, since Nov 13), P1P (clogged, for 2h)" - for the digest; empty when nothing is held. */
    public String describeAll() {
        return String.join(", ", all().stream()
                .map(e -> "%s (%s, %s)".formatted(e.getKey(), e.getValue().shortReason(), e.getValue().age()).replace(", )", ")"))
                .toList());
    }

    /** @return true when the printer was held */
    public boolean release(final String printer, final String by) {
        final Hold h = holds.remove(printer);
        if (h == null) {
            return false;
        }
        seenPrinting.remove(printer);
        save();
        Log.infof("FaultHoldService: %s released (%s)", printer, by);
        return true;
    }

    /**
     * A held printer that started printing - someone ran a job by hand, which usually means it is fixed and the
     * hold is forgotten. One alert per print. After a restart, a held printer already printing counts as started.
     */
    @Scheduled(every = "1m", delayed = "2m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void watchPrintingWhileHeld() {
        if (holds.isEmpty()) {
            return;
        }
        for (final Map.Entry<String, Hold> e : all()) {
            final String name = e.getKey();
            final Hold h = e.getValue();
            if (!isPrinting(name)) {
                // Paused, it is still the same print
                if (!isPaused(name)) {
                    seenPrinting.remove(name);
                }
                continue;
            }
            if (!seenPrinting.add(name)) {
                continue;
            }
            try {
                notifications.get().notifyEvent("fault_hold", name,
                        "%s is printing but still held (%s, %s), so it takes no order jobs. If it's fixed, press Release hold on it."
                                .formatted(name, h.shortReason(), h.age()));
            } catch (RuntimeException ex) {
                Log.debugf("FaultHoldService: alert failed: %s", ex.getMessage());
            }
        }
    }

    private boolean isPrinting(final String name) {
        return printers.getPrinter(name).map(p -> p.getGCodeState().isPrinting()).orElse(false);
    }

    private boolean isPaused(final String name) {
        return printers.getPrinter(name).map(p -> p.getGCodeState() == BambuConst.GCodeState.PAUSE).orElse(false);
    }

    private Path file() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve("bambu-fault-holds.json");
    }

    private synchronized void save() {
        final Path f = file();
        final Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), Map.copyOf(holds));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException ex) {
            Log.errorf("FaultHoldService: could not write %s: %s", f, ex.getMessage());
        }
    }
}
