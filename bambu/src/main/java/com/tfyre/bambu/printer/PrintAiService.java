package com.tfyre.bambu.printer;

import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.context.ManagedExecutor;

/**
 * Orchestrates AI-based print checks via Ollama.
 *
 * Three check types:
 *   - Bed clear: is the print bed empty? (used to gate the print queue Start Next flow)
 *   - Failure detection: spaghetti / blob / detached layer check, polled every failureCheckInterval
 *   - First layer quality: fired once per print after firstLayerDelay
 *
 * All checks are no-ops when bambu.ollama.url is not configured.
 */
@ApplicationScoped
public class PrintAiService {

    @Inject
    OrderEventService events;
    @Inject
    OllamaService ollama;
    @Inject
    BambuPrinters printers;
    @Inject
    NotificationService notificationService;
    @Inject
    ManagedExecutor executor;
    @Inject
    BambuConfig config;
    @Inject
    RtspSnapshotService rtspSnapshotService;
    @Inject
    BedReferenceService bedReference;
    @Inject
    BedDiffService bedDiff;
    @Inject
    BedPhotoBank bank;
    @Inject
    BedClearService bedClear;
    /** Looked up late: the history service uses this one. */
    @Inject
    jakarta.enterprise.inject.Instance<PrintHistoryService> historyInstance;

    private PrintHistoryService history() {
        return historyInstance.get();
    }

    /**
     * Snapshot of the last AI check result per printer.
     * <p>
     * {@code good=true} means no issue was found (bed clear, print OK, first layer OK).
     * {@code severity} mirrors the confidence: OK (green), WARN (yellow), FAIL (red).
     * {@code checkType} is one of: "bed-clear", "failure", "first-layer".
     */
    public record AiCheckResult(boolean good, OllamaService.Severity severity, String description,
            String checkType, Instant checkedAt) {}

    /**
     * Full record of a single check attempt, kept in a bounded in-memory history for the AI Settings page.
     *
     * @param at        when the check ran
     * @param printer   printer name
     * @param checkType "bed-clear", "failure" or "first-layer"
     * @param trigger   why it ran: "manual", "scheduled", "start-next" (queue gate) or "auto-start"
     * @param context   the HMS/print-error hint fed to the model, or null when the printer had no active issues
     * @param good      outcome (true = no problem found); null when the check couldn't complete
     * @param severity  display severity; null when the check couldn't complete
     * @param description the model's explanation, or the reason the check couldn't complete
     * @param snapshot  the exact JPEG frame that was analyzed; null when no snapshot could be grabbed
     * @param pixelDiff measured pixel-diff vs the empty-bed reference (bed-clear checks only); null when the
     *                  backstop is off, has no reference, or couldn't measure. Recorded on every check so the
     *                  history doubles as the calibration data for the threshold.
     */
    public record CheckRecord(Instant at, String printer, String checkType, String trigger, String context,
            Boolean good, OllamaService.Severity severity, String description, byte[] snapshot, Double pixelDiff) {

        /** Back-compat: records created before the pixel-diff backstop existed. */
        public CheckRecord(final Instant at, final String printer, final String checkType, final String trigger,
                final String context, final Boolean good, final OllamaService.Severity severity,
                final String description, final byte[] snapshot) {
            this(at, printer, checkType, trigger, context, good, severity, description, snapshot, null);
        }
    }

    /**
     * Checks kept in the history, on disk with their frames (raised from 50 on 2026-10-25 to build up a body of
     * real frames to tune the checks against; ~100 KB a frame). Split by type - see {@link #HISTORY_CAPS}.
     */
    private static final int MAX_HISTORY = 1000;
    /**
     * Per-type share of the history. One shared list was all failure checks - they run on every printing printer
     * around the clock, a bed check once per print start - so on 2026-10-25 the 50 kept were 49 failure checks,
     * 1 first-layer and no bed checks at all. Each type now ages out only against its own kind, so the bed
     * frames (the most useful ones for tuning) cover weeks of print starts. Sums to {@link #MAX_HISTORY}.
     */
    private static final Map<String, Integer> HISTORY_CAPS = Map.of(
            "bed-clear", 400,
            "failure", 400,
            "first-layer", 150);
    /** Extrusion checks, manual tests and anything else, together. */
    private static final int OTHER_CAP = 50;

    /** Prompt tests from AI Settings share the "other" allowance, whatever check they test. */
    private static String capGroup(final CheckRecord r) {
        return !"test".equals(r.trigger()) && HISTORY_CAPS.containsKey(r.checkType()) ? r.checkType() : "other";
    }
    /** Only the newest checks keep their frame in memory; older ones are read from disk by {@link #frameOf}. */
    private static final int FRAMES_IN_MEMORY = 50;
    /** How often to sample the layer number while waiting for the first layer to be laid down. */
    private static final long FIRST_LAYER_POLL_MS = 10_000;

    /**
     * Newest-first bounded history of check attempts. Kept on disk too (see {@link #saveChecks()}), frames
     * included, so a deploy no longer leaves the AI Settings page with "no frame" on every printer.
     */
    private final java.util.LinkedList<CheckRecord> history = new java.util.LinkedList<>();

    /** Most recent CheckRecord per printer (kept even for no-snapshot attempts). */
    private final Map<String, CheckRecord> lastChecks = new ConcurrentHashMap<>();

