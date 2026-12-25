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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "I have cleared that bed" - a person's word, taken for one print.
 * <p>
 * Two things follow from pressing the button (Overview tile, or the link on an alert):
 * <ul>
 * <li><b>The outline goes.</b> A printer stays FINISH or FAILED until its next job starts, long after the part
 * is off the plate; the printer has no way to know the bed was cleared, so the wall display kept a green or red
 * outline on a machine that needed nothing. The mark lasts until the printer next prints.</li>
 * <li><b>The next automatic start skips the camera check, once.</b> The AI gate exists to answer "is the bed
 * clear" when nobody is looking. Someone who just took the part off has answered it better than the model can,
 * and should not then wait out a post-print hold and a 20-40 second check. Valid for {@link #VALID}; after
 * that, or once it has been used, the gate applies again exactly as before.</li>
 * </ul>
 * The mark survives a restart ({@code data/bambu-bed-cleared.json}); the pass does not, so the camera check is back
 * after one. A mark is dropped when the printer may have printed while the app could not see it - see {@link #decide}.
 */
@ApplicationScoped
public class BedClearService {

    /** How long a hand-clear lets the next automatic start through without a camera check. */
    public static final Duration VALID = Duration.ofMinutes(30);

    /**
     * No print fits in a gap this short: heating and levelling alone take most of it. After a longer one the mark
     * stays only if the printer says its last print is still the same one.
     */
    static final Duration SHORT_GAP = Duration.ofMinutes(10);
    private static final Duration SAVE_EVERY = Duration.ofMinutes(1);
    private static final String STORE_FILENAME = "bambu-bed-cleared.json";

    /**
     * A bed marked clear. Epoch seconds.
     *
     * @param at    when it was marked
     * @param seen  when the printer was last seen not printing
     * @param job   the printer's name for its last print, empty when it gave none
     * @param start when the printer says that print began, empty until a full status after the mark says so
     */
    public record Mark(long at, long seen, String job, String start) {
    }

    /** What a printer says about its last print. {@code fullAt}: when its last full status came, null for none yet. */
    record Look(BambuConst.GCodeState state, boolean reported, String job, String start, Instant fullAt) {
    }

    enum Verdict {
        KEEP, DROP, WAIT
    }

    @Inject
    BambuPrinters printers;
    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;

    /** Told the printer's name when a person says they cleared its bed (not for an agent's mark). */
    private final java.util.List<java.util.function.Consumer<String>> onHandCleared = new java.util.concurrent.CopyOnWriteArrayList<>();

    public void onHandCleared(final java.util.function.Consumer<String> listener) {
        onHandCleared.add(listener);
    }

    /** Marked clear and not printed since. Drives the display only. */
    private final Map<String, Mark> cleared = new ConcurrentHashMap<>();
    /** Marks known to hold. One read back after a restart is not shown until the printer has been looked at. */
    private final Set<String> confirmed = ConcurrentHashMap.newKeySet();
    private Instant savedAt = Instant.EPOCH;
    /** Set when {@link #isCleared} forgets a mark: the next {@link #check} takes it out of the file too. */
    private volatile boolean forgotten;
    /** One-shot pass for the bed gate. Removed when used. */
    private final Map<String, Instant> pass = new ConcurrentHashMap<>();

    private Path path() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve(STORE_FILENAME);
    }

    @PostConstruct
    void load() {
        try {
            final Map<String, Mark> saved = JsonStore.read(mapper, path(), new TypeReference<Map<String, Mark>>() {
            }).value();
            if (saved != null) {
                cleared.putAll(saved);
            }
        } catch (IOException ex) {
            Log.warnf("BedClearService: could not read %s: %s", path(), ex.getMessage());
        }
    }

    private synchronized void save() {
        try {
            JsonStore.write(mapper, path(), Map.copyOf(cleared));
            savedAt = Instant.now();
        } catch (IOException ex) {
            Log.errorf("BedClearService: could not write %s: %s", path(), ex.getMessage());
        }
    }

    private static boolean differ(final String a, final String b) {
        return !a.isEmpty() && !b.isEmpty() && !a.equals(b);
    }

    /** Whether a mark still holds, or it is too early to say. */
    static Verdict decide(final Mark mark, final Look look, final Instant now) {
        if (!look.reported() || look.state() == BambuConst.GCodeState.OFFLINE || look.state() == BambuConst.GCodeState.UNKNOWN) {
            return Verdict.WAIT;
        }
        if (busy(look.state()) || differ(mark.job(), look.job())) {
            return Verdict.DROP;
        }
        // A full status from before the mark can still tell the start of the print before.
        final boolean startKnown = look.fullAt() != null && look.fullAt().getEpochSecond() > mark.at();
        if (startKnown && differ(mark.start(), look.start())) {
            return Verdict.DROP;
        }
        if (now.getEpochSecond() - mark.seen() <= SHORT_GAP.toSeconds()) {
            // The first messages after a restart may not name the job yet
            return look.job().isEmpty() && look.fullAt() == null ? Verdict.WAIT : Verdict.KEEP;
        }
        if (look.fullAt() == null || look.fullAt().getEpochSecond() <= mark.seen()) {
            return Verdict.WAIT;
        }
        return !mark.start().isEmpty() && mark.start().equals(look.start()) ? Verdict.KEEP : Verdict.DROP;
    }

    private static boolean busy(final BambuConst.GCodeState state) {
        return state.isPrinting() || state == BambuConst.GCodeState.PAUSE;
    }

    private static Look look(final BambuPrinter p) {
        final String start = p.getFullStatus().map(m -> m.message().getPrint().getGcodeStartTime()).orElse("");
        return new Look(p.getGCodeState(), p.hasReportedState(), p.getReportedJob().orElse(""),
                "0".equals(start) ? "" : start, p.getFullStatus().map(m -> m.lastUpdated().toInstant()).orElse(null));
    }

    @Scheduled(every = "10s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void check() {
        if (cleared.isEmpty() && !forgotten) {
            return;
        }
        final Instant now = Instant.now();
        boolean changed = forgotten;
        forgotten = false;
        for (final Map.Entry<String, Mark> e : Map.copyOf(cleared).entrySet()) {
            final String name = e.getKey();
            final Mark mark = e.getValue();
            final Look look = printers.getPrinter(name).map(BedClearService::look).orElse(null);
            if (look == null) {
                continue;
            }
            switch (decide(mark, look, now)) {
                case DROP -> {
                    // Only this mark: the button may have been pressed again meanwhile
                    if (cleared.remove(name, mark)) {
                        confirmed.remove(name);
                        pass.remove(name);
                        changed = true;
                        Log.infof("BedClearService: %s: no longer marked clear - it has printed since, or may have", name);
                    }
                }
                case KEEP -> {
                    final boolean startKnown = look.fullAt() != null && look.fullAt().getEpochSecond() > mark.at();
                    final Mark next = new Mark(mark.at(), now.getEpochSecond(), mark.job().isEmpty() ? look.job() : mark.job(),
                            mark.start().isEmpty() && startKnown ? look.start() : mark.start());
                    if (cleared.replace(name, mark, next)) {
                        changed |= !next.start().equals(mark.start()) || !next.job().equals(mark.job());
                        if (confirmed.add(name)) {
                            Log.infof("BedClearService: %s: still marked clear from before - it hasn't printed since", name);
                        }
                    }
                }
                case WAIT -> {
                    if (look.reported() && look.state() != BambuConst.GCodeState.OFFLINE) {
                        confirmed.remove(name);
                    }
                }
            }
        }
        if (changed || Duration.between(savedAt, now).compareTo(SAVE_EVERY) >= 0) {
            save();
        }
    }

    /**
     * Records that a person cleared this printer's bed.
     *
     * @return false when there is no such printer or it is printing (nothing to clear)
     */
    public boolean markCleared(final String printerName, final String by) {
        return markCleared(printerName, by, true);
    }

    /**
     * As {@link #markCleared(String, String)}, but with {@code skipCameraCheck} false the next automatic start
     * still runs the AI bed check: the outline goes and the dispatcher retries now, without the one-shot pass. For
     * callers that did not look at the bed themselves (an agent over MCP).
     */
    public boolean markCleared(final String printerName, final String by, final boolean skipCameraCheck) {
        final boolean ok = printers.getPrinter(printerName)
                .map(p -> !busy(p.getGCodeState()))
                .orElse(false);
        if (!ok) {
            return false;
        }
        final Instant now = Instant.now();
        final String job = printers.getPrinter(printerName).flatMap(BambuPrinter::getReportedJob).orElse("");
        confirmed.add(printerName);
        cleared.put(printerName, new Mark(now.getEpochSecond(), now.getEpochSecond(), job, ""));
        save();
        // Not a release for a hold any more (2026-11-22) - that has its own button: clearing a clogged printer's
        // bed doesn't fix it.
        if (skipCameraCheck) {
            pass.put(printerName, now);
            Log.infof("BedClearService: %s: bed marked clear by hand (%s) - the next automatic start within %d min "
                    + "skips the camera check", printerName, by, VALID.toMinutes());
            onHandCleared.forEach(l -> {
                try {
                    l.accept(printerName);
                } catch (RuntimeException ex) {
                    Log.warnf("BedClearService: %s: %s", printerName, ex.getMessage());
                }
            });
        } else {
            pass.remove(printerName);
            Log.infof("BedClearService: %s: bed marked clear (%s) - the camera check still runs before the next start",
                    printerName, by);
        }
        return true;
    }

    /** True from the mark until the printer next prints. Forgets the mark as soon as it sees it printing. */
    public boolean isCleared(final String printerName) {
        if (!cleared.containsKey(printerName)) {
            return false;
        }
        final boolean printing = printers.getPrinter(printerName).map(p -> busy(p.getGCodeState())).orElse(false);
        if (printing) {
            cleared.remove(printerName);
            confirmed.remove(printerName);
            forgotten = true;
            pass.remove(printerName);
            return false;
        }
        return confirmed.contains(printerName);
    }

    /** Whether an unused pass exists and is still within {@link #VALID}. Does not use it. */
    public boolean hasPass(final String printerName) {
        final Instant at = pass.get(printerName);
        if (at == null) {
            return false;
        }
        if (Duration.between(at, Instant.now()).compareTo(VALID) > 0) {
            pass.remove(printerName);
            return false;
        }
        return true;
    }

    /** Uses the pass, if there is a valid one. At most one caller gets true. */
    public boolean usePass(final String printerName) {
        return hasPass(printerName) && pass.remove(printerName) != null;
    }
}
