package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import io.quarkus.runtime.Shutdown;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Global dispatch pool for auto-queued marketplace ORDER jobs. Instead of pinning each job to one printer at
 * order time (where an uncleared bed would stall it), order jobs sit in this farm-wide pool and a scheduled
 * dispatcher hands each one to whichever eligible printer becomes ready AND bed-clear first - so a job naturally
 * "runs through" every eligible printer until one takes it.
 * <p>
 * Eligibility = the printer has the required filament loaded ({@link AutoQueueService#resolveSlot}) and is opted
 * into auto-queue. Dispatch also requires: the farm-wide auto-start master switch on, the printer idle/ready with
 * an empty local queue (manual Batch Print jobs there take priority - {@link AutoStartService} handles those), and
 * the AI bed-clear check passing (fail-closed, same as auto-start). Manual Batch Print keeps its per-printer queue.
 * <p>
 * <b>Claim model:</b> a job is removed from the pool <i>before</i> its bed check starts and only returned if the
 * dispatch doesn't happen. Two printers can be checked concurrently on a multi-threaded executor, so leaving the
 * job in the pool during the check (and the multi-second {@code queuePart} upload that follows) would let both
 * print the same order copy. A claimed job is still saved with the pool and is still visible to cancellation and
 * to {@link #remove}: a job withdrawn while its bed check runs is dropped at the last gate before anything is sent,
 * and a restart puts a claimed job back in the pool - unless it had already reached a printer's queue.
 * <p>
 * <b>Blocked reporting:</b> when the pool has work but the AI gate won't let anything through - AI off, Ollama
 * unreachable/no snapshot, or every eligible bed dirty - a throttled {@code dispatch_blocked} notification fires
 * and {@link #getBlockedStatus()} surfaces it on the Automation overview, so a stalled pipeline is never silent.
 */
@ApplicationScoped
public class DispatchQueueService {

    private static final String STORE_FILENAME = "bambu-dispatch.json";
    /** After a printer's bed-clear check fails, don't re-check it for dispatch again this soon (avoids per-minute spam). */
    private static final Duration DIRTY_BACKOFF = Duration.ofMinutes(3);
    /**
     * A refusal counts as a new occasion only after this long without one. Retries every few minutes for the same
     * waiting job are one occasion - a part left on a bed while work waits is {@link BedWaitingService}'s nag.
     */
    static final Duration REFUSAL_OCCASION_GAP = Duration.ofHours(1);

    /**
     * Bed-check refusals per printer since it last took a job. See {@link #noteRefusal}.
     *
     * @param occasions separate occasions (see {@link #REFUSAL_OCCASION_GAP})
     * @param first     the first refusal of this run
     * @param last      the most recent refusal, of any kind
     * @param warned    whether the person has been told about this run
     */
    record Refusals(int occasions, Instant first, Instant last, boolean warned) {
    }

    private final Map<String, Refusals> refusals = new ConcurrentHashMap<>();
    /** After a job fails to queue (missing file, bad plate), wait this long before trying it again. */
    private static final Duration JOB_RETRY_BACKOFF = Duration.ofMinutes(10);
    /** Consecutive queue failures after which a job is parked (stops retrying) and reported. */
    private static final int MAX_JOB_FAILURES = 3;
    /**
     * Minimum gap between two {@code dispatch_blocked} notifications for the same reason.
     * <p>
     * Was 30 minutes, and the per-reason memory was wiped by every successful dispatch anywhere on the farm, so
     * in practice it was less: 108 alerts in six days, 46 in one day, nearly all of them the same "bed is not
     * clear" / "master switch is OFF" line again. A finished part sits on a bed for hours; the first alert says
     * so and the daily digest lists it. A reminder every three hours is enough to not be forgotten.
     */
    private static final Duration BLOCKED_NOTIFY_INTERVAL = Duration.ofHours(3);
    /**
     * The switch on the Alerts page for the {@code dispatch_blocked} alerts that only say no printer is free.
     * They still go out as {@code dispatch_blocked}, so whatever listens for that keeps working.
     */
    public static final String FARM_BUSY = "farm_busy";
    /** How long after a dispatch to confirm the printer actually began printing (not just accepted the command). */
    private static final Duration START_VERIFY_AFTER = Duration.ofSeconds(90);
    /** Clock slack when asking print history whether a print began after a command was sent. */
    private static final Duration START_CLOCK_SLACK = Duration.ofSeconds(5);
    /** A printer that hasn't reported for this long after a job was sent to it is worth a word to the person. */
    private static final Duration START_UNKNOWN_WARN = Duration.ofMinutes(30);
    /** How long to skip a printer that accepted a job but never started it - routes the retry elsewhere. */
    private static final Duration START_FAIL_BACKOFF = Duration.ofMinutes(20);
    /** Must match the {@code @Scheduled(every=...)} on {@link #tick()} - drives the UI countdown. */
    private static final Duration TICK_INTERVAL = Duration.ofMinutes(1);

    /** One pending order job (one copy). {@code part} carries the gcode + filament requirement; {@code orderRef} the order. */
    public record PendingJob(String id, MappingPart part, OrderRef orderRef, Retry retry) {

        /** A job that has not failed yet. */
        public PendingJob(final String id, final MappingPart part, final OrderRef orderRef) {
            this(id, part, orderRef, null);
        }
    }

    /**
     * Marks the one automatic retry of a print that failed: it isn't retried again, and for
     * {@link RetrySettingsService#getWait} the printer it failed on leaves it to the others. After that it may have it
     * again, so the job never waits for a printer that is hours from done or whose bed nobody clears.
     */
    public record Retry(String failedOn, Instant at) {
    }

    @Inject
    RetrySettingsService retrySettings;
    @Inject
    ObjectMapper mapper;
    @Inject
    OrderEventService events;
    @Inject
    BambuConfig config;
    @Inject
    BambuPrinters printers;
    @Inject
    PrintQueueService queueService;
    @Inject
    GcodeMappingQueuer queuer;
    @Inject
    PrintAiService aiService;
    @Inject
    BedDiffService bedDiff;
    @Inject
    SimulationService simulation;
    // Only to re-derive post-print cooldowns after a restart - see seedCooldownsFromHistory().
    @Inject
    PrintHistoryService historyService;
    @Inject
    AutoStartService autoStartService;
    @Inject
    FaultHoldService faultHold;
    @Inject
    AutoQueueService autoQueueService;
    @Inject
    OrderTrackingService tracking;
    @Inject
    NotificationService notificationService;
    @Inject
    jakarta.enterprise.inject.Instance<ShelfPlanService> shelf;

    private final List<PendingJob> pool = Collections.synchronizedList(new ArrayList<>());
    /**
     * Jobs taken out of the pool for a dispatch whose bed check is still running, by job id. Saved with the pool,
     * and visible to cancellation - see {@link #getClaimed()}.
     */
    private final Map<String, PendingJob> claimed = new ConcurrentHashMap<>();
    /** Claimed jobs removed by a person or a cancelled order while their bed check ran: dropped, never sent. */
    private final Set<String> withdrawn = ConcurrentHashMap.newKeySet();
    /**
     * Held from the last eligibility check of a dispatch to its entry being in the printer's queue, and by
     * {@link #remove} for a claimed job - so a job is either withdrawn before it is sent, or sent and then found in
     * the printer's queue (or under way) by whoever withdraws it. Never the stale middle.
     */
    private final Object sendLock = new Object();
    /** Lazy: OrderCancellationService injects this service. */
    @Inject
    jakarta.enterprise.inject.Instance<OrderCancellationService> cancellations;
    /** printers with an async bed-check/dispatch attempt in flight. */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    /** printer → time until which its bed-clear check is backed off after a recent failure. */
    private final Map<String, Instant> dirtyUntil = new ConcurrentHashMap<>();
    /** Last observed state per printer, to spot the printing→ready edge that means "a part just landed on a bed". */
    private final Map<String, BambuConst.GCodeState> lastStates = new ConcurrentHashMap<>();
    /** printer → dispatched job awaiting confirmation that it actually started printing. */
    private final Map<String, PendingStart> pendingStarts = new ConcurrentHashMap<>();
    /** job id → consecutive queue-time failures (in-memory; a restart forgives them). */
    private final Map<String, Integer> jobFailures = new ConcurrentHashMap<>();
    /** job id → time until which this job is skipped after a queue failure. */
    private final Map<String, Instant> jobBackoff = new ConcurrentHashMap<>();
    /** job id → why the job was parked; parked jobs are never dispatched until retried or removed. */
    private final Map<String, String> jobParked = new ConcurrentHashMap<>();
    /** reason key → when a dispatch_blocked notification was last sent for it. */
    private final Map<String, Instant> blockedNotifiedAt = new ConcurrentHashMap<>();
    /** Human-readable reason the pool isn't moving, or null when it is (or has nothing to do). */
    private volatile String blockedStatus;
    /** The reason key behind {@link #blockedStatus}, so a resolved gate can drop a stale banner. */
    private volatile String blockedKey;
    /** Severity of the current hold. */
    private volatile BlockKind blockedKind = BlockKind.ATTENTION;
    /** When the dispatcher last ran, so the UI can count down to the next pass. */
    private volatile Instant lastTick;
    @Inject
    BedClearService bedClear;
    /**
     * Nothing is dispatched or reported for this long after boot. Printers connect one after another over the
     * first ~15 s and only then report what is in their AMS; a pass before that sees no filament anywhere and
     * sent "no printer has the required filament loaded (PETG)" within a second of every restart.
     */
    private static final Duration STARTUP_GRACE = Duration.ofSeconds(90);
    private final long bootNanos = System.nanoTime();

    private Path getPath() {
        final Path parent = Path.of(config.maintenanceFile()).getParent();
        return parent != null ? parent.resolve(STORE_FILENAME) : Path.of(STORE_FILENAME);
    }

    /** What is saved: the pool, the claimed jobs and the starts still to be confirmed. */
    record Store(List<PendingJob> pool, List<PendingJob> claimed, List<SavedStart> starts) {

        Store {
            pool = pool == null ? List.of() : pool;
            claimed = claimed == null ? List.of() : claimed;
            starts = starts == null ? List.of() : starts;
        }
    }

    /** A sent job not yet confirmed as started, as saved. */
    record SavedStart(String printer, PendingJob job, List<PendingJob> extras, Instant sentAt) {

        SavedStart {
            extras = extras == null ? List.of() : extras;
        }
    }

    /** Reads the store, including the plain list of pool jobs it was before claims and starts were saved. */
    Store parseStore(final JsonNode node) {
        if (node.isArray()) {
            return new Store(mapper.convertValue(node, new TypeReference<List<PendingJob>>() {
            }), List.of(), List.of());
        }
        return mapper.convertValue(node, Store.class);
    }

    @PostConstruct
    void load() {
        final Path path = getPath();
        if (!JsonStore.exists(path)) {
            return;
        }
        try {
            final JsonStore.Loaded<Store> loaded = JsonStore.read(mapper, path, this::parseStore);
            final Store store = loaded.value();
            if (store != null) {
                pool.addAll(store.pool());
                // A bed check that was running when the app stopped never finished: its jobs go back to the front
                // of the line. Unless the job had already reached the printer's queue - the app stopped between
                // that save and this one - where it is not a second copy to print.
                final List<PendingJob> back = store.claimed().stream()
                        .filter(j -> !queueService.hasJob(j.id()))
                        .toList();
                pool.addAll(0, back);
                // A start not yet confirmed is confirmed after the restart instead of being forgotten - forgetting
                // it lost the job whenever the printer had in fact never begun.
                final Instant verifyAt = Instant.now().plus(START_VERIFY_AFTER);
                store.starts().forEach(st -> pendingStarts.put(st.printer(),
                        new PendingStart(st.printer(), st.job(), verifyAt, st.extras(), st.sentAt(), false)));
                Log.infof("DispatchQueueService: loaded %d pending order job(s) (%d back from an unfinished bed check), "
                        + "%d start(s) to confirm, from %s", pool.size(), back.size(), pendingStarts.size(), path);
            }
            if (loaded.problem() != null) {
                notificationService.notifyEvent("error", "dispatch pool",
                        "The dispatch pool file had a problem at startup: %s. Check the waiting order jobs on the Automation page."
                                .formatted(loaded.problem()));
            }
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "DispatchQueueService: cannot load %s: %s", path, ex.getMessage());
            notificationService.notifyEvent("error", "dispatch pool",
                    "The dispatch pool could not be loaded at startup (%s), so it starts EMPTY - order jobs that were waiting are not in it. The damaged file was kept beside it; check open orders on the Orders page."
                            .formatted(ex.getMessage()));
        }
    }

    private synchronized void save() {
        try {
            final List<PendingJob> waiting;
            synchronized (pool) {
                waiting = new ArrayList<>(pool);
            }
            JsonStore.write(mapper, getPath(), new Store(waiting, List.copyOf(claimed.values()),
                    pendingStarts.values().stream()
                            .map(ps -> new SavedStart(ps.printer(), ps.job(), ps.extras(), ps.sentAt()))
                            .toList()));
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "DispatchQueueService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    @Shutdown
    void onShutdown() {
        save();
    }

    // -------------------------------------------------------------------------
    // Pool management
    // -------------------------------------------------------------------------

    /** Adds one order-job copy to the global dispatch pool. */
    public void enqueue(final MappingPart part, final OrderRef orderRef) {
        enqueue(part, orderRef, null);
    }

    /** @param retry set when the copy was already on its one retry, so it doesn't get another */
    void enqueue(final MappingPart part, final OrderRef orderRef, final Retry retry) {
        if (cancelled(orderRef)) {
            Log.infof("DispatchQueueService: %s is cancelled - not adding %s to the pool", orderRef.label(), part.path());
            return;
        }
        pool.add(new PendingJob(UUID.randomUUID().toString(), part, orderRef, retry));
        save();
    }

    /** Puts {@code pieces} copies that just failed on {@code printer} first in the pool, for their one retry. */
    void enqueueRetry(final MappingPart part, final OrderRef orderRef, final String printer, final int pieces) {
        if (cancelled(orderRef)) {
            Log.infof("DispatchQueueService: %s is cancelled - not retrying %s", orderRef.label(), part.path());
            return;
        }
        final Retry retry = new Retry(printer, Instant.now());
        final List<PendingJob> jobs = java.util.stream.Stream
                .generate(() -> new PendingJob(UUID.randomUUID().toString(), part, orderRef, retry)).limit(pieces).toList();
        pool.addAll(0, jobs);
        save();
    }

    /**
     * Whether a printer other than {@code printer} could print this part, now or once it is free: in auto-queue, not
     * held, connected, with the filament loaded, and not one whose plate makes more than {@code pieces}.
     */
    boolean anotherCanPrint(final MappingPart part, final String printer, final int pieces) {
        return printers.getPrintersDetail().stream()
                .filter(pd -> !pd.name().equals(printer))
                .filter(pd -> autoQueueService.isPrinterEnabled(pd.name()) && !faultHold.isHeld(pd.name()))
                .filter(pd -> pd.printer().getGCodeState() != BambuConst.GCodeState.OFFLINE)
                .filter(pd -> part.yieldFor(pd.printer().getModel()) <= pieces)
                .anyMatch(pd -> autoQueueService.resolveSlot(pd, part).isPresent());
    }

    /** Whether {@code printer} has to leave this job to the others for now, because it failed there. */
    boolean leftToOthers(final PendingJob job, final String printer, final Instant now) {
        if (job.retry() == null || !retrySettings.isElsewhere() || !printer.equals(job.retry().failedOn())
                || !now.isBefore(job.retry().at().plus(retrySettings.getWait()))) {
            return false;
        }
        final String partKey = StockService.partKey(job.part());
        final int pieces = (int) getPool().stream()
                .filter(j -> job.orderRef().equals(j.orderRef()) && partKey.equals(StockService.partKey(j.part()))).count();
        return anotherCanPrint(job.part(), printer, pieces);
    }

    /** Adds every copy of an order to the pool at once, with one save. */
    public void enqueueAll(final List<MappingPart> parts, final OrderRef orderRef) {
        if (cancelled(orderRef)) {
            Log.infof("DispatchQueueService: %s is cancelled - not adding its %d job(s) to the pool", orderRef.label(), parts.size());
            return;
        }
        final List<PendingJob> jobs = parts.stream()
                .map(part -> new PendingJob(UUID.randomUUID().toString(), part, orderRef))
                .toList();
        pool.addAll(jobs);
        save();
    }

    public List<PendingJob> getPool() {
        return List.copyOf(pool);
    }

    /** Jobs out of the pool for a bed check that is still running. Not in {@link #getPool()}. */
    public List<PendingJob> getClaimed() {
        return List.copyOf(claimed.values());
    }

    private boolean cancelled(final OrderRef ref) {
        return ref != null && ref.market() != null && ref.orderId() != null
                && cancellations.get().isCancelled(ref.market(), ref.orderId());
    }

    public int size() {
        return pool.size();
    }

    /** Why this job is parked (never dispatched until retried), or empty if it's dispatchable. */
    public Optional<String> getParkedReason(final String id) {
        return Optional.ofNullable(jobParked.get(id));
    }

    /** Clears a parked job's failure state so the dispatcher picks it up again on the next tick. */
    public void retry(final String id) {
        jobParked.remove(id);
        jobFailures.remove(id);
        jobBackoff.remove(id);
    }

    /**
     * Cancels a pooled job: it will never be printed, so the order's expected-job count is reduced to match
     * (otherwise the order stays stuck at "N-1/N printed" and never fires its ready-to-ship notification).
     */
    public boolean remove(final String id) {
        Optional<PendingJob> job = take(id);
        if (job.isEmpty()) {
            // Its bed check may be running. Withdrawn here, it is dropped at the last gate before sending - see
            // completeDispatch. Under sendLock: once that gate has passed, the job is in a printer's queue instead.
            synchronized (sendLock) {
                final PendingJob c = claimed.get(id);
                if (c == null || !withdrawn.add(id)) {
                    return false;
                }
                job = Optional.of(c);
            }
            Log.infof("DispatchQueueService: %s withdrawn during its bed check - it will not be sent", job.get().part().path());
        } else {
            forget(id);
            save();
        }
        final OrderRef ref = job.get().orderRef();
        if (ref != null) {
            final boolean complete = tracking.removeExpectedJobs(ref.market(), ref.orderId(), 1);
            if (!cancelled(ref)) { // a cancellation records its own line
                events.record(ref, OrderEventService.WITHDRAWN, null,
                        "Removed from the dispatch pool by hand: " + OrderEventService.baseName(job.get().part().path()));
                if (complete) {
                    ReadyToShip.announce(ref, tracking, events, notificationService);
                }
            }
        }
        return true;
    }

    /**
     * The other pool jobs one print of {@code job} on {@code pd} would also cover - empty for a printer whose
     * file makes one piece. Null when the printer's file makes several and there are not enough pieces of the
     * same part, for the same order, waiting: sending it there would print pieces nobody ordered.
     */
    public List<PendingJob> plateSiblings(final PendingJob job, final BambuPrinters.PrinterDetail pd) {
        final int pieces = job.part().yieldFor(pd.printer().getModel());
        if (pieces <= 1) {
            return List.of();
        }
        if (job.orderRef() == null) {
            return null;
        }
        final String partKey = StockService.partKey(job.part());
        final List<PendingJob> extras = new ArrayList<>();
        for (final PendingJob other : getPool()) {
            if (extras.size() >= pieces - 1) {
                break;
            }
            if (!other.id().equals(job.id()) && other.orderRef() != null
                    && other.orderRef().market().equals(job.orderRef().market())
                    && other.orderRef().orderId().equals(job.orderRef().orderId())
                    && partKey.equals(StockService.partKey(other.part()))) {
                extras.add(other);
            }
        }
        return extras.size() < pieces - 1 ? null : extras;
    }

    /**
     * Removes a job that IS going to be printed (handed to a printer's queue elsewhere, e.g. the "Send to…"
     * control on the Automation page). The order's expected count stays as-is - the job still counts.
     */
    public void markDispatched(final String id) {
        final Optional<PendingJob> taken = take(id);
        if (taken.isPresent()) {
            events.record(taken.get().orderRef(), OrderEventService.NOTE, null,
                    "Sent to a printer's queue by hand: " + OrderEventService.baseName(taken.get().part().path()));
            forget(id);
            save();
        }
    }

    /** Atomically pulls a job out of the pool by id. */
    private Optional<PendingJob> take(final String id) {
        synchronized (pool) {
            for (int i = 0; i < pool.size(); i++) {
                if (pool.get(i).id().equals(id)) {
                    return Optional.of(pool.remove(i));
                }
            }
        }
        return Optional.empty();
    }

    private void forget(final String id) {
        claimed.remove(id);
        withdrawn.remove(id);
        jobFailures.remove(id);
        jobBackoff.remove(id);
        jobParked.remove(id);
        blockedNotifiedAt.remove("job-parked|" + id);
    }

    // -------------------------------------------------------------------------
    // Dispatcher
    // -------------------------------------------------------------------------

    @Scheduled(every = "1m")
    void tick() {
        lastTick = Instant.now();
        seedCooldownsFromHistory();
        verifyStarts(); // independent of the pool - a dispatched job may still be waiting to actually begin
        // Also pool-independent, and it must stay that way: a print can finish while the pool is empty, and the
        // job that arrives a minute later still needs to know that bed was just used.
        observeFinishes();
        if (pool.isEmpty()) {
            clearBlocked();
            return;
        }
        if (System.nanoTime() - bootNanos < STARTUP_GRACE.toNanos()) {
            return;
        }
        if (!autoStartService.isGloballyEnabled()) {
            reportBlocked("auto-start-off", "%d order job(s) are waiting in the dispatch pool but the Auto-Start master switch is OFF - nothing will start automatically."
                    .formatted(pool.size()), null, null);
            return;
        }
        if (!aiService.isConfigured()) {
            // A farm without Ollama runs like this on purpose: say it once, as something to do, not as a fault.
            if (!autoQueueService.isBedClearedStartsOrders()) {
                reportBlocked("ai-none", sendByHand(pool.size()), null, null, BlockKind.WAITING, false);
            } else if (clearedByHand().isEmpty()) {
                reportBlocked("ai-none", clearABed(pool.size()), null, null, BlockKind.WAITING, false);
            } else {
                startOnCleared();
            }
            return;
        }
        if (!aiService.isEnabled()) {
            reportBlocked("ai-off", "%d order job(s) are waiting in the dispatch pool but AI checks are off - the bed-clear gate can't run, so nothing will start (fail-closed)."
                    .formatted(pool.size()), null, null);
            return;
        }
        // Both global gates pass - drop a stale "AI off" / "master switch off" banner right away rather than
        // waiting for a dispatch to succeed.
        if ("auto-start-off".equals(blockedKey) || "ai-off".equals(blockedKey)) {
            clearBlocked();
        }
        boolean claimed = false;
        for (final BambuPrinters.PrinterDetail pd : readyPrinters()) {
            claimed |= tryDispatch(pd);
        }
        // Nothing could even be attempted this pass. That's usually just "every printer is mid-print", which is
        // normal - but it's also how a spool swap or an excluded printer silently stalls an order, so say which.
        if (!claimed) {
            reportNoCandidate();
        }
    }

    /**
     * Explains why a pass dispatched nothing, and reports it. Distinguishes the benign "everything is busy, it'll
     * flow as printers free up" from the ones that need you: no printer has the filament, nothing is opted in,
     * everything is parked.
     */
    private void reportNoCandidate() {
        if (!inFlight.isEmpty()) {
            return; // a bed check is running right now - not blocked, just mid-flight
        }
        final List<PendingJob> waiting = List.copyOf(pool).stream()
                .filter(j -> !jobParked.containsKey(j.id()))
                .toList();
        if (waiting.isEmpty()) {
            reportBlocked("all-parked", "Every job in the dispatch pool (%d) is parked after repeated failures - fix or remove them on the Automation page."
                    .formatted(pool.size()), null, null, BlockKind.ATTENTION, false);
            return;
        }
        final List<BambuPrinters.PrinterDetail> optedIn = printers.getPrintersDetail().stream()
                .filter(pd -> autoQueueService.isPrinterEnabled(pd.name()))
                .toList();
        if (optedIn.isEmpty()) {
            reportBlocked("none-opted-in", "%d order job(s) waiting, but no printer is opted into auto-queue - enable at least one on the Automation page."
                    .formatted(waiting.size()), null, null, BlockKind.ATTENTION, true);
            return;
        }
        // Ignoring readiness entirely: could ANY opted-in printer take ANY waiting job if it were free?
        final boolean anyFilament = optedIn.stream()
                .anyMatch(pd -> waiting.stream().anyMatch(j -> autoQueueService.resolveSlot(pd, j.part()).isPresent()));
        if (!anyFilament) {
            // Name the COLOUR as well as the material. "no printer has ASA loaded" while three trays hold ASA
            // is a message that sends you looking in the wrong place; "black ASA" is the whole answer.
            final String needed = waiting.stream()
                    .map(j -> j.part())
                    .filter(part -> part.filamentType() != null)
                    .map(part -> part.color().map(c -> c.label() + " ").orElse("") + part.filamentType())
                    .distinct()
                    .collect(java.util.stream.Collectors.joining(", "));
            reportBlocked("no-filament", "%d order job(s) waiting, but no printer has the required filament loaded%s - load it (or clear the requirement on the mapping) and they'll dispatch."
                    .formatted(waiting.size(), needed.isEmpty() ? "" : " (" + needed + ")"), null, null, BlockKind.ATTENTION, true);
            return;
        }
        final List<String> tooLittle = lowFilament(optedIn, waiting);
        if (!tooLittle.isEmpty()) {
            reportBlocked("low-filament", "%d order job(s) waiting, but no loaded spool has enough filament left: %s. Load a fuller one and correct its grams on the Spools page if you track it there."
                    .formatted(waiting.size(), String.join("; ", tooLittle)), null, null, BlockKind.ATTENTION, true);
            return;
        }
        final Instant now = Instant.now();
        final long printing = optedIn.stream().filter(pd -> pd.printer().getGCodeState().isPrinting()).count();
        final long ownQueue = optedIn.stream()
                .filter(pd -> pd.printer().getGCodeState().isReady() && queueService.size(pd.name()) > 0).count();
        // Ready printers only: one that is printing is already counted above, and counting it twice produced
        // "all 4 printers busy (4 printing, 3 waiting out a bed-not-clear backoff)".
        final long backedOff = optedIn.stream()
                .filter(pd -> pd.printer().getGCodeState().isReady() && queueService.size(pd.name()) == 0)
                .filter(pd -> dirtyUntil.getOrDefault(pd.name(), Instant.MIN).isAfter(now)).count();
        final List<String> why = new ArrayList<>();
        if (printing > 0) {
            why.add("%d printing".formatted(printing));
        }
        if (ownQueue > 0) {
            why.add("%d working through its own queue".formatted(ownQueue));
        }
        if (backedOff > 0) {
            why.add("%d waiting out a bed-not-clear backoff".formatted(backedOff));
        }
        final long failedHere = optedIn.stream()
                .filter(pd -> pd.printer().getGCodeState().isReady() && queueService.size(pd.name()) == 0)
                .filter(pd -> !dirtyUntil.getOrDefault(pd.name(), Instant.MIN).isAfter(now))
                .filter(pd -> waiting.stream().allMatch(j -> leftToOthers(j, pd.name(), now))).count();
        if (failedHere > 0) {
            why.add("%d left out of a retry because it failed there".formatted(failedHere));
        }
        // Whatever is left, by what is really the matter: an idle printer with another filament in it used to be
        // called "offline or not ready".
        final List<BambuPrinters.PrinterDetail> rest = optedIn.stream()
                .filter(pd -> !pd.printer().getGCodeState().isPrinting())
                .filter(pd -> !pd.printer().getGCodeState().isReady() || queueService.size(pd.name()) == 0
                        && !dirtyUntil.getOrDefault(pd.name(), Instant.MIN).isAfter(now)
                        && !waiting.stream().allMatch(j -> leftToOthers(j, pd.name(), now)))
                .toList();
        final Map<String, Long> others = rest.stream().collect(java.util.stream.Collectors.groupingBy(
                pd -> whyNotFree(pd, waiting), java.util.TreeMap::new, java.util.stream.Collectors.counting()));
        others.forEach((reason, n) -> why.add("%d %s".formatted(n, reason)));
        // "when" is the actual question when everything is busy - we know each printer's remaining minutes
        final String eta = optedIn.stream()
                .filter(pd -> pd.printer().getGCodeState().isPrinting())
                .filter(pd -> pd.printer().getRemainingMinutes() >= 0)
                .min(Comparator.comparingInt(pd -> pd.printer().getRemainingMinutes()))
                .map(pd -> " Next free: %s in %s.".formatted(pd.name(),
                        formatMinutes(pd.printer().getRemainingMinutes())))
                .orElse("");
        reportBlocked("waiting-for-printer", "%d order job(s) waiting - none of the %d printers can take one now (%s).%s"
                .formatted(waiting.size(), optedIn.size(), String.join(", ", why), eta),
                null, null, BlockKind.WAITING, false);
    }

    private String whyNotFree(final BambuPrinters.PrinterDetail pd, final List<PendingJob> waiting) {
        final BambuConst.GCodeState state = pd.printer().getGCodeState();
        if (state == BambuConst.GCodeState.OFFLINE || state == BambuConst.GCodeState.UNKNOWN) {
            return "offline";
        }
        if (faultHold.isHeld(pd.name())) {
            return "on hold";
        }
        if (state == BambuConst.GCodeState.PAUSE) {
            return "paused";
        }
        return waiting.stream().noneMatch(j -> autoQueueService.resolveForStart(pd, j.part()).isPresent())
                ? "without the right file or filament" : "not ready";
    }

    /** What is short, when the only thing between the waiting jobs and a printer is the amount left on its spool. */
    private List<String> lowFilament(final List<BambuPrinters.PrinterDetail> optedIn, final List<PendingJob> waiting) {
        final java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (final BambuPrinters.PrinterDetail pd : optedIn) {
            for (final PendingJob j : waiting) {
                if (autoQueueService.resolveForStart(pd, j.part()).isPresent()) {
                    return List.of();
                }
                autoQueueService.tooLittleFilament(pd, j.part()).ifPresent(out::add);
            }
        }
        return out.stream().limit(3).toList();
    }

    /** Set once the first tick has rebuilt cooldowns from history; this only ever needs to run at startup. */
    private boolean cooldownsSeeded;

    /**
     * Rebuilds post-print cooldowns after a restart, from the last finish time recorded per printer.
     * <p>
     * {@code dirtyUntil} and {@code lastStates} are in-memory, so a restart wipes every hold and the printing→ready
     * edge that would have set one has already passed. Without this, deploying a few minutes after a print finished
     * left that printer immediately eligible with the part still on its bed - the exact hazard the cooldown was
     * added for, defeated by the restart that shipped it. Deploys happen far more often than they should be allowed
     * to open a safety hole.
     * <p>
     * Derived from {@code bambu-history.json} rather than persisting {@code dirtyUntil}: the finish time is ground
     * truth and already on disk, so there's no new file and no risk of a stale hold surviving longer than the print
     * it came from.
     * <p>
     * <b>Known narrow gap:</b> a print that ends during the restart itself is recorded by {@link PrintHistoryService}
     * once its printer reports in, which can be after this has run, so no cooldown is derived for it. The bed check
     * still runs on that printer; only this layer is missing for it.
     */
    private void seedCooldownsFromHistory() {
        if (cooldownsSeeded) {
            return;
        }
        cooldownsSeeded = true;
        final Duration cooldown = bedDiff.getPostPrintCooldown();
        if (cooldown.isZero()) {
            return;
        }
        final Instant now = Instant.now();
        final Map<String, Instant> lastEnd = new java.util.HashMap<>();
        historyService.getJobs().stream()
                .filter(j -> j.printer() != null && j.ended() != null)
                // "Offline" is the app losing sight of the printer, not a part landing on the bed.
                .filter(j -> !"Offline".equals(j.result()))
                .forEach(j -> lastEnd.merge(j.printer(), j.ended().toInstant(), (a, b) -> a.isAfter(b) ? a : b));
        lastEnd.forEach((printer, ended) -> {
            final Instant until = ended.plus(cooldown);
            if (until.isAfter(now)) {
                dirtyUntil.merge(printer, until, (a, b) -> a.isAfter(b) ? a : b);
                Log.infof("DispatchQueueService: %s finished a print %d min ago - restoring the remaining %d min of "
                        + "its post-print hold after the restart", printer,
                        Duration.between(ended, now).toMinutes(), Duration.between(now, until).toMinutes());
            }
        });
    }

    /**
     * Holds a printer back for a cooldown the moment it stops printing.
     * <p>
     * <b>Why this is a separate layer from the bed check:</b> in the seconds after a print ends the bed is
     * <i>certainly</i> occupied - the part that just finished is sitting on it. No camera or model is needed to
     * know that, and evaluating the bed in that window is asking a vision check to be right at the exact moment
     * being wrong is most expensive. Observed 2026-08-01: P1S finished at 02:08:45 and a bed check ran at
     * 02:09:46, 61 seconds later. The pixel diff happened to catch that one at 8.54; a mid-range reading with a
     * confident "clear" from the model would have started a print onto the part.
     * <p>
     * {@link AutoStartService} has had exactly this protection since it was written (its 3-minute settle delay,
     * "avoids racing end-of-print telemetry or a person mid-way through clearing the bed"). The dispatcher never
     * got the equivalent, so the pool route into a printer was the unprotected one.
     * <p>
     * Reuses {@code dirtyUntil} rather than adding a parallel timer, because that is honestly what this is: the
     * bed IS dirty, deterministically. Eligibility, the countdown chip on the overview and the "waiting out a
     * bed-not-clear backoff" reporting then all work with no further plumbing. Merged with {@code max} so it can
     * never shorten a longer hold already in place, such as the 20-minute one after a failed start.
     * <p>
     * This removes the guaranteed-occupied window. It is <b>not</b> a substitute for the bed check - if the part
     * is still there when the cooldown expires, only the gate can catch it.
     */
    private void observeFinishes() {
        final Instant now = Instant.now();
        printers.getPrintersDetail().forEach(pd -> {
            final String name = pd.name();
            final BambuConst.GCodeState state = pd.printer().getGCodeState();
            final BambuConst.GCodeState previous = lastStates.put(name, state);
            if (state.isPrinting()) {
                // The bed was cleared and something started: whatever was said about this printer is history,
                // so the next dirty bed / failed start on it is a new occurrence and alerts straight away.
                blockedNotifiedAt.keySet().removeIf(k -> k.endsWith("|" + name));
            }
            // First sighting (fresh start, or a printer that just connected): we never saw it printing, so there
            // is no finish to cool down from. Inventing one would stall dispatch for 5 minutes after every restart.
            //
            // UNKNOWN/OFFLINE previous is the same situation one tick later, and guarding only `previous == null`
            // missed it completely. getGCodeState() returns OFFLINE until that printer's first MQTT status lands,
            // and OFFLINE is not "ready" - so the first tick after a restart stores OFFLINE, the second sees a
            // real IDLE, and OFFLINE -> IDLE matches this edge exactly like a genuine printing -> ready finish
            // would. The result was a full post-print hold applied to EVERY printer about 90 seconds after every
            // restart: five printers x 30 min, six restarts in five days, all of it invisible except one INFO
            // line per printer claiming it had "just stopped printing" when it had been idle for hours.
            //
            // Losing sight of a printer says nothing about whether a print finished, so this cannot be treated as
            // a finish - and it does not need to be. A real finish that happened across the restart is recovered
            // by seedCooldownsFromHistory() from bambu-history.json, which uses the actual end timestamp instead
            // of assuming the print ended the moment the app came back.
            if (previous == null || previous.isError() || previous.isReady() || !state.isReady()) {
                return;
            }
            final Duration cooldown = bedDiff.getPostPrintCooldown();
            if (cooldown.isZero()) {
                return; // switched off in AI Settings
            }
            dirtyUntil.merge(name, now.plus(cooldown), (a, b) -> a.isAfter(b) ? a : b);
            Log.infof("DispatchQueueService: %s just stopped printing - held for %d min before it can take a pooled "
                    + "job, because the finished part is still on the bed", name, cooldown.toMinutes());
        });
    }

    /** {@link #readyPrinters()}, for the shelf planner: printers that could take a job right now. */
    public List<BambuPrinters.PrinterDetail> freePrinters() {
        return readyPrinters();
    }

    /** Printers that could take a pooled job right now: opted in, idle, empty local queue, not backed off or busy. */
    private List<BambuPrinters.PrinterDetail> readyPrinters() {
        final Instant now = Instant.now();
        return printers.getPrintersDetail().stream()
                .filter(pd -> autoQueueService.isPrinterEnabled(pd.name()))
                .filter(pd -> !faultHold.isHeld(pd.name()))
                .filter(pd -> !inFlight.contains(pd.name()))
                .filter(pd -> pd.printer().getGCodeState().isReady() && !pd.printer().isBlocked())
                .filter(pd -> queueService.size(pd.name()) == 0)
                // A bed a person has just cleared by hand is not waiting out anything.
                .filter(pd -> bedClear.hasPass(pd.name())
                        || dirtyUntil.getOrDefault(pd.name(), Instant.MIN).isBefore(now))
                .toList();
    }

    /** What to do with waiting order jobs on a farm that has no Ollama, where nothing hands them out. */
    static String sendByHand(final int jobs) {
        return "%d order job%s waiting for you: pick a printer under \"Send to\" on the Automation page. Only farms with AI bed checks do that by themselves."
                .formatted(jobs, jobs == 1 ? " is" : "s are");
    }

    /** The same with {@link AutoQueueService#isBedClearedStartsOrders} on, when no bed was cleared just now. */
    static String clearABed(final int jobs) {
        return "%d order job%s waiting for a clear bed: press Bed cleared on a printer with the right filament, or pick one under \"Send to\" on the Automation page."
                .formatted(jobs, jobs == 1 ? " is" : "s are");
    }

    /** Free printers whose bed a person marked clear a moment ago. */
    private List<BambuPrinters.PrinterDetail> clearedByHand() {
        return readyPrinters().stream().filter(pd -> bedClear.hasPass(pd.name())).toList();
    }

    /** One job for each of those. Every one has the pass, so no camera is asked. */
    private void startOnCleared() {
        boolean claimed = false;
        for (final BambuPrinters.PrinterDetail pd : clearedByHand()) {
            claimed |= tryDispatch(pd);
        }
        if (!claimed) {
            reportNoCandidate();
        }
    }

    /**
     * Runs a dispatch pass now instead of at the next minute tick - for the "Bed cleared" button, where the
     * whole point is not to wait.
     */
    public void passNow() {
        tick();
    }

    /**
     * "Dispatch now" from the Automation overview: you just cleared the beds and don't want to wait out the
     * per-printer dirty backoff or a job's retry backoff. Clears both, then runs a dispatch pass immediately.
     * Parked jobs stay parked - those failed for a reason a cleared bed doesn't fix; retry them individually.
     * <p>
     * The bed checks themselves are asynchronous, so the returned message describes what was kicked off, not
     * what started - prints begin over the following seconds as each printer's check comes back.
     */
    public String dispatchNow() {
        if (pool.isEmpty()) {
            return "No order jobs are waiting in the dispatch pool.";
        }
        if (!autoStartService.isGloballyEnabled()) {
            return "Auto-Start master switch is OFF - turn it on first, nothing can start automatically.";
        }
        if (!aiService.isConfigured()) {
            if (!autoQueueService.isBedClearedStartsOrders()) {
                return sendByHand(pool.size());
            }
            if (clearedByHand().isEmpty()) {
                return clearABed(pool.size());
            }
            jobBackoff.clear();
            clearBlocked();
            final int waiting = pool.size();
            startOnCleared();
            return getBlockedStatus().orElse("Starting %d of %d waiting job(s).".formatted(waiting - pool.size(), waiting));
        }
        if (!aiService.isEnabled()) {
            return "AI checks are off, so the bed-clear gate can't run (fail-closed). Turn AI Checks on first.";
        }
        dirtyUntil.clear();
        jobBackoff.clear();
        clearBlocked();
        boolean claimed = false;
        final List<BambuPrinters.PrinterDetail> ready = readyPrinters();
        for (final BambuPrinters.PrinterDetail pd : ready) {
            claimed |= tryDispatch(pd);
        }
        if (!claimed) {
            reportNoCandidate();
            return getBlockedStatus().orElse("%d job(s) waiting, but no printer can take one right now.".formatted(pool.size()));
        }
        return "Checking %d printer(s) now - each job starts as soon as its bed is confirmed clear.".formatted(ready.size());
    }

    /** A pending job matched to a printer that can print it right now, with the resolved AMS slot for that printer. */
    /**
     * @param extras the other pool jobs this one print also covers. Empty for a P1. On the H2D a part's file can
     *               hold several pieces, and the pool counts in pieces, so one H2D print claims that many jobs of
     *               the same part from the same order: {@code job} is the one that is queued and tracked, the
     *               extras leave the pool with it and must come back with it if the print does not happen.
     */
    private record Match(PendingJob job, Integer slot, List<PendingJob> extras) {

        int pieces() {
            return 1 + extras.size();
        }

        /** The job and the rest of its plate. */
        List<PendingJob> all() {
            final List<PendingJob> out = new ArrayList<>();
            out.add(job);
            out.addAll(extras);
            return out;
        }
    }

    /**
     * A job whose print command was accepted, awaiting confirmation that the printer actually started.
     * <p>
     * Holds the whole {@link PendingJob}, not a copy of its part and order. The job's <b>id</b> is what
     * {@code jobFailures} and {@code jobParked} are keyed by, and losing it is what let a broken job retry
     * forever - see {@link #verifyStarts}.
     */
    private record PendingStart(String printer, PendingJob job, Instant deadline, List<PendingJob> extras,
            Instant sentAt, boolean warned) {

        MappingPart part() {
            return job.part();
        }

        OrderRef orderRef() {
            return job.orderRef();
        }
    }

    /**
     * Confirms that dispatched jobs actually started printing, and recovers the ones that didn't.
     * <p>
     * {@code startNext} returning success only means the print command was <b>accepted</b> - it removes the entry
     * from the queue and reports success as soon as the MQTT command is sent. If the printer then never starts
     * (the classic cause is the file missing from <i>that</i> printer's SD card), the job has left the pool AND the
     * queue: it vanishes, the order silently under-prints, and nothing says a word. So we check back.
     * <p>
     * On a non-start the job goes back into the pool and the printer gets a long backoff, which naturally routes
     * the retry to a different printer - the same recovery the HA automation did by trying the next printer.
     */
    private void verifyStarts() {
        if (pendingStarts.isEmpty()) {
            return;
        }
        final Instant now = Instant.now();
        for (final PendingStart ps : List.copyOf(pendingStarts.values())) {
            if (now.isBefore(ps.deadline())) {
                continue;
            }
            final BambuConst.GCodeState state = printers.getPrinterDetail(ps.printer())
                    .map(d -> d.printer().getGCodeState())
                    .orElse(BambuConst.GCodeState.OFFLINE);
            final StartVerdict verdict = judgeStart(state,
                    historyService.startedSince(ps.printer(), ps.sentAt().minus(START_CLOCK_SLACK)));
            if (verdict == StartVerdict.UNKNOWN) {
                // Can't see the printer. Its print may well be running: returning the job now is how a plate gets
                // printed twice. It stays assigned until the printer reports again; the person hears once.
                if (!ps.warned() && Duration.between(ps.sentAt(), now).compareTo(START_UNKNOWN_WARN) >= 0) {
                    pendingStarts.put(ps.printer(), new PendingStart(ps.printer(), ps.job(), ps.deadline(), ps.extras(),
                            ps.sentAt(), true));
                    events.record(ps.orderRef(), OrderEventService.PROBLEM, ps.printer(),
                            "%s hasn't reported since the job was sent - kept assigned to it until it does".formatted(ps.printer()));
                    notificationService.notifyEvent("dispatch_blocked", ps.printer(),
                            "%s has not reported since %s was sent to it %d minutes ago, so it isn't known whether it started%s. The job stays assigned to %s and is NOT sent anywhere else until it reports again - check the printer."
                                    .formatted(ps.printer(), ps.part().path(), Duration.between(ps.sentAt(), now).toMinutes(),
                                            ps.orderRef() == null ? "" : " (" + ps.orderRef().label() + ")", ps.printer()));
                }
                continue;
            }
            pendingStarts.remove(ps.printer());
            save();
            if (verdict == StartVerdict.STARTED) {
                continue; // under way, paused, or already ended - an ended print is PrintQueueService.onJobEnded's
            }
            dirtyUntil.put(ps.printer(), now.plus(START_FAIL_BACKOFF));
            events.record(ps.orderRef(), OrderEventService.PROBLEM, ps.printer(),
                    "%s accepted %s but never started it - back in the pool; %s held %d min".formatted(ps.printer(),
                            OrderEventService.baseName(ps.part().path()), ps.printer(), START_FAIL_BACKOFF.toMinutes()));
            // recordJobFailure, NOT enqueue. enqueue() mints a fresh UUID, so every retry looked like a brand
            // new job to the failure counter and MAX_JOB_FAILURES was never reached: one wrong file retried
            // every 24 minutes for hours, burning an AI check and a chamber-light cycle each time, and the
            // "parked" state that exists precisely for this never engaged. Returning the SAME job makes the
            // count accumulate and the job park on the third attempt like any other permanent failure.
            recordJobFailure(ps.job(), ps.printer(),
                    "the printer accepted the command but never started - the file may be missing from its SD "
                    + "card, or the copy on the card is corrupt and cannot be parsed");
            // The rest of a multi-piece plate goes back as it was: free for the P1s, or for another try here.
            ps.extras().forEach(this::returnToPool);
            reportBlocked("start-failed|" + ps.printer(),
                    "%s accepted the print command but never started %s%s - the file may be missing from that printer's SD card. Put back in the dispatch pool; %s is held for %d minutes so it goes to another printer."
                            .formatted(ps.printer(), ps.part().path(),
                                    ps.orderRef() == null ? "" : " (" + ps.orderRef().label() + ")",
                                    ps.printer(), START_FAIL_BACKOFF.toMinutes()),
                    ps.printer(), null, BlockKind.ATTENTION, true);
        }
    }

    /** What the start check concluded. */
    enum StartVerdict {
        /** The print began: it is under way or paused now, or it began and has already ended. */
        STARTED,
        /** The printer can't be seen, so whether it began can't be told - keep waiting. */
        UNKNOWN,
        /** The printer is idle and never began a print after the command. */
        NOT_STARTED
    }

    /**
     * Whether a sent job began, from the printer's state now and whether print history saw a print begin on it
     * after the command was sent.
     * <p>
     * Only PREPARE, SLICING and RUNNING used to count. A plate that began and then paused at the 90-second check
     * (a filament runout, an AMS load error, the failure check pausing it) was taken for a failed start and put
     * back in the pool while the original could still be resumed - one plate printed twice. A print that began
     * and failed within the 90 seconds was put back here AND retried by PrintQueueService.onJobEnded.
     */
    static StartVerdict judgeStart(final BambuConst.GCodeState state, final boolean historySawStart) {
        if (state == null || state == BambuConst.GCodeState.OFFLINE || state == BambuConst.GCodeState.UNKNOWN) {
            return StartVerdict.UNKNOWN;
        }
        if (state.isPrinting() || state == BambuConst.GCodeState.PAUSE || historySawStart) {
            return StartVerdict.STARTED;
        }
        return StartVerdict.NOT_STARTED;
    }

    /** The verdict of a start nobody had to check. */
    static final String CLEARED_BY_HAND = "Bed marked clear by hand - camera check skipped";

    /**
     * The bed-check verdict for the dispatch notification, so Discord doubles as an audit trail of every decision.
     *
     * @param verdict what let this job through. The last check on record is an older one when no check was run.
     */
    private String bedVerdict(final String printerName, final String verdict) {
        if (CLEARED_BY_HAND.equals(verdict)) {
            return "\n\u21b3 " + verdict;
        }
        return aiService.getLastCheck(printerName)
                .filter(c -> "bed-clear".equals(c.checkType()))
                // Name the number AND its limit. "[pixel diff 18.62]" was the score (max of mean and worst block)
                // while the gate compares the mean - so an alert could show a figure three times the limit for a
                // check that legitimately passed, which is worse than showing nothing.
                .map(c -> "\n↳ Bed check: %s%s".formatted(truncate(c.description(), 300),
                        c.pixelDiff() == null ? ""
                                : " [pixel diff mean %.2f / limit %.1f]".formatted(c.pixelDiff(), bedDiff.getThreshold())))
                .orElse("");
    }

    private static String truncate(final String s, final int max) {
        if (s == null || s.isBlank()) {
            return "(no detail)";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** @return true if a job was claimed and a bed check started for this printer. */
    private boolean tryDispatch(final BambuPrinters.PrinterDetail pd) {
        // One un-verified dispatch per printer at a time.
        //
        // A printer that accepted a command but hasn't started yet still reports READY, so without this the
        // dispatcher hands it another job on the very next pass. That happened for real: P1P was given three
        // jobs from one order inside two minutes, none of which it could start. Worse, pendingStarts is keyed by
        // PRINTER, so each new dispatch overwrote the previous printer's pending verification - the first two
        // jobs left both the pool and the queue and were never checked on again, which is precisely the silent
        // under-print the verification was written to prevent.
        //
        // Waiting is free here: if the printer really did start, the entry clears on the next verify pass and
        // the job goes out moments later. If it didn't, we find out before spending anything else on it.
        if (pendingStarts.containsKey(pd.name())) {
            return false;
        }
        // Two passes can run at once (the minute tick and a pressed "Bed cleared"): only one gets the printer.
        if (!inFlight.add(pd.name())) {
            return false;
        }
        // Claim the job up front: two printers checked concurrently must never end up printing the same copy.
        final Optional<Match> matchOpt;
        try {
            matchOpt = claimJobFor(pd);
        } catch (RuntimeException ex) {
            inFlight.remove(pd.name()); // or this printer would get nothing more until a restart
            throw ex;
        }
        if (matchOpt.isEmpty()) {
            inFlight.remove(pd.name());
            return false; // no dispatchable job whose filament this printer has loaded
        }
        final Match match = matchOpt.get();
        final PendingJob job = match.job();
        if (bedClear.usePass(pd.name())) {
            // Someone pressed "Bed cleared" for this printer. That is a better answer to "is the bed clear"
            // than the camera can give, so the check is skipped - once; the pass is spent here.
            Log.infof("DispatchQueueService: %s: bed was marked clear by hand - dispatching without a camera check",
                    pd.name());
            try {
                completeDispatch(pd, match, Optional.of(new OllamaService.AiResult(true, OllamaService.Severity.OK,
                        CLEARED_BY_HAND)), null);
            } finally {
                inFlight.remove(pd.name());
            }
            return true;
        }
        boolean handedOff = false;
        try {
            aiService.checkBedClear(pd.name(), "auto-start").whenComplete((result, throwable) -> {
                try {
                    completeDispatch(pd, match, result, throwable);
                } finally {
                    inFlight.remove(pd.name());
                }
            });
            handedOff = true;
        } finally {
            if (!handedOff) {
                // checkBedClear threw before returning a future (e.g. executor shutting down) - don't strand the job
                match.extras().forEach(this::returnToPool);
                returnToPool(job);
                inFlight.remove(pd.name());
            }
        }
        return handedOff;
    }

    /**
     * Tells the person, once, when a printer's bed check looks like it is turning work away for no reason.
     * <p>
     * On 2026-12-10 a duplicate print was stopped 50 s in, during bed levelling, and P1S's bed stayed parked far
     * lower than in its reference photo. Every check from then on refused it - pixel 6.5 against 6.0, the AI
     * imagining a "round object" on an empty plate - and the two orders that came in went to P1S-3 instead.
     * Nothing waited, so nothing nagged: P1S was silently out of the farm for days.
     * <p>
     * Warns when the refusal is doubtful on its face (the AI saw an empty bed, only the pixel compare refused it),
     * or when the same printer refuses again on a separate occasion without anyone clearing it in between. Once
     * per run of refusals; the run ends when the printer takes a job (a hand-pressed Bed cleared included).
     */
    private void noteRefusal(final String printer, final String description, final byte[] frame) {
        final Instant now = Instant.now();
        final Refusals r = refusals.compute(printer, (k, old) -> next(old, now));
        final Optional<String> why = doubt(description).or(() -> r.occasions() >= 2
                ? Optional.of("it has turned work away on %d separate occasions since %s and nobody has cleared it - other printers took the jobs"
                        .formatted(r.occasions(), java.time.format.DateTimeFormatter.ofPattern("EEE h:mm a")
                                .format(r.first().atZone(java.time.ZoneId.systemDefault()))))
                : Optional.empty());
        if (why.isEmpty() || r.warned()) {
            return;
        }
        refusals.computeIfPresent(printer, (k, v) -> new Refusals(v.occasions(), v.first(), v.last(), true));
        Log.warnf("DispatchQueueService: %s keeps refusing work on its bed check: %s", printer, why.get());
        notificationService.notifyEvent("bed_check_stuck", printer, ("%s keeps refusing work on its bed check: %s. "
                + "Last check: %s.%n%nIf its bed is empty, it is probably parked at an unusual height - a stopped start "
                + "or a very tall print leaves it lower than in its reference photo. Press Bed cleared and the next "
                + "job starts without the camera check. If a part is on it, take it off first.")
                .formatted(printer, why.get(), lastVerdict(description)), frame);
    }

    /** The run after one more refusal at {@code now}. */
    static Refusals next(final Refusals old, final Instant now) {
        if (old == null) {
            return new Refusals(1, now, now, false);
        }
        final boolean newOccasion = Duration.between(old.last(), now).compareTo(REFUSAL_OCCASION_GAP) >= 0;
        return new Refusals(old.occasions() + (newOccasion ? 1 : 0), old.first(), now, old.warned());
    }

    private static final java.util.regex.Pattern PIXEL_MEAN = java.util.regex.Pattern.compile("mean (\\d+(?:\\.\\d+)?)");

    /** A refusal that is doubtful on its face: the AI saw an empty bed and only the pixel compare refused it. */
    static Optional<String> doubt(final String description) {
        if (description == null || !description.contains("BLOCKED by pixel check")
                || !description.matches("(?s).*AI said:\\s*Objects:\\s*none.*")) {
            return Optional.empty();
        }
        final java.util.regex.Matcher m = PIXEL_MEAN.matcher(description);
        return Optional.of("the AI saw an empty bed, but the picture doesn't match its empty-bed reference photo%s"
                .formatted(m.find() ? " (pixel %s)".formatted(m.group(1)) : ""));
    }

    /** The check's verdict in one line: "Objects: a round object" / "pixel 6.37 over 6.0, AI saw nothing". */
    static String lastVerdict(final String description) {
        if (description == null || description.isBlank()) {
            return "no description";
        }
        final String line = description.lines().filter(l -> !l.isBlank()).findFirst().orElse("").strip();
        return line.length() <= 140 ? line : line.substring(0, 137) + "...";
    }

    /**
     * Why the bed-clear check produced no verdict, in the words of whoever actually knows.
     * <p>
     * This alert used to read "(Ollama unreachable, timed out, or no camera snapshot)" - three causes with
     * completely different fixes, and no indication which one had happened. It sent a person to check a
     * perfectly healthy Ollama while the real fault was the mediamtx camera relay not publishing. The
     * information was never missing: {@link PrintAiService} records "No camera snapshot available" or "AI did
     * not answer (Ollama error or timeout)" on the way out, and {@code completeDispatch} already fetches that
     * same record for its snapshot. It just threw the reason away and guessed out loud instead.
     * <p>
     * Falls back to the old wording only when there is genuinely nothing recorded, so the alert degrades to
     * vague rather than to wrong.
     */
    private String whyCheckFailed(final String printerName, final Throwable throwable) {
        if (throwable != null) {
            // CompletableFuture wraps whatever was thrown; the wrapper's message is noise, the cause's is not.
            final Throwable cause = throwable instanceof CompletionException && throwable.getCause() != null
                    ? throwable.getCause() : throwable;
            final String message = cause.getMessage();
            return message == null || message.isBlank() ? cause.getClass().getSimpleName() : message;
        }
        // Must be this printer's own bed-clear attempt: a concurrent failure check on the same printer would
        // otherwise supply its description here and explain the wrong thing.
        return aiService.getLastCheck(printerName)
                .filter(r -> "bed-clear".equals(r.checkType()) && r.good() == null)
                .map(PrintAiService.CheckRecord::description)
                .filter(d -> d != null && !d.isBlank())
                .orElse("no reason recorded - Ollama unreachable, timed out, or no camera snapshot");
    }

    private void completeDispatch(final BambuPrinters.PrinterDetail pd, final Match match,
            final Optional<OllamaService.AiResult> result, final Throwable throwable) {
        final PendingJob job = match.job();
        // Tracks whether the job has been handed over for printing. Anything else - including an unexpected
        // exception - must put the claimed job back, or it silently vanishes from the order.
        boolean consumed = false;
        try {
            final boolean answered = throwable == null && result != null && result.isPresent();
            final boolean clear = answered && result.get().positive();
            if (!clear) {
                dirtyUntil.put(pd.name(), Instant.now().plus(DIRTY_BACKOFF));
                if (ShelfPlanService.isShelf(job.orderRef())) {
                    // A stock print does not wait for a bed like an order does, and is no reason to nag about one:
                    // drop it, and the planner tries again later on whichever printer is free.
                    consumed = true;
                    forget(job.id());
                    match.extras().forEach(e -> forget(e.id()));
                    save();
                    shelf.get().onDropped(job, pd.name(), answered ? "its bed is not clear" : "the bed check couldn't run");
                    return;
                }
                final byte[] frame = aiService.getLastCheck(pd.name()).map(PrintAiService.CheckRecord::snapshot).orElse(null);
                if (answered) {
                    noteRefusal(pd.name(), result.get().description(), frame);
                    events.record(job.orderRef(), OrderEventService.BED, pd.name(),
                            "Bed not clear: " + lastVerdict(result.get().description()));
                    reportBlocked("bed-dirty|" + pd.name(),
                            "%s: bed is not clear, so a waiting order job wasn't started (%d in the pool). It will go to whichever eligible printer clears first."
                                    .formatted(pd.name(), pool.size() + 1), pd.name(), frame);
                } else {
                    events.record(job.orderRef(), OrderEventService.BED, pd.name(),
                            "Bed check couldn't run: " + whyCheckFailed(pd.name(), throwable));
                    reportBlocked("ai-unavailable|" + pd.name(),
                            "%s: the AI bed-clear check couldn't run (%s), so a waiting order job wasn't started (%d in the pool)."
                                    .formatted(pd.name(), whyCheckFailed(pd.name(), throwable), pool.size() + 1),
                            pd.name(), frame);
                }
                return;
            }
            // The last gate. The bed check took 20-60 s and the world moved on: the job may have been withdrawn
            // (removed by hand, or its order cancelled), the printer held or taken out of auto-queue, the master
            // switch turned off, or a job put in the printer's own queue - which startNext would have started in
            // place of this one. Checked, queued and started as one step under both locks, so none of that can
            // slip in between.
            final SendOutcome outcome;
            synchronized (sendLock) {
                final List<PendingJob> gone = match.all().stream()
                        .filter(j -> withdrawn.contains(j.id()) || cancelled(j.orderRef()))
                        .toList();
                if (!gone.isEmpty()) {
                    consumed = true;
                    gone.forEach(j -> {
                        forget(j.id());
                        events.record(j.orderRef(), OrderEventService.WITHDRAWN, pd.name(),
                                "%s withdrawn during its bed check on %s - not sent".formatted(OrderEventService.baseName(j.part().path()), pd.name()));
                    });
                    match.all().stream().filter(j -> !gone.contains(j)).forEach(this::returnToPool);
                    save();
                    Log.infof("DispatchQueueService: %s: %s was withdrawn or its order cancelled during the bed check - not sent",
                            pd.name(), job.part().path());
                    return;
                }
                outcome = queueService.underLock(() -> {
                    final Optional<String> notNow = stillEligible(autoStartService.isGloballyEnabled(),
                            autoQueueService.isPrinterEnabled(pd.name()), faultHold.isHeld(pd.name()),
                            queueService.size(pd.name()),
                            pd.printer().getGCodeState().isReady() && !pd.printer().isBlocked(), pd.name());
                    if (notNow.isPresent()) {
                        return new SendOutcome(notNow.get(), null);
                    }
                    final Optional<String> error = queuer.queuePart(job.part(), pd.name(), match.slot(), job.orderRef(), job.id(), job.retry());
                    if (error.isPresent()) {
                        return new SendOutcome(null, error.get());
                    }
                    match.all().forEach(j -> claimed.remove(j.id()));
                    queueService.startNext(pd.name(), "auto-start",
                            () -> onSent(pd, match, result.get().description()),
                            err -> {
                                Log.warnf("DispatchQueueService: %s: start failed after dispatch: %s", pd.name(), err);
                                // The wrong-printer gate in PrintQueueService took the entry out of this printer's queue:
                                // give the job back to the pool so the order isn't short a part
                                if (err != null && err.contains(": refused - ")) {
                                    events.record(job.orderRef(), OrderEventService.PROBLEM, pd.name(), "Refused to start: "
                                            + err.substring(err.indexOf(": refused - ") + 12));
                                    pendingStarts.remove(pd.name());
                                    match.extras().forEach(this::returnToPool);
                                    returnToPool(job);
                                } else if (!autoStartService.isEnabled(pd.name()) && queueService.takeJob(pd.name(), job.id())) {
                                    // Still first in this printer's own queue, which nothing starts by itself when its
                                    // auto-start is off: the job would sit there and keep the printer from any other.
                                    dirtyUntil.put(pd.name(), Instant.now().plus(DIRTY_BACKOFF));
                                    match.extras().forEach(this::returnToPool);
                                    recordJobFailure(job, pd.name(), String.valueOf(err));
                                }
                            });
                    return new SendOutcome(null, null);
                });
            }
            if (outcome.notNow() != null) {
                events.record(job.orderRef(), OrderEventService.NOTE, pd.name(),
                        "Bed on %s was clear, but %s during the check - back in the pool".formatted(pd.name(), outcome.notNow()));
                Log.infof("DispatchQueueService: %s: bed was clear but %s during the check - %s goes back to the pool",
                        pd.name(), outcome.notNow(), job.part().path());
                return; // the finally puts the jobs back
            }
            if (outcome.queueError() != null) {
                consumed = true; // recordJobFailure puts it back itself, with backoff
                match.extras().forEach(this::returnToPool);
                recordJobFailure(job, pd.name(), outcome.queueError());
                return;
            }
            consumed = true;
            forget(job.id());
            match.extras().forEach(e -> forget(e.id()));
            save();
            clearBlocked();
            refusals.remove(pd.name());
        } catch (RuntimeException ex) {
            Log.errorf(ex, "DispatchQueueService: %s: dispatch failed unexpectedly: %s", pd.name(), ex.getMessage());
        } finally {
            if (!consumed) {
                match.extras().forEach(this::returnToPool);
                returnToPool(job);
            }
        }
    }

    /** How the last gate before sending ended: not now (why), the queue refused it (why), or sent (both null). */
    private record SendOutcome(String notNow, String queueError) {
    }

    /**
     * Why a dispatch whose bed check passed must not be sent after all, or empty to send it. Everything the
     * dispatcher checked before the bed check, checked again after it.
     */
    static Optional<String> stillEligible(final boolean masterSwitchOn, final boolean optedIn, final boolean held,
            final int queued, final boolean ready, final String printer) {
        if (!masterSwitchOn) {
            return Optional.of("the Auto-Start master switch was turned off");
        }
        if (!optedIn) {
            return Optional.of("%s was taken out of auto-queue".formatted(printer));
        }
        if (held) {
            return Optional.of("%s was put on hold".formatted(printer));
        }
        if (queued > 0) {
            return Optional.of("a job was put in %s's own queue".formatted(printer));
        }
        if (!ready) {
            return Optional.of("%s stopped being ready".formatted(printer));
        }
        return Optional.empty();
    }

    /** The print command for a dispatched job was accepted. */
    private void onSent(final BambuPrinters.PrinterDetail pd, final Match match, final String verdict) {
        final PendingJob job = match.job();
        events.record(job.orderRef(), OrderEventService.SENT, pd.name(), "Sent to %s: %s%s - bed: %s".formatted(pd.name(),
                OrderEventService.baseName(job.part().pathFor(pd.printer().getModel()).orElse(job.part().path())),
                match.pieces() > 1 ? " (one plate of %d pieces)".formatted(match.pieces()) : "", lastVerdict(verdict)));
        Log.infof("DispatchQueueService: dispatched %s to %s (%d left in pool)", job.part().path(), pd.name(), pool.size());
        // The command was accepted - but "accepted" isn't "printing". Verify shortly.
        // Not while rehearsing: nothing was sent, so the printer will still be idle in 90s and
        // every simulated dispatch would "fail" verification, dumping the job back into the pool
        // and holding the printer for 20 minutes.
        if (!simulation.isEnabled()) {
            final Instant now = Instant.now();
            pendingStarts.put(pd.name(), new PendingStart(pd.name(), job, now.plus(START_VERIFY_AFTER), match.extras(),
                    now, false));
            save();
        }
        notificationService.notifyEvent("auto_start", pd.name(),
                (ShelfPlanService.isShelf(job.orderRef()) ? "Started a shelf stock print on %s: %s%s%s%s"
                        : "Dispatched order job to %s: %s%s%s%s").formatted(pd.name(),
                        job.part().pathFor(pd.printer().getModel()).orElse(job.part().path()),
                        match.pieces() > 1 ? " - one plate of %d pieces".formatted(match.pieces()) : "",
                        job.orderRef() == null ? "" : " (" + job.orderRef().label() + ")",
                        bedVerdict(pd.name(), verdict)),
                CLEARED_BY_HAND.equals(verdict) ? null
                        : aiService.getLastCheck(pd.name()).map(PrintAiService.CheckRecord::snapshot).orElse(null));
    }

    /**
     * A job failed to queue (missing library file, unreadable plate, …). Put it back with a retry backoff so the
     * dispatcher doesn't burn an AI check + chamber-light cycle on it every single minute, and park it entirely
     * after a few attempts so a permanently broken mapping can't keep the pool busy.
     */
    private void recordJobFailure(final PendingJob job, final String printerName, final String error) {
        returnToPool(job);
        final int failures = jobFailures.merge(job.id(), 1, Integer::sum);
        Log.warnf("DispatchQueueService: %s: could not queue %s (attempt %d): %s", printerName, job.part().path(), failures, error);
        events.record(job.orderRef(), OrderEventService.PROBLEM, printerName, failures >= MAX_JOB_FAILURES
                ? "Parked after %d failed attempts: %s - retry it on the Automation page".formatted(failures, error)
                : "Couldn't start on %s (attempt %d): %s".formatted(printerName, failures, error));
        if (failures >= MAX_JOB_FAILURES) {
            jobParked.put(job.id(), error);
            jobBackoff.remove(job.id());
            reportBlocked("job-parked|" + job.id(),
                    "Order job %s%s was parked after %d failed attempts: %s. Fix it and hit retry on the Automation page, or remove it."
                            .formatted(job.part().path(), job.orderRef() == null ? "" : " (" + job.orderRef().label() + ")",
                                    failures, error), printerName, null);
        } else {
            jobBackoff.put(job.id(), Instant.now().plus(JOB_RETRY_BACKOFF));
        }
    }

    /**
     * Returns a claimed job to the pool (dispatch didn't happen). Kept at the front so it stays first in line.
     * The {@link #save()} deliberately happens outside the {@code pool} monitor: {@code save()} is synchronized on
     * {@code this} and copies the pool (taking the pool monitor), so holding pool→this here would invert the lock
     * order and could deadlock.
     */
    private void returnToPool(final PendingJob job) {
        // Withdrawn while it was out (removed by hand, order cancelled): dropped, never put back.
        if (withdrawn.contains(job.id()) || cancelled(job.orderRef())) {
            forget(job.id());
            save();
            Log.infof("DispatchQueueService: %s was withdrawn or its order cancelled - not put back in the pool", job.part().path());
            return;
        }
        claimed.remove(job.id());
        final boolean added;
        synchronized (pool) {
            added = pool.stream().noneMatch(j -> j.id().equals(job.id()));
            if (added) {
                pool.add(0, job);
            }
        }
        if (added) {
            save();
        }
    }

    /**
     * Atomically claims the oldest dispatchable job whose required filament this printer currently has loaded.
     * Skips jobs that are parked or inside their retry backoff.
     */
    private Optional<Match> claimJobFor(final BambuPrinters.PrinterDetail pd) {
        final Instant now = Instant.now();
        synchronized (pool) {
            // Two passes: every order job is considered before any shelf stock job (ShelfPlanService), whatever
            // order they were added in - a stock print must never take the printer an order could have had.
            for (int n = 0; n < pool.size() * 2; n++) {
                final int i = n % pool.size();
                final PendingJob job = pool.get(i);
                if ((n < pool.size()) == ShelfPlanService.isShelf(job.orderRef())) {
                    continue;
                }
                if (jobParked.containsKey(job.id()) || jobBackoff.getOrDefault(job.id(), Instant.MIN).isAfter(now)) {
                    continue;
                }
                final Optional<AutoQueueService.Candidate> c = autoQueueService.resolveForStart(pd, job.part());
                if (c.isEmpty() || leftToOthers(job, pd.name(), now)) {
                    continue;
                }
                final int pieces = job.part().yieldFor(pd.printer().getModel());
                if (pieces <= 1) {
                    pool.remove(i);
                    claimed.put(job.id(), job);
                    return Optional.of(new Match(job, c.get().resolvedSlot(), List.of()));
                }
                // This printer's file for the part makes several pieces (an H2D plate of two). It takes a full
                // plate's worth - the same part, for the same order, all still waiting - or it leaves the job
                // for a P1. A half-used plate would print a piece nobody ordered.
                final List<PendingJob> extras = new ArrayList<>();
                if (job.orderRef() != null) {
                    final String partKey = StockService.partKey(job.part());
                    for (int k = 0; k < pool.size() && extras.size() < pieces - 1; k++) {
                        final PendingJob other = pool.get(k);
                        if (k == i || other.orderRef() == null || jobParked.containsKey(other.id())
                                || jobBackoff.getOrDefault(other.id(), Instant.MIN).isAfter(now)) {
                            continue;
                        }
                        if (other.orderRef().market().equals(job.orderRef().market())
                                && other.orderRef().orderId().equals(job.orderRef().orderId())
                                && partKey.equals(StockService.partKey(other.part()))) {
                            extras.add(other);
                        }
                    }
                }
                if (extras.size() < pieces - 1) {
                    continue;
                }
                pool.remove(job);
                pool.removeAll(extras);
                claimed.put(job.id(), job);
                extras.forEach(e -> claimed.put(e.id(), e));
                return Optional.of(new Match(job, c.get().resolvedSlot(), List.copyOf(extras)));
            }
        }
        return Optional.empty();
    }

    // -------------------------------------------------------------------------
    // Blocked reporting (Automation overview + notification)
    // -------------------------------------------------------------------------

    /** How serious a hold is: {@link #WAITING} resolves itself, {@link #ATTENTION} needs you. */
    public enum BlockKind {
        /** Normal congestion - every printer is busy. Shown in amber, notified once per occurrence. */
        WAITING,
        /** Something needs a human: no filament, nothing opted in, AI down, bed dirty, jobs parked. */
        ATTENTION
    }

    /** Why the dispatch pool isn't moving right now, or empty when it is (or has nothing waiting). */
    public Optional<String> getBlockedStatus() {
        return Optional.ofNullable(blockedStatus);
    }

    /** The reason code behind {@link #getBlockedStatus()}, e.g. {@code auto-start-off} or {@code bed-dirty|P1S}. */
    public Optional<String> getBlockedKey() {
        return Optional.ofNullable(blockedKey);
    }

    /** Severity of the current hold - drives amber vs red in the UI. */
    public BlockKind getBlockedKind() {
        return blockedKind;
    }

    // -------------------------------------------------------------------------
    // Live countdowns (Automation overview) - so a waiting pipeline never looks stuck
    // -------------------------------------------------------------------------

    /** Time until the next dispatcher pass. Empty before the first tick. */
    public Optional<Duration> getNextTickIn() {
        final Instant t = lastTick;
        return t == null ? Optional.empty() : Optional.of(nonNegative(Duration.between(Instant.now(), t.plus(TICK_INTERVAL))));
    }

    /** Time until this printer's bed is re-checked after a not-clear result, if it's backed off. */
    public Optional<Duration> getBedBackoffRemaining(final String printerName) {
        final Instant until = dirtyUntil.get(printerName);
        return until == null || !until.isAfter(Instant.now())
                ? Optional.empty() : Optional.of(nonNegative(Duration.between(Instant.now(), until)));
    }

    /** Time until a just-dispatched job is confirmed to have actually started on this printer. */
    public Optional<Duration> getStartVerifyRemaining(final String printerName) {
        final PendingStart ps = pendingStarts.get(printerName);
        return ps == null ? Optional.empty() : Optional.of(nonNegative(Duration.between(Instant.now(), ps.deadline())));
    }

    /** Printers currently running a bed check for a dispatch. */
    public Set<String> getCheckingPrinters() {
        return Set.copyOf(inFlight);
    }

    /** Waiting jobs held in a retry backoff after a queue failure, with the time left on the longest. */
    public Optional<Duration> getJobRetryRemaining() {
        final Instant now = Instant.now();
        return jobBackoff.values().stream()
                .filter(t -> t.isAfter(now))
                .max(Instant::compareTo)
                .map(t -> nonNegative(Duration.between(now, t)));
    }

    /** Soonest a pooled job could start, i.e. when the first busy printer finishes. Empty if none are printing. */
    public Optional<String> getNextFree() {
        return printers.getPrintersDetail().stream()
                .filter(pd -> autoQueueService.isPrinterEnabled(pd.name()))
                .filter(pd -> pd.printer().getGCodeState().isPrinting())
                .filter(pd -> pd.printer().getRemainingMinutes() >= 0)
                .min(Comparator.comparingInt(pd -> pd.printer().getRemainingMinutes()))
                .map(pd -> "%s in %s".formatted(pd.name(), formatMinutes(pd.printer().getRemainingMinutes())));
    }

    static String formatMinutes(final int minutes) {
        return minutes >= 60 ? "%dh %02dm".formatted(minutes / 60, minutes % 60) : "%dm".formatted(minutes);
    }

    private static Duration nonNegative(final Duration d) {
        return d.isNegative() ? Duration.ZERO : d;
    }

    /** Number of pooled jobs parked after repeated failures. */
    public int parkedCount() {
        return (int) List.copyOf(pool).stream().filter(j -> jobParked.containsKey(j.id())).count();
    }

    private void reportBlocked(final String reasonKey, final String message, final String printerName, final byte[] frame) {
        reportBlocked(reasonKey, message, printerName, frame, BlockKind.ATTENTION, true);
    }

    /**
     * @param repeat whether to re-notify every {@link #BLOCKED_NOTIFY_INTERVAL} while the condition persists.
     *               True for things needing a human (a dirty bed won't clear itself). False for states that
     *               resolve on their own - "all printers are busy" pings once, not every half hour for a 6h print.
     */
    private void reportBlocked(final String reasonKey, final String message, final String printerName,
            final byte[] frame, final BlockKind kind, final boolean repeat) {
        blockedStatus = message;
        blockedKey = reasonKey;
        blockedKind = kind;
        final Instant last = blockedNotifiedAt.get(reasonKey);
        if (last != null && (!repeat || last.isAfter(Instant.now().minus(BLOCKED_NOTIFY_INTERVAL)))) {
            Log.debugf("DispatchQueueService: still held (%s) - notification throttled", reasonKey);
            return;
        }
        blockedNotifiedAt.put(reasonKey, Instant.now());
        if ("waiting-for-printer".equals(reasonKey) && notificationService.isEventSuppressed(FARM_BUSY)) {
            Log.infof("DispatchQueueService: %s", message);
            return;
        }
        if (kind == BlockKind.WAITING) {
            Log.infof("DispatchQueueService: %s", message);
        } else {
            Log.warnf("DispatchQueueService: %s", message);
        }
        notificationService.notifyEvent("dispatch_blocked", printerName == null ? "dispatch pool" : printerName, message, frame);
    }

    private void clearBlocked() {
        blockedStatus = null;
        blockedKey = null;
        blockedKind = BlockKind.ATTENTION;
        // Only the farm-wide reasons are forgotten here. The per-printer and per-job ones ("bed-dirty|P1S",
        // "job-parked|<id>") describe something that is still true after another printer takes a job - the part
        // is still on that bed - and forgetting them is what made the same alert repeat after every dispatch.
        // They are dropped when that printer next prints (observeFinishes) or the job leaves (forget).
        blockedNotifiedAt.keySet().removeIf(k -> k.indexOf('|') < 0);
    }
}