    private void record(final CheckRecord rec) {
        lastChecks.put(rec.printer(), rec);
        scheduleSave();
        // Keep scheduled "couldn't run" noise (no snapshot every 5 minutes) out of the bounded history,
        // but always keep real results and anything a human or the queue explicitly asked for.
        if (rec.good() == null && "scheduled".equals(rec.trigger())) {
            return;
        }
        synchronized (history) {
            history.addFirst(rec);
            // Age out the oldest of this check's own type past its cap (see HISTORY_CAPS)
            final String group = capGroup(rec);
            final int cap = HISTORY_CAPS.getOrDefault(group, OTHER_CAP);
            int ofType = 0;
            for (final java.util.Iterator<CheckRecord> it = history.iterator(); it.hasNext();) {
                if (capGroup(it.next()).equals(group) && ++ofType > cap) {
                    it.remove();
                }
            }
            while (history.size() > MAX_HISTORY) {
                history.removeLast();
            }
            // The check that just fell out of the newest FRAMES_IN_MEMORY lets go of its frame - once the frame is
            // safely on disk (it is saved a couple of seconds after the check; this one is 50 checks old)
            if (history.size() > FRAMES_IN_MEMORY) {
                final CheckRecord older = history.get(FRAMES_IN_MEMORY);
                if (older.snapshot() != null && java.nio.file.Files.exists(storeDir().resolve(frameName(older)))) {
                    history.set(FRAMES_IN_MEMORY, withoutFrame(older));
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // On disk: <data>/ai-checks/checks.json plus one JPEG per kept frame
    // -------------------------------------------------------------------------

    /** On-disk shape of a {@link CheckRecord}: the frame is a JPEG file beside the JSON, named here. */
    public record StoredCheck(Instant at, String printer, String checkType, String trigger, String context,
            Boolean good, OllamaService.Severity severity, String description, String frame, Double pixelDiff) {
    }

    public record StoredChecks(List<StoredCheck> history, List<StoredCheck> last) {
    }

    private static final String STORE_DIR = "ai-checks";
    private static final String STORE_FILE = "checks.json";

    @Inject
    com.fasterxml.jackson.databind.ObjectMapper mapper;

    private final java.util.concurrent.atomic.AtomicBoolean saveQueued = new java.util.concurrent.atomic.AtomicBoolean();

    private java.nio.file.Path storeDir() {
        final java.nio.file.Path parent = java.nio.file.Path.of(config.maintenanceFile()).getParent();
        return (parent != null ? parent : java.nio.file.Path.of(".")).resolve(STORE_DIR);
    }

    private static String frameName(final CheckRecord rec) {
        return "%d-%s-%s.jpg".formatted(rec.at().toEpochMilli(),
                rec.printer().replaceAll("[^A-Za-z0-9_-]", "_"), rec.checkType().replaceAll("[^A-Za-z0-9_-]", "_"));
    }

    @jakarta.annotation.PostConstruct
    void init() {
        bedClear.onHandCleared(this::photographEmptyBed);
        loadChecks();
    }

    /**
     * Someone just said this bed is empty, at whatever height it parked: the one moment a new empty-bed photo can be
     * had for {@link BedPhotoBank}. Kept only when the AI sees an empty bed too - the button gets pressed with the
     * part still in the picture.
     */
    private void photographEmptyBed(final String printerName) {
        if (!isEnabled() || !bedDiff.isPhotoBank()) {
            return;
        }
        executor.submit(() -> {
            final Optional<BambuConst.LightMode> prior = illuminateForCheck(printerName);
            final Optional<byte[]> snapshot = getSnapshot(printerName);
            restoreLight(printerName, prior);
            if (snapshot.isEmpty() || !bedClear.isCleared(printerName)) {
                return; // no picture, or it is printing already
            }
            if (askBedClear(printerName, snapshot.get(), Optional.empty())
                    .filter(OllamaService.AiResult::positive).isEmpty()) {
                Log.infof("PrintAiService: %s: marked cleared, but the AI doesn't see an empty bed - no photo kept", printerName);
                return;
            }
            bank.add(printerName, snapshot.get(), "hand");
        });
    }

    void loadChecks() {
        final java.nio.file.Path dir = storeDir();
        final java.nio.file.Path file = dir.resolve(STORE_FILE);
        if (!java.nio.file.Files.isRegularFile(file)) {
            return;
        }
        try {
            final StoredChecks stored = mapper.readValue(file.toFile(), StoredChecks.class);
            final Set<String> lastFrames = new java.util.HashSet<>();
            Optional.ofNullable(stored.last()).orElse(List.of()).forEach(sc -> {
                if (sc.frame() != null) {
                    lastFrames.add(sc.frame());
                }
            });
            final Map<String, CheckRecord> byFrame = new java.util.HashMap<>();
            final int[] loaded = {0};
            final java.util.function.Function<StoredCheck, CheckRecord> restore = sc -> {
                byte[] frame = null;
                // Frames into memory for the newest checks (and every printer's last) only; the rest stay on disk
                if (sc.frame() != null && loaded[0]++ >= FRAMES_IN_MEMORY && !lastFrames.contains(sc.frame())) {
                    return new CheckRecord(sc.at(), sc.printer(), sc.checkType(), sc.trigger(), sc.context(),
                            sc.good(), sc.severity(), sc.description(), null, sc.pixelDiff());
                }
                if (sc.frame() != null) {
                    final CheckRecord seen = byFrame.get(sc.frame());
                    if (seen != null) {
                        return seen;
                    }
                    try {
                        frame = java.nio.file.Files.readAllBytes(dir.resolve(sc.frame()));
                    } catch (java.io.IOException ex) {
                        // frame pruned or lost - keep the verdict without it
                    }
                }
                final CheckRecord rec = new CheckRecord(sc.at(), sc.printer(), sc.checkType(), sc.trigger(), sc.context(),
                        sc.good(), sc.severity(), sc.description(), frame, sc.pixelDiff());
                if (sc.frame() != null) {
                    byFrame.put(sc.frame(), rec);
                }
                return rec;
            };
            synchronized (history) {
                history.clear();
                Optional.ofNullable(stored.history()).orElse(List.of()).stream().limit(MAX_HISTORY)
                        .map(restore).forEach(history::addLast);
            }
            Optional.ofNullable(stored.last()).orElse(List.of()).stream().map(restore)
                    .forEach(r -> lastChecks.put(r.printer(), r));
            Log.infof("PrintAiService: loaded %d check(s) and the last check of %d printer(s) from %s",
                    history.size(), lastChecks.size(), file);
        } catch (Exception ex) {
            // Display history only - a file from an older build must not stop the app starting
            Log.warnf("PrintAiService: cannot load %s (%s) - check history starts empty", file, ex.getMessage());
        }
    }

    /** Saves a couple of seconds after a check, so a burst of checks is one write. */
    private void scheduleSave() {
        if (saveQueued.compareAndSet(false, true)) {
            executor.submit(() -> {
                try {
                    Thread.sleep(2_000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                saveQueued.set(false);
                saveChecks();
            });
        }
    }

    @io.quarkus.runtime.Shutdown
    void onShutdownSaveChecks() {
        saveChecks();
    }

    private synchronized void saveChecks() {
        final java.nio.file.Path dir = storeDir();
        try {
            java.nio.file.Files.createDirectories(dir);
            final List<CheckRecord> hist = getHistory();
            final List<CheckRecord> last = List.copyOf(lastChecks.values());
            final Set<String> keep = new java.util.HashSet<>();
            final java.util.function.Function<CheckRecord, StoredCheck> store = rec -> {
                String name = null;
                if (rec.snapshot() == null && java.nio.file.Files.exists(dir.resolve(frameName(rec)))) {
                    // an older check whose frame is only on disk now
                    name = frameName(rec);
                    keep.add(name);
                } else if (rec.snapshot() != null && rec.snapshot().length > 0) {
                    name = frameName(rec);
                    keep.add(name);
                    final java.nio.file.Path f = dir.resolve(name);
                    if (!java.nio.file.Files.exists(f)) {
                        try {
                            java.nio.file.Files.write(f, rec.snapshot());
                        } catch (java.io.IOException ex) {
                            Log.warnf("PrintAiService: cannot save frame %s: %s", f, ex.getMessage());
                            name = null;
                        }
                    }
                }
                return new StoredCheck(rec.at(), rec.printer(), rec.checkType(), rec.trigger(), rec.context(), rec.good(),
                        rec.severity(), rec.description(), name, rec.pixelDiff());
            };
            final StoredChecks out = new StoredChecks(hist.stream().map(store).toList(), last.stream().map(store).toList());
            final java.nio.file.Path tmp = dir.resolve(STORE_FILE + ".tmp");
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), out);
            java.nio.file.Files.move(tmp, dir.resolve(STORE_FILE), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            // Frames no record points at any more
            try (java.util.stream.Stream<java.nio.file.Path> files = java.nio.file.Files.list(dir)) {
                files.filter(f -> f.getFileName().toString().endsWith(".jpg"))
                        .filter(f -> !keep.contains(f.getFileName().toString()))
                        .forEach(f -> {
                            try {
                                java.nio.file.Files.deleteIfExists(f);
                            } catch (java.io.IOException ex) {
                                // next save tries again
                            }
                        });
            }
        } catch (Exception ex) {
            Log.warnf("PrintAiService: cannot save the check history to %s: %s", dir, ex.getMessage());
        }
    }

    private static CheckRecord withoutFrame(final CheckRecord r) {
        return new CheckRecord(r.at(), r.printer(), r.checkType(), r.trigger(), r.context(), r.good(), r.severity(),
                r.description(), null, r.pixelDiff());
    }

    /**
     * The frame a check analysed: from memory for recent checks, from {@code data/ai-checks} for older ones.
     * Null when the check had no frame or it has been pruned.
     */
    public byte[] frameOf(final CheckRecord rec) {
        if (rec == null) {
            return null;
        }
        if (rec.snapshot() != null) {
            return rec.snapshot();
        }
        try {
            final java.nio.file.Path f = storeDir().resolve(frameName(rec));
            return java.nio.file.Files.isRegularFile(f) ? java.nio.file.Files.readAllBytes(f) : null;
        } catch (java.io.IOException ex) {
            return null;
        }
    }

    /** Newest-first copy of the recent check history. */
    public List<CheckRecord> getHistory() {
        synchronized (history) {
            return List.copyOf(history);
        }
    }

    /** The most recent check attempt for a printer, including the analyzed snapshot. */
    public Optional<CheckRecord> getLastCheck(final String printerName) {
        return Optional.ofNullable(lastChecks.get(printerName));
    }

    /** Last known GCodeState per printer, used to detect IDLE → RUNNING transitions. */
    /**
     * The bed-clear question, whole photo first, then the plate cut out of it. Every other check sees the WHOLE frame only.
     * <p>
     * The crop is a fixed band of the frame, tuned on bed-check frames. On the P1S the bed moves up and down in the
     * camera's view as Z changes, so during a print the part sits well above that band: on 2026-10-26 P1S-3 ran
     * 30 minutes of spaghetti while every failure check was shown an empty strip of plate (the band plus 20 %
     * headroom), and its first-layer checks were shown the bed's front edge and the dark under it. Re-run on the
     * saved frames with the full image, the same prompt flagged 7 of the 7 spaghetti frames from the first
     * visible nest on, and passed 25 of 25 normal prints across P1P, P1S, P1S-3 and the H2D.
     * <p>
     * (The crop came from the H2D, whose frame is half gantry and hose: eight "tangle at the nozzle" verdicts on
     * a good print. The prompt now names cables, hoses and nozzle ooze as normal, and a failure still has to be
     * confirmed on a second frame before anyone is told.)
     */
    private Optional<OllamaService.AiResult> askBedClear(final String printerName, final byte[] frame,
            final Optional<String> context) {
        return ollama.checkBedClear(frame, bedDiff.cropForAi(printerName, frame, 0), context);
    }

    /**
     * Printers whose LAST scheduled check already confirmed a failure.
     * <p>
     * A backstop that does not depend on the prompt being worded perfectly. On this farm the H2D produced eight
     * "tangle of loose filament extending from the nozzle" verdicts in 95 minutes on a print that was fine - the
     * camera looks across the toolhead, so ooze at the nozzle and the machine's own coiled hoses are permanently
     * in shot. Two frames twelve seconds apart both see that; two checks five minutes apart do not, because ooze
     * moves and a real nest only grows. The genuine failure that started all of this sat there for two hours, so
     * waiting one more cycle before touching the printer costs nothing that matters.
     */
    private final java.util.Set<String> failureStreak = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The print (by its start time) each printer's first-layer check was last scheduled for.
     */
    private final Map<String, Instant> firstLayerScheduled = new ConcurrentHashMap<>();

    /** Most recent AI check result per printer name. Updated after every check (scheduled or on-demand). */
    private final Map<String, AiCheckResult> lastResults = new ConcurrentHashMap<>();
    /** What plate watch put there, until that print is over. */
    private final Map<String, AiCheckResult> barePlates = new ConcurrentHashMap<>();

    /** Printers currently undergoing an AI check. Used to show the animated indicator in the UI. */
    private final Set<String> checksInProgress = ConcurrentHashMap.newKeySet();

    /**
     * Runtime kill-switch. When false, all scheduled checks are suspended and {@link #isEnabled()} returns false.
     * Toggled from the AI Settings view without requiring a restart.
     */
    private volatile boolean runtimeEnabled = true;

    /** Returns the most recent AI check result for the given printer, if any check has run. */
    public Optional<AiCheckResult> getLastResult(final String printerName) {
        return Optional.ofNullable(lastResults.get(printerName));
    }

    /** Returns {@code true} while an AI check is actively running for the given printer. */
    public boolean isCheckInProgress(final String printerName) {
        return checksInProgress.contains(printerName);
    }

    /** Enable or disable all AI checks at runtime without restarting. */
    public void setRuntimeEnabled(final boolean enabled) {
        this.runtimeEnabled = enabled;
        Log.infof("PrintAiService: runtime AI checks %s", enabled ? "enabled" : "disabled");
    }

    public boolean isRuntimeEnabled() {
        return runtimeEnabled;
    }

    // -------------------------------------------------------------------------
    // On-demand checks (async, called from the UI)
    // -------------------------------------------------------------------------

    /**
     * Asynchronously checks whether the named printer's bed is clear.
     * Returns a CompletableFuture with the result, or empty if Ollama is not configured or
     * no snapshot is available yet.
     * <p>
     * Stores the result in {@link #lastResults} and tracks in-progress state.
     */
    public CompletableFuture<Optional<OllamaService.AiResult>> checkBedClear(final String printerName) {
        return checkBedClear(printerName, "manual");
    }

    public CompletableFuture<Optional<OllamaService.AiResult>> checkBedClear(final String printerName, final String trigger) {
        return CompletableFuture.supplyAsync(() -> {
            checksInProgress.add(printerName);
            try {
                // positive = bed IS clear = good
                return runCheck(printerName, "bed-clear", trigger, null, true, true);
            } finally {
                checksInProgress.remove(printerName);
            }
        }, executor);
    }

    /**
     * Asynchronously checks for a print failure on the named printer.
     * <p>
     * Stores the result in {@link #lastResults} and tracks in-progress state.
     */
    public CompletableFuture<Optional<OllamaService.AiResult>> checkFailure(final String printerName) {
        return checkFailure(printerName, "manual");
    }

    public CompletableFuture<Optional<OllamaService.AiResult>> checkFailure(final String printerName, final String trigger) {
        return CompletableFuture.supplyAsync(() -> {
            checksInProgress.add(printerName);
            try {
                // positive = failure IS detected = bad (good = !positive)
                return runCheck(printerName, "failure", trigger,
                        (bytes, context) -> ollama.checkFailure(bytes, context), false, true);
            } finally {
                checksInProgress.remove(printerName);
            }
        }, executor);
    }

    /**
     * Asynchronously checks first-layer quality on the named printer.
     */
    public CompletableFuture<Optional<OllamaService.AiResult>> checkFirstLayer(final String printerName) {
        return CompletableFuture.supplyAsync(() ->
                runCheck(printerName, "first-layer", "manual",
                        (bytes, context) -> ollama.checkFirstLayer(bytes, context), true, false), executor);
    }

    /**
     * Shared body of every check: grab snapshot → ask the model → record the attempt (including the exact
     * frame analyzed, the trigger, and the HMS context hint) for the AI Settings page's last-check/history views.
     *
     * @param check             the question to ask of the frame; unused for bed-clear, which has its own - {@link #askBedClear}
     * @param positiveMeansGood whether a positive model answer is a good outcome (bed-clear/first-layer: yes;
     *                          failure detection: no - positive means a failure WAS seen)
     * @param updateLastResult  whether to also update the dashboard status-chip result map
     */
    private Optional<OllamaService.AiResult> runCheck(final String printerName, final String checkType, final String trigger,
            final java.util.function.BiFunction<byte[], Optional<String>, Optional<OllamaService.AiResult>> check,
            final boolean positiveMeansGood, final boolean updateLastResult) {
        final Optional<String> context = findPrinter(printerName).flatMap(this::buildContext);
        final Optional<BambuConst.LightMode> priorLight = illuminateForCheck(printerName);
        final Optional<byte[]> snapshot = getSnapshot(printerName);
        restoreLight(printerName, priorLight);
        if (snapshot.isEmpty()) {
            record(new CheckRecord(Instant.now(), printerName, checkType, trigger, context.orElse(null),
                    null, null, "No camera snapshot available", null));
            return Optional.empty();
        }
        final boolean isBedCheck = "bed-clear".equals(checkType);
        // Deterministic backstop, measured BEFORE asking the model so its verdict can override a false "clear".
        // Fails open: no reference / unreadable frame = no opinion, the AI verdict stands alone.
        final Optional<byte[]> pixelRef = isBedCheck && bedDiff.isEnabled()
                ? bedReference.getReference(printerName) : Optional.empty();
        final Optional<BedDiffService.Measurement> pixel = pixelRef.isPresent()
                ? bedDiff.measureFor(printerName, snapshot.get(), pixelRef.get()) : Optional.empty();
        // Over the limit = an object. Mid-range = the reference no longer describes an empty bed, so the reading
        // means nothing - and "means nothing" must not read as "clear". Both fail closed; see whyUntrustworthy.
        final Optional<String> pixelReason = pixel.flatMap(bedDiff::whyBlocked)
                .or(() -> "auto-start".equals(trigger) ? pixel.flatMap(bedDiff::whyUntrustworthy) : Optional.empty());
        // The one reference photo stops matching when the last print parks the bed at another height: on 2026-12-22 it
        // refused P1P's empty bed for hours at 6.03. An empty photo from the same height settles it - that bed read
        // 0.6, and no occupied one has come closer than 3.3. The AI still has to say clear.
        final Optional<BedPhotoBank.Reading> closest = isBedCheck && bedDiff.isEnabled() && bedDiff.isPhotoBank()
                ? bank.closest(printerName, snapshot.get()) : Optional.empty();
        final boolean matchesEmpty = closest.filter(BedPhotoBank.Reading::match).isPresent();
        final boolean pixelBlocked = pixelReason.isPresent() && !matchesEmpty;
        if (pixelReason.isPresent() && matchesEmpty) {
            Log.infof("PrintAiService: %s: the pixel check doesn't count here (%s) - an empty photo from this height matches at %.2f",
                    printerName, pixelReason.get(), closest.get().mean());
        }
        // The MEAN, because that is the number the gate actually uses. This recorded the score (max of mean and
        // worst block) until 2026-08-01, so a dispatch alert read "[pixel diff 18.62]" for a check the gate had
        // passed at mean 5.08 - the one number you'd reach for to explain the decision was the one that didn't
        // make it. The worst block has not gated anything since its ordering was found to be inverted.
        final Double recordedDiff = pixel.map(BedDiffService.Measurement::mean).orElse(null);

        // The model never sees the empty-bed photo; only the pixel check uses it. An option to show it both was
        // removed on 2026-12-26: over 128 labelled photos, three times each, gemma4:12b refused 117 of 165 empty
        // beds with it and 9 of 164 without, and missed no part either way. On the P1 cameras it mostly answered that
        // it could see only one picture.
        final Optional<OllamaService.AiResult> result = isBedCheck ? askBedClear(printerName, snapshot.get(), context)
                : check.apply(snapshot.get(), context);
        closest.ifPresent(c -> bank.record(printerName, c, result.map(r -> positiveMeansGood == r.positive()).orElse(null),
                recordedDiff, pixelReason.isPresent()));
        if (result.isEmpty()) {
            // The model failed, but a pixel block is still a definite answer - and a definite NO is worth keeping.
            if (pixelBlocked) {
                final String why = "Bed NOT clear: pixel check vs the empty-bed reference (%s) - AI did not answer"
                        .formatted(pixelReason.orElse("over limit"));
                final OllamaService.AiResult blocked = new OllamaService.AiResult(false, OllamaService.Severity.FAIL, why);
                if (updateLastResult) {
                    lastResults.put(printerName, new AiCheckResult(false, OllamaService.Severity.FAIL, why, checkType, Instant.now()));
                }
                record(new CheckRecord(Instant.now(), printerName, checkType, trigger, context.orElse(null),
                        false, OllamaService.Severity.FAIL, why, snapshot.get(), recordedDiff));
                return Optional.of(blocked);
            }
            record(new CheckRecord(Instant.now(), printerName, checkType, trigger, context.orElse(null),
                    null, null, "AI did not answer (Ollama error or timeout)", snapshot.get(), recordedDiff));
            return result;
        }
        OllamaService.AiResult r = result.get();
        boolean good = positiveMeansGood == r.positive();
        final boolean pixelOverrode = pixelBlocked && good;
        if (pixelOverrode) {
            // The whole reason this backstop exists: the model cannot see a dark part on a dark plate, so when
            // the pixels disagree with a "clear" verdict, the pixels win. That now includes the pixels being
            // unable to say anything useful - an untrustworthy reading leaves the model unsupervised, which is
            // precisely the condition under which it dispatched onto an occupied bed.
            final String why = "Bed NOT clear - BLOCKED by pixel check (%s). AI said: %s"
                    .formatted(pixelReason.orElse("over limit"), r.description());
            Log.warnf("PrintAiService: %s: pixel-diff backstop overrode a 'clear' AI verdict (%s)",
                    printerName, pixelReason.orElse("over limit"));
            r = new OllamaService.AiResult(!positiveMeansGood, OllamaService.Severity.FAIL, why);
            good = false;
        }
        // ---- Two-pass verification, bed gate only ----
        // A single verdict is not stable on a marginal bed: the same plate, at the same pixel reading, was judged
        // not-clear at 01:12 and clear at 01:16 on 2026-08-01, and the "clear" one started a print onto an
        // occupied plate. Requiring a second, independently captured frame to agree turns one coin flip into two.
        //
        // Gated on `good && !pixelOverrode` exactly as HA gated theirs: it only spends a second inference on the
        // one decision that can waste filament, and the common bed-dirty path is untouched. A fresh
        // illuminate/snapshot/restore is used rather than reusing the first frame - two reads of the same image
        // would just repeat the same answer and verify nothing.
        boolean secondPassDisagreed = false;
        if (isBedCheck && good && !pixelOverrode && bedDiff.isTwoPass()) {
            final Optional<BambuConst.LightMode> priorLight2 = illuminateForCheck(printerName);
            final Optional<byte[]> snapshot2 = getSnapshot(printerName);
            restoreLight(printerName, priorLight2);
            final Optional<OllamaService.AiResult> second = snapshot2.flatMap(s2 -> askBedClear(printerName, s2, context));
            // No second frame or no answer is NOT agreement. This gate authorises a print; silence fails closed.
            secondPassDisagreed = second.map(s -> positiveMeansGood != s.positive()).orElse(true);
            if (secondPassDisagreed) {
                final String why = "Bed NOT clear - the first check said clear but a second look disagreed (%s). First said: %s"
                        .formatted(second.map(OllamaService.AiResult::description)
                                .orElse("no answer on the second look"), r.description());
                Log.warnf("PrintAiService: %s: two-pass verification rejected a 'clear' verdict (%s)", printerName,
                        second.map(s -> "second look: " + s.description()).orElse("no second answer"));
                r = new OllamaService.AiResult(!positiveMeansGood, OllamaService.Severity.FAIL, why);
                good = false;
            }
        }
        final OllamaService.Severity severity = pixelOverrode || secondPassDisagreed
                ? OllamaService.Severity.FAIL : OllamaService.severityFor(good, r.description());
        if (updateLastResult) {
            lastResults.put(printerName, new AiCheckResult(good, severity, r.description(), checkType, Instant.now()));
        }
        record(new CheckRecord(Instant.now(), printerName, checkType, trigger, context.orElse(null),
                good, severity, r.description(), snapshot.get(), recordedDiff));
        // Self-refreshing reference. Adoption needs the reading to be COMFORTABLY clear (see canRefreshFrom), not
        // merely under the limit - a marginal frame walking the baseline towards an occupied bed is exactly how
        // two printers ended up referencing a bed with an organizer on it.
        if (isBedCheck && good && pixel.isPresent() && !pixelBlocked && bedDiff.canRefreshFrom(pixel.get())) {
            try {
                bedReference.saveReference(printerName, snapshot.get());
                // Logged at INFO on purpose: this silently rewrites what "clear" means for this printer, and the
                // one time it went wrong it did so invisibly. A line per adoption makes drift auditable.
                Log.infof("PrintAiService: %s: adopted a new bed reference (mean %.2f, model agreed it is clear)",
                        printerName, pixel.get().mean());
            } catch (RuntimeException ex) {
                Log.warnf("PrintAiService: %s: could not auto-refresh the bed reference: %s", printerName, ex.getMessage());
            }
        }
        return Optional.of(r);
    }

    public boolean isEnabled() {
        return ollama.isEnabled() && runtimeEnabled;
    }

    /** False on a farm that has no Ollama at all: the checks are not broken or switched off, there are none. */
    public boolean isConfigured() {
        return ollama.isEnabled();
    }

    // -------------------------------------------------------------------------
    // Prompt testing (AI Settings) - records to history so tuning results are kept
    // -------------------------------------------------------------------------

    /** Records one prompt test against an already-grabbed frame (trigger "test"), returning the raw model result. */
    private Optional<OllamaService.AiResult> recordTest(final String printerName, final AiPromptService.PromptType type,
            final String promptText, final Optional<byte[]> snapshot, final Optional<String> context) {
        final String checkType = type.key();
        if (snapshot.isEmpty()) {
            record(new CheckRecord(Instant.now(), printerName, checkType, "test", context.orElse(null),
                    null, null, "No camera snapshot available", null));
            return Optional.empty();
        }
        final Optional<OllamaService.AiResult> result = ollama.analyzePrompt(snapshot.get(), promptText, type.positiveKeyword(), context);
        if (result.isEmpty()) {
            record(new CheckRecord(Instant.now(), printerName, checkType, "test", context.orElse(null),
                    null, null, "AI did not answer (Ollama error or timeout)", snapshot.get()));
            return result;
        }
        final OllamaService.AiResult r = result.get();
        final boolean good = (type != AiPromptService.PromptType.FAILURE) == r.positive();
        record(new CheckRecord(Instant.now(), printerName, checkType, "test", context.orElse(null),
                good, OllamaService.severityFor(good, r.description()), r.description(), snapshot.get()));
        return result;
    }

    /** Tests one (possibly unsaved) prompt against a printer's live frame and records it. Call on a background thread. */
    public Optional<OllamaService.AiResult> testPrompt(final String printerName, final AiPromptService.PromptType type, final String promptText) {
        final Optional<String> context = findPrinter(printerName).flatMap(this::buildContext);
        final Optional<BambuConst.LightMode> prior = illuminateForCheck(printerName);
        final Optional<byte[]> snapshot = getSnapshot(printerName);
        restoreLight(printerName, prior);
        return recordTest(printerName, type, promptText, snapshot, context);
    }

    /** Tests several prompts against ONE shared frame (one light cycle) and records each. Call on a background thread. */
    public java.util.Map<AiPromptService.PromptType, Optional<OllamaService.AiResult>> testPrompts(
            final String printerName, final java.util.Map<AiPromptService.PromptType, String> promptTexts) {
        final Optional<String> context = findPrinter(printerName).flatMap(this::buildContext);
        final Optional<BambuConst.LightMode> prior = illuminateForCheck(printerName);
        final Optional<byte[]> snapshot = getSnapshot(printerName);
        restoreLight(printerName, prior);
        final java.util.Map<AiPromptService.PromptType, Optional<OllamaService.AiResult>> out = new java.util.LinkedHashMap<>();
        promptTexts.forEach((type, text) -> out.put(type, recordTest(printerName, type, text, snapshot, context)));
        return out;
    }

    // -------------------------------------------------------------------------
    // Scheduled: failure detection poll
    // -------------------------------------------------------------------------

    @Scheduled(every = "${bambu.ollama.failure-check-interval:5m}")
    void watchForFailures() {
        if (!isEnabled()) {
            // isEnabled() (not just ollama.isEnabled()) so the /ai-settings runtime kill-switch
            // actually suspends scheduled checks too, as its Javadoc promises.
            return;
        }
        printers.getPrinters().stream()
                .filter(p -> p.getGCodeState().isPrinting())
                .forEach(p -> executor.submit(() -> runFailureCheck(p)));
    }

    /** Keeps what {@link PlateWatchService} found with the other checks; a bare plate also shows on the printer's card. */
    void recordPlateWatch(final String printer, final boolean good, final String what, final byte[] frame) {
        final OllamaService.Severity severity = good ? OllamaService.Severity.OK : OllamaService.Severity.FAIL;
        if (!good) {
            showBarePlate(printer, what);
        }
        record(new CheckRecord(Instant.now(), printer, "first-layer", "plate-watch", null, good, severity, what, frame));
    }

    void showBarePlate(final String printer, final String what) {
        final AiCheckResult bare = new AiCheckResult(false, OllamaService.Severity.FAIL, what, "first-layer", Instant.now());
        lastResults.put(printer, bare);
        barePlates.put(printer, bare);
    }

    /**
     * Takes a bare plate off the printer's card once that print is over. The next AI check replaces it sooner; with AI
     * checks off nothing else would, and the printer would need attention forever.
     */
    void dropPlateWatch(final String printer) {
        final AiCheckResult bare = barePlates.remove(printer);
        if (bare != null && !isEnabled()) {
            lastResults.remove(printer, bare);
        }
    }

    private void runFailureCheck(final BambuPrinter printer) {
        final String name = printer.getName();
        checksInProgress.add(name);
        try {
            // positive = failure detected = bad
            final boolean suspected = runCheck(name, "failure", "scheduled",
                    (bytes, context) -> ollama.checkFailure(bytes, context), false, true)
                    .filter(OllamaService.AiResult::positive)
                    .isPresent();
            if (!suspected) {
                // A clean check breaks the streak. Two consecutive confirmed failures have to be consecutive.
                failureStreak.remove(name);
                // Nothing looks wrong in this frame - which is exactly what a clogged nozzle looks like. That
                // one can only be seen by comparing against an earlier frame.
                runExtrusionCheck(printer);
                runPresenceCheck(printer);
                return;
            }
            confirmAndActOnFailure(printer);
        } finally {
            checksInProgress.remove(name);
        }
    }

    /** How often a printing printer is asked "is there a part on the plate?" once it qualifies. */
    private static final java.time.Duration PRESENCE_INTERVAL = java.time.Duration.ofMinutes(15);

    /**
     * Asked of the failure check's frame. Deliberately not the failure prompt: that one asks what is wrong WITH the
     * part and takes the part for granted, so it described a bare plate as "a print in progress" 38 times in a
     * row. Tried on saved frames before shipping: right on 7 of 7 real prints, "empty" on 6 of 12 frames of the
     * empty plate - which is why it takes two answers out of three, and why it only alerts. The dark-parts line
     * was added for gemma4:12b, which called 12 of 29 real dark parts "empty plate" without it and 5 with it
     * (still 3 of 3 bare plates caught; gemma3 caught 0 of those 3 either way).
     */
    static final String PRESENCE_PROMPT = """
            This is a photo from the camera inside a 3D printer, taken while a print job is running. Look only at             the build plate (the large textured sheet). Ignore the toolhead, the printer walls, reflections, the             glitter/sparkle texture of the plate, scratches, stains and thin loose strings.

            Printed parts are often BLACK or dark grey, the same colour as the plate, so look for any shape with             straight edges, walls, corners or height that is not part of the printer - a box, a wall, a ring, a             flat panel. Any such shape counts as a printed object.

            Question: is there a printed object standing on the plate - a solid piece of plastic of any colour with             visible shape or height?

            If the plate is bare (nothing but plate texture, possibly a few strings or specks), that is a problem:             report "empty plate".
            If you can see a printed object on the plate, report none.

            Answer in exactly this format:
            Problems: none OR empty plate
            Confidence: 0-100
            Reason: one sentence saying what is on the plate""";

    /**
     * Asked of the same photo when {@link #PRESENCE_PROMPT} says the plate is empty. On 2026-12-23 that question called
     * two big parts "empty plate" five times, 100% confident, and gave the same wrong answer when
     * asked again: a part that fills the picture leaves little plate to look at. Naming the biggest thing BEFORE the
     * verdict got all five right, and still called the three photos of the 2026-11-13 clog empty.
     * <p>
     * Mind the wording: adding "a loose string is not a part" made it miss a box that filled the plate, and offering
     * "the plate is bare from edge to edge" as an answer made it say that every time. Not for the bed-clear gate
     * either: on a cropped photo of a bare plate it made up a "tall part with tree-like supports".
     */
    static final String PRESENCE_SECOND_LOOK = """
            This is a photo from the camera inside a 3D printer while a print job is running. First name the largest \
            thing in the picture that is not part of the printer itself (the printer is: walls, rods, belts, screws, \
            toolhead, the textured build plate). Printed parts are usually BLACK or dark grey like the plate. A tall \
            part can fill most of the picture and hide most of the plate; it is still a printed part, and so are its \
            tree-like supports.

            If there is such a printed part, of any size, answer "Problems: none".
            Only if the whole plate can be seen and nothing at all stands on it except plate texture, specks or thin \
            strings, answer "Problems: empty plate".

            Answer in exactly this format:
            Reason: one sentence naming the largest thing on the plate, its shape and where it is
            Problems: none OR empty plate
            Confidence: 0-100""";

    /** The current job's presence answers, newest last (true = empty plate). */
    private record PresenceState(String job, int layer, List<Boolean> empty, Instant last, boolean alerted) {
    }

    /**
     * Whether a job's answers so far mean nothing is being printed: two of the last three say so, and over the whole job
     * they outnumber the ones that saw a part. A part that was there all night doesn't un-print itself because of two
     * bad answers, and a clog is empty from the first look.
     */
    static boolean nothingPrinted(final List<Boolean> empty) {
        final long recent = empty.stream().skip(Math.max(0, empty.size() - 3)).filter(Boolean::booleanValue).count();
        final long all = empty.stream().filter(Boolean::booleanValue).count();
        return recent >= 2 && all > empty.size() - all;
    }

    private final Map<String, PresenceState> presence = new ConcurrentHashMap<>();

    /**
     * "Is anything being printed at all?" - for a clog that started before the first layer, which every other
     * check misses: there is no spaghetti, no blob and nothing detached, only a plate that stays bare. Alert only;
     * {@link PrintHistoryService} catches the same job for certain when it finishes, this just gets there sooner.
     */
    private void runPresenceCheck(final BambuPrinter printer) {
        final int minLayer = config.ollama().presenceCheckMinLayer();
        if (minLayer <= 0) {
            return;
        }
        final String name = printer.getName();
        final int layer = printer.getLayerNum();
        final int total = printer.getTotalLayerNum();
        // A flat part never gets tall enough to see from this camera - the finish check covers it instead.
        if (layer < minLayer || (total > 0 && layer * 4 < total)) {
            return;
        }
        final String job = printer.getSubtaskName().orElse("");
        final PresenceState before = presence.get(name);
        // The same file printed again starts over from a lower layer - and must not inherit the last run's answers.
        final PresenceState state = before == null || !before.job().equals(job) || layer < before.layer()
                ? new PresenceState(job, layer, List.of(), Instant.EPOCH, false) : before;
        if (java.time.Duration.between(state.last(), Instant.now()).compareTo(PRESENCE_INTERVAL) < 0) {
            return;
        }
        final byte[] frame = getLastCheck(name)
                .filter(r -> "failure".equals(r.checkType()))
                .map(CheckRecord::snapshot)
                .orElse(null);
        if (frame == null) {
            return;
        }
        final Optional<OllamaService.AiResult> first = ollama.analyzePrompt(frame, PRESENCE_PROMPT,
                AiPromptService.PromptType.FAILURE.positiveKeyword(), Optional.empty());
        // "Empty" takes both questions. No answer to the second one is no answer at all.
        final Optional<OllamaService.AiResult> result = first.filter(r -> !r.positive())
                .or(() -> first.flatMap(r -> ollama.analyzePrompt(frame, PRESENCE_SECOND_LOOK,
                        AiPromptService.PromptType.FAILURE.positiveKeyword(), Optional.empty())));
        if (result.isEmpty()) {
            presence.put(name, new PresenceState(job, layer, state.empty(), Instant.now(), state.alerted()));
            return;
        }
        final boolean empty = result.get().positive();
        final String what = "Layer %d of %d: %s".formatted(layer, total, result.get().description());
        record(new CheckRecord(Instant.now(), name, "presence", "scheduled", null, !empty,
                empty ? OllamaService.Severity.FAIL : OllamaService.Severity.OK, what, frame));
        final List<Boolean> answers = new ArrayList<>(state.empty());
        answers.add(empty);
        final long emptyCount = answers.stream().filter(Boolean::booleanValue).count();
        final boolean alert = !state.alerted() && nothingPrinted(answers);
        presence.put(name, new PresenceState(job, layer, List.copyOf(answers), Instant.now(), state.alerted() || alert));
        if (empty) {
            Log.warnf("PrintAiService: %s: no part on the plate at layer %d (%d of this print's %d checks) - %s", name,
                    layer, emptyCount, answers.size(), result.get().description());
        }
        if (alert) {
            events.forPrinter(name, OrderEventService.PROBLEM,
                    "AI check: nothing on the plate at layer %d of %d (print not paused)".formatted(layer, total));
            notificationService.notifyEvent("failure_detected", name,
                    ("The AI sees no part on the plate at layer %d of %d (%d of this print's %d checks). If the photo shows "
                            + "a bare plate too, the nozzle may be clogged or the filament never fed. Not paused.")
                            .formatted(layer, total, emptyCount, answers.size()),
                    frame);
        }
    }

    /** An earlier frame of the print in progress, for {@link #runExtrusionCheck}. */
    private record GrowthBaseline(byte[] frame, int layer, String job) {

    }

    private final Map<String, GrowthBaseline> growthBaselines = new ConcurrentHashMap<>();
    /** Printers whose last growth comparison already said "not growing" - same two-in-a-row rule as failures. */
    private final Set<String> stallStreak = ConcurrentHashMap.newKeySet();
    /** The first few layers are a film on the plate; there is no height to compare yet. */
    private static final int EXTRUSION_FIRST_LAYER = 5;

    /**
     * Is plastic still coming out? Compares the frame the failure check just took with one from at least
     * {@code extrusion-check-layers} layers ago and asks whether the part got taller.
     * <p>
     * <b>Why this exists.</b> 2026-10-05: an adapter on P1S-3 "printed" all night with a clogged
     * extruder. Every five-minute failure check passed, correctly - there was no spaghetti, no blob, nothing
     * detached, just a short part and a nozzle tracing circles above it. A single frame of that is a normal
     * print at an early layer. The failure is only visible as an absence of change.
     * <p>
     * <b>How it stays quiet.</b> It never takes its own snapshot or touches the lights - it reuses the failure
     * check's frame, so it adds one model call per printer per {@code extrusion-check-layers} layers, not per
     * tick. When the part HAS grown, the newer frame becomes the baseline. When it has not, the baseline is
     * kept and the next tick asks again against the same old frame with even more layers in between; only
     * that second "no" pauses the print (if pause-on-failure is on). The alert goes out on the first.
     */
    private void runExtrusionCheck(final BambuPrinter printer) {
        final String name = printer.getName();
        final int minLayers = config.ollama().extrusionCheckLayers();
        if (minLayers <= 0) {
            return;
        }
        final int layer = printer.getLayerNum();
        final String job = printer.getSubtaskName().orElse("");
        final byte[] frame = getLastCheck(name)
                .filter(r -> "failure".equals(r.checkType()))
                .map(CheckRecord::snapshot)
                .orElse(null);
        if (frame == null || layer < EXTRUSION_FIRST_LAYER) {
            return;
        }
        final GrowthBaseline base = growthBaselines.get(name);
        if (base == null || !base.job().equals(job) || layer < base.layer()) {
            // First usable frame of this job (or a new job on the same printer).
            growthBaselines.put(name, new GrowthBaseline(frame, layer, job));
            stallStreak.remove(name);
            return;
        }
        if (layer - base.layer() < minLayers) {
            return;
        }
        final Optional<OllamaService.AiResult> result = ollama.checkExtrusion(
                // Whole frames, like the failure check: the crop band misses the part while the bed is up
                base.frame(),
                frame,
                base.layer(), layer, printer.getTotalLayerNum());
        if (result.isEmpty()) {
            record(new CheckRecord(Instant.now(), name, "extrusion", "scheduled", null, null, null,
                    "AI did not answer (Ollama error or timeout)", frame));
            return;
        }
        final boolean stalled = result.get().positive();
        final String what = "Layer %d vs %d: %s".formatted(base.layer(), layer, result.get().description());
        record(new CheckRecord(Instant.now(), name, "extrusion", "scheduled", null, !stalled,
                stalled ? OllamaService.Severity.FAIL : OllamaService.Severity.OK, what, frame));
        if (!stalled) {
            growthBaselines.put(name, new GrowthBaseline(frame, layer, job));
            stallStreak.remove(name);
            Log.infof("PrintAiService: %s: still extruding (layer %d vs %d)", name, base.layer(), layer);
            return;
        }
        lastResults.put(name, new AiCheckResult(false, OllamaService.Severity.FAIL, what, "extrusion", Instant.now()));
        final boolean repeat = !stallStreak.add(name);
        Log.warnf("PrintAiService: %s: part has NOT grown between layer %d and %d%s - %s", name, base.layer(), layer,
                repeat ? " for the SECOND comparison running" : " (first time - watching, not acting yet)",
                result.get().description());
        // Alert only - this check does NOT pause. It did on its first morning, and paused a healthy print on
        // the strength of a model that said "no growth" to every pair of frames it was shown. Until it has
        // been right at least once, it is not allowed to touch a printer. One alert per stall, not one a tick.
        final String action = "\nThis check is experimental and does not pause the print - go and look.";
        if (repeat) {
            return;
        }
        events.forPrinter(name, OrderEventService.PROBLEM,
                "AI check: nothing new printed between layer %d and %d%s".formatted(base.layer(), layer, action));
        notificationService.notifyEvent("failure_detected", name,
                "Nothing new printed between layer %d and %d - the nozzle may be clogged or the filament has run out: %s%s"
                        .formatted(base.layer(), layer, truncate(result.get().description(), 200), action),
                frame);
    }

    /**
     * Second look at a suspected failure, then act on it.
     * <p>
     * <b>Why a second check.</b> Same reasoning as the two-pass bed gate: the decision that costs real money gets
     * confirmed on an independently captured frame. It is cheap because it only ever runs on the rare bad path,
     * and it discriminates well - a genuine tangle is still there twelve seconds later, a nozzle caught mid-travel
     * across the part is not.
     * <p>
     * <b>Why pause and not stop.</b> Pausing is reversible: the heater stays on, the part stays stuck to the
     * plate, and a false positive costs one Resume click. Stopping saves more filament and frees the printer, but
     * a false positive destroys a good print with no way back - and a check that is sometimes wrong should fail
     * in the direction you can undo.
     * <p>
     * The notification is sent <b>whether or not</b> the pause is enabled or succeeds. Telling you is the part
     * that must never be conditional on anything else working.
     */
    private void confirmAndActOnFailure(final BambuPrinter printer) {
        final String name = printer.getName();
        final String first = getLastResult(name).map(AiCheckResult::description).orElse("");
        try {
            Thread.sleep(Math.max(0, config.ollama().failureConfirmDelay().toMillis()));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        }
        // A print that has already stopped needs no pausing, and judging its final frame as a live failure would
        // alert on every job that ends while a check is in flight - which is exactly what happened the night this
        // was written: the check landed nine seconds after the job had already been recorded as Failed.
        if (!printer.getGCodeState().isPrinting()) {
            Log.infof("PrintAiService: %s: suspected failure, but the print is no longer running - not acting", name);
            return;
        }
        final Optional<OllamaService.AiResult> second = runCheck(name, "failure", "confirm",
                (bytes, context) -> ollama.checkFailure(bytes, context), false, true);
        if (second.filter(OllamaService.AiResult::positive).isEmpty()) {
            Log.infof("PrintAiService: %s: suspected failure not confirmed on a second frame - leaving it running "
                    + "(first pass said: %s)", name, truncate(first, 200));
            return;
        }
        final String description = second.get().description();
        final boolean repeat = !failureStreak.add(name);
        // Since 2026-11-03 two agreeing frames are enough to pause - a P1S-2 spaghetti was confirmed at 09:41 and
        // the print had failed by 09:44, before the next check. The wait-for-the-next-check rule stays for printers
        // whose camera keeps ooze and hoses in shot (the H2D: eight false "tangle" verdicts in 95 minutes); a pause
        // is undone with one Resume.
        final boolean waitForNext = !repeat && needsSecondCheckBeforePausing(printer.getModel());
        Log.warnf("PrintAiService: %s: failure CONFIRMED on two frames%s — %s", name,
                repeat ? " for the SECOND check running" : waitForNext ? " (first time - watching, not acting yet)"
                        : " - pausing", description);

        String action = "";
        if (!config.ollama().pauseOnFailure()) {
            action = "";
        } else if (waitForNext) {
            // Deliberately does not act yet - see failureStreak. You are told immediately; the printer is only
            // touched once the next scheduled check agrees.
            action = "\nNot pausing yet - waiting for the next check to agree. Go and look.";
        } else {
            action = pausePrint(printer);
        }
        events.forPrinter(name, OrderEventService.PROBLEM, "AI check: failure confirmed on two checks - "
                + truncate(description, 160) + action);
        notificationService.notifyEvent("failure_detected", name,
                "Print failure confirmed on two checks: " + truncate(description, 200) + action,
                getLastCheck(name).map(CheckRecord::snapshot).orElse(null));
    }

    /**
     * Pauses the printer and <b>confirms it actually paused</b>, returning what to tell the user.
     * <p>
     * The check that matters: {@code commandControl} publishes an MQTT message and returns. It throws nothing if
     * the printer ignores it, and a printer in <b>cloud mode rather than LAN mode</b> ignores everything - this
     * app has read-only access to it. The first version of this assumed no-exception meant paused and sent
     * "The print has been PAUSED" for a printer that carried on printing. An alert that tells you a problem is
     * handled when it isn't is worse than no alert at all, so now it looks.
     */
    /** Printers whose camera view false-alarms too often to pause on one confirmed check (see failureStreak). */
    static boolean needsSecondCheckBeforePausing(final BambuConst.PrinterModel model) {
        return model == BambuConst.PrinterModel.H2D;
    }

    /** When the failure check last paused each printer - a stop after one of those is a failure, not a change of mind. */
    private final Map<String, Instant> failurePauses = new ConcurrentHashMap<>();

    /** Whether the failure check paused this printer at or after {@code since}. */
    public boolean pausedForFailureSince(final String printer, final Instant since) {
        final Instant at = failurePauses.get(printer);
        return at != null && !at.isBefore(since);
    }

    private String pausePrint(final BambuPrinter printer) {
        final String name = printer.getName();
        try {
            printer.commandControl(BambuConst.CommandControl.PAUSE);
        } catch (RuntimeException ex) {
            Log.errorf(ex, "PrintAiService: %s: pause command failed: %s", name, ex.getMessage());
            return "\nCould not pause the printer: " + ex.getMessage() + " - stop it yourself.";
        }
        for (int i = 0; i < 10; i++) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
            if (!printer.getGCodeState().isPrinting()) {
                failurePauses.put(name, Instant.now());
                Log.warnf("PrintAiService: %s: print PAUSED by the failure check", name);
                return "\nThe print has been PAUSED. Clear the failure and resume, or stop the job.";
            }
        }
        Log.errorf("PrintAiService: %s: sent PAUSE but the printer is still printing - it is probably in cloud "
                + "mode, where this app has read-only access. STOP IT YOURSELF.", name);
        return "\n⚠ PAUSE was sent but the printer did NOT stop - it is probably in cloud mode rather than LAN "
                + "mode, which makes this app read-only. Stop it yourself.";
    }

    // -------------------------------------------------------------------------
    // Scheduled: state transition watcher for first-layer check
    // -------------------------------------------------------------------------

    @Scheduled(every = "30s")
    void watchStateTransitions() {
        if (!isEnabled()) {
            return;
        }
        printers.getPrinters().forEach(printer -> {
            final BambuConst.GCodeState current = printer.getGCodeState();
            // One check per print, told apart by when the print began. This used to be worked out from the state seen every
            // 30 s, which missed a print that was stopped and started again in between (P1S-3, 2026-12-21).
            if (current.isPrinting()) {
                history().running(printer.getName()).map(j -> j.started().toInstant())
                        .ifPresent(started -> scheduleFirstLayerCheck(printer.getName(), started));
            }
        });
    }

    /** How long layer 1 gets before it is judged. At its start the plate is still bare, and the model describes plastic anyway. */
    private static final java.time.Duration FIRST_LAYER_TIME = java.time.Duration.ofMinutes(6);

    private void scheduleFirstLayerCheck(final String printerName, final Instant printStarted) {
        if (printStarted.equals(firstLayerScheduled.put(printerName, printStarted))) {
            return; // already scheduled for this print
        }
        final long deadlineMs = config.ollama().firstLayerDelay().toMillis();
        Log.debugf("PrintAiService: %s: waiting for the first layer (up to %dms)", printerName, deadlineMs);

        executor.submit(() -> {
            // Wait for the LAYER, not for a fixed delay. A fixed delay is only "the first layer" on a print whose
            // layers happen to be slow: an 8-minute wait on a fast part landed the check on layer 89, which is
            // neither a first-layer check nor a useful one.
            final int maxLayer = Math.max(1, config.ollama().firstLayerMaxLayer());
            final long started = System.currentTimeMillis();
            int layer;
            boolean reset = false;
            Instant layerOne = null;
            while (true) {
                if (!printStarted.equals(firstLayerScheduled.get(printerName))) {
                    return; // another print has begun
                }
                final Optional<BambuPrinter> p = findPrinter(printerName);
                // PAUSE keeps waiting: a filament prompt before layer 1 is still the same print.
                if (p.isEmpty() || !(p.get().getGCodeState().isPrinting() || p.get().getGCodeState() == BambuConst.GCodeState.PAUSE)) {
                    Log.debugf("PrintAiService: %s: print ended before the first layer, skipping", printerName);
                    return;
                }
                layer = p.get().getLayerNum();
                // The count of the print before can linger for the first moments.
                reset |= layer < 1 || printStarted.isBefore(Instant.now().minusSeconds(240));
                if (reset && layer >= 1) {
                    layerOne = layerOne == null ? Instant.now() : layerOne;
                    if (layer >= 2 || layerOne.isBefore(Instant.now().minus(FIRST_LAYER_TIME))) {
                        break;
                    }
                }
                if (layerOne == null && System.currentTimeMillis() - started > deadlineMs) {
                    Log.infof("PrintAiService: %s: no layer number reported within %d min (still %s, layer %d), skipping the "
                            + "first-layer check - if this printer's preheat/levelling runs longer than that, raise "
                            + "bambu.ollama.first-layer-delay", printerName, deadlineMs / 60000,
                            p.get().getGCodeState(), layer);
                    return;
                }
                try {
                    Thread.sleep(FIRST_LAYER_POLL_MS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (layer > maxLayer) {
                // Layers went by faster than we could sample - checking now would judge a mid-print surface
                // against a first-layer prompt, which is how you get a confident, meaningless verdict.
                Log.infof("PrintAiService: %s: already on layer %d (>%d) when first observed - skipping the "
                        + "first-layer check rather than judging a mid-print surface", printerName, layer, maxLayer);
                return;
            }
            final int checkedLayer = layer;

            checksInProgress.add(printerName);
            try {
                // positive = first layer is good
                runCheck(printerName, "first-layer", "scheduled",
                        (bytes, context) -> ollama.checkFirstLayer(bytes, context), true, true)
                        .ifPresent(result -> {
                            if (!result.positive()) {
                                Log.warnf("PrintAiService: %s: first layer issue on layer %d — %s",
                                        printerName, checkedLayer, result.description());
                                events.forPrinter(printerName, OrderEventService.PROBLEM,
                                        "AI check: first layer issue at layer %d".formatted(checkedLayer));
                                notificationService.notifyEvent("first_layer_issue", printerName,
                                        "First layer issue detected (layer %d): %s".formatted(
                                                checkedLayer, truncate(result.description(), 900)),
                                        getLastCheck(printerName).map(CheckRecord::snapshot).orElse(null));
                            } else {
                                Log.infof("PrintAiService: %s: first layer (layer %d) OK — %s",
                                        printerName, checkedLayer, result.description());
                            }
                        });
            } finally {
                checksInProgress.remove(printerName);
            }
        });
    }

    /**
     * Runs ONLY the deterministic pixel comparison against this printer's saved reference - no model call. Exists
     * so the limits can be calibrated by taking an empty-bed reading and a part-on-bed reading back to back,
     * instead of waiting for real checks to happen.
     */
    public Optional<BedDiffService.Measurement> measureBedNow(final String printerName) {
        final Optional<byte[]> reference = bedReference.getReference(printerName);
        if (reference.isEmpty()) {
            return Optional.empty();
        }
        final Optional<BambuConst.LightMode> prior = illuminateForCheck(printerName);
        final Optional<byte[]> snapshot = getSnapshot(printerName);
        restoreLight(printerName, prior);
        return snapshot.flatMap(s -> bedDiff.measureFor(printerName, s, reference.get()));
    }

    /**
     * Grabs two frames a couple of seconds apart and measures them against EACH OTHER - the bed doesn't move and
     * nothing is placed on it, so whatever this reads is the pipeline's own noise floor (sensor noise, JPEG
     * compression, auto-exposure drift).
     * <p>
     * This is the decisive diagnostic when empty beds score high: if two frames of the same untouched bed read
     * near a real part's score, the metric is dominated by frame-to-frame instability and no reference, crop or
     * threshold can rescue it. If instead this reads near zero, the difference is genuinely between the reference
     * and now - a stale reference, a moved plate, or changed lighting.
     */
    public Optional<BedDiffService.Measurement> measureNoiseFloor(final String printerName) {
        final Optional<BambuConst.LightMode> prior = illuminateForCheck(printerName);
        try {
            final Optional<byte[]> first = getSnapshot(printerName);
            if (first.isEmpty()) {
                return Optional.empty();
            }
            try {
                Thread.sleep(2500);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
            final Optional<byte[]> second = getSnapshot(printerName);
            if (second.isEmpty()) {
                return Optional.empty();
            }
            if (java.util.Arrays.equals(first.get(), second.get())) {
                Log.infof("PrintAiService: %s: both frames identical - the camera cache didn't refresh, "
                        + "so this says nothing about the noise floor", printerName);
            }
            return bedDiff.measure(second.get(), first.get());
        } finally {
            restoreLight(printerName, prior);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private Optional<BambuPrinter> findPrinter(final String printerName) {
        return printers.getPrinters().stream()
                .filter(p -> p.getName().equals(printerName))
                .findFirst();
    }

    /**
     * Turns the printer's chamber light on and waits {@code bambu.ollama.light-settle} (default 10s) for the
     * camera exposure to adjust, so AI checks always analyze a well-lit frame. Called right before every snapshot
     * grab for a check (including the AI Settings "Test" button). Best-effort: light-command or interruption
     * failures don't abort the check.
     * <p>
     * Don't shorten this without testing: P1-series chamber cameras adapt slowly, and a dim mid-adaptation frame
     * both confuses the vision model and inflates the pixel-diff backstop's measurement.
     */
    public Optional<BambuConst.LightMode> illuminateForCheck(final String printerName) {
        final Optional<BambuPrinter> printer = findPrinter(printerName);
        final Optional<BambuConst.LightMode> prior = printer.flatMap(BambuPrinter::getLightMode);
        printer.ifPresent(p -> {
            try {
                p.commandLight(BambuConst.LightMode.ON);
                Thread.sleep(config.ollama().lightSettle().toMillis());
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException ex) {
                Log.warnf("PrintAiService: %s: could not turn light on before check: %s", printerName, ex.getMessage());
            }
        });
        return prior;
    }

    /**
     * Restores the chamber light to its pre-check state. Only acts when the light was known to be OFF before the
     * check (we forced it ON), so lights-off setups stay dark between checks; if the prior state is unknown or was
     * already ON, the light is left on.
     */
    public void restoreLight(final String printerName, final Optional<BambuConst.LightMode> prior) {
        if (prior.map(m -> m == BambuConst.LightMode.OFF).orElse(false)) {
            findPrinter(printerName).ifPresent(p -> {
                try {
                    p.commandLight(BambuConst.LightMode.OFF);
                } catch (RuntimeException ex) {
                    Log.warnf("PrintAiService: %s: could not restore light after check: %s", printerName, ex.getMessage());
                }
            });
        }
    }

    /**
     * Current camera frame for a printer (port-6000 cache, or an ffmpeg RTSPS grab on X1C/X1E/H2D).
     * Public so AutoStartService can attach the frame to its "blocked: bed not clear" notification.
     */
    public Optional<byte[]> getSnapshot(final String printerName) {
        final Optional<BambuPrinters.PrinterDetail> detail = printers.getPrintersDetail().stream()
                .filter(pd -> pd.name().equals(printerName))
                .findFirst();
        final Optional<byte[]> cached = detail.flatMap(pd -> pd.printer().getSnapshotBytes());
        if (cached.isPresent()) {
            return cached;
        }
        // X1C/X1E/H2D don't push raw JPEGs over the port-6000 mechanism that populates the above (see
        // BambuPrinterStream's warning) - fall back to grabbing a frame via ffmpeg instead (RtspSnapshotService
        // picks the internal mediamtx relay vs. a direct printer connection - see its class Javadoc for why
        // that routing matters), unless remote view is disabled for this printer entirely.
        return detail.filter(pd -> config.remoteView() && pd.config().stream().enabled())
                .flatMap(pd -> rtspSnapshotService.grabFrame(pd.id(), pd.name(), pd.config()));
    }

    /**
     * Builds a short status-context string (active HMS alerts + any legacy printer error code) to feed the
     * AI prompt as a hint, e.g. so a nozzle-clog HMS alert nudges the failure check to weight what it sees
     * accordingly. Empty when the printer has no active issues.
     */
    private Optional<String> buildContext(final BambuPrinter printer) {
        final List<String> issues = new ArrayList<>(printer.getActiveHmsErrors());
        if (printer.getPrintError() != 0) {
            HmsCodes.printError(printer.getModel(), printer.getPrintError()).ifPresent(issues::add);
        }
        return issues.isEmpty() ? Optional.empty() : Optional.of(String.join("; ", issues));
    }

    private static String truncate(final String s, final int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

}
