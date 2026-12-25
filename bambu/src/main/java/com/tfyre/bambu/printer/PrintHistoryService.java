package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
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
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Records print jobs (file, start, duration, result) per printer by watching gcode state transitions, persisted to a JSON file.
 */
@ApplicationScoped
public class PrintHistoryService {

    private static final int MAX_JOBS = 1_000;

    /**
     * @param trigger  how the print was started: "auto-start" (AI-gated auto-start), "queue" (manual Start Next
     *                 from the queue), or {@code null} for direct/untracked starts (SD card, Print Again, slicer,
     *                 and history entries recorded before this field existed)
     * @param orderRef the marketplace order this print fulfills, or {@code null}
     */
    public record PrintJob(String printer, String file, OffsetDateTime started, OffsetDateTime ended, long durationSeconds, String result, double grams, String trigger, OrderRef orderRef) {

    }

    public record PrinterStats(String printer, int total, int finished, int failed, long totalSeconds, double totalGrams) {

    }

    /** Prints that ended today, split by outcome, with the filament they consumed. */
    public record TodayStats(int finished, int failed, double grams) {

    }

    /**
     * Today's throughput.
     * <p>
     * Counted by <b>local calendar day</b>, not a rolling 24 hours: the question this answers is "how has today
     * gone", and a rolling window answers a different one - it would still be reporting yesterday evening's
     * prints at breakfast. See the zone logged at startup; a container with no {@code TZ} counts UTC days, which
     * rolls this over mid-evening for most of the world.
     * <p>
     * Grams are counted only for finished prints, matching how the spool decrement works: the figure is the
     * slicer's estimate for a whole plate, so charging it against a print that stopped part-way would overstate
     * it.
     */
    public TodayStats getTodayStats() {
        final java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        final java.time.LocalDate day = java.time.LocalDate.now(zone);
        int finished = 0;
        int failed = 0;
        double grams = 0;
        for (final PrintJob job : shown.jobs()) {
            if (job.ended() == null || !job.ended().atZoneSameInstant(zone).toLocalDate().equals(day)) {
                continue;
            }
            if ("Finished".equals(job.result())) {
                finished++;
                grams += Math.max(0, job.grams());
            } else {
                failed++;
            }
        }
        return new TodayStats(finished, failed, grams);
    }

    /** Result of a print that ended while the app was down, on a printer that no longer says how it went. */
    public static final String UNKNOWN = "Unknown";

    /**
     * What a running print looked like when the app last saw it. If the app is down when the print ends, this is what
     * is left to work out which print it was, when it ended and how much of it nobody counted.
     *
     * @param printing    false while paused
     * @param jobName     the name the printer itself gives the job, empty when it gives none
     * @param expectedEnd when the printer said it would be done, or null
     * @param tray        the tray feeding it, -1 when unknown
     */
    public record LastLook(OffsetDateTime at, boolean printing, String jobName, OffsetDateTime expectedEnd, int tray) {

    }

    /** A print currently under way. Persisted - see {@link #saveInFlight()}. {@code look} is null until first seen running. */
    public record RunningJob(String file, OffsetDateTime started, double grams, String trigger, OrderRef orderRef, LastLook look) {

        public RunningJob(final String file, final OffsetDateTime started, final double grams, final String trigger,
                final OrderRef orderRef) {
            this(file, started, grams, trigger, orderRef, null);
        }

        RunningJob withLook(final LastLook l) {
            return new RunningJob(file, started, grams, trigger, orderRef, l);
        }
    }

    /**
     * A print that has ended but is not in the history yet: its plate is being looked at, which takes up to several
     * minutes. Persisted, so that a restart in between doesn't lose the print and its order's credit.
     */
    public record EndedJob(PrintJob job, int tray) {

    }

    /** A print that has been commanded but hasn't started yet. Persisted - see {@link #saveInFlight()}. */
    public record Pending(String file, double grams, OffsetDateTime expires, String trigger, OrderRef orderRef) {

    }

    /** Persisted shape of the in-flight state. {@code ended} is null in files from before it existed. */
    public record InFlight(Map<String, RunningJob> running, Map<String, Pending> pending, List<EndedJob> ended) {

    }

    @Inject
    BambuConfig config;
    @Inject
    BambuPrinters printers;
    @Inject
    ObjectMapper mapper;
    @Inject
    NotificationService notificationService;
    @Inject
    OrderTrackingService orderTracking;
    @Inject
    PrintAiService aiService;
    @Inject
    SpoolService spoolService;
    /** Lazy to avoid an eager circular reference (PrintQueueService injects this service). */
    @Inject
    jakarta.enterprise.inject.Instance<PrintQueueService> queueServiceInstance;
    /** Lazy to avoid an eager circular reference (OrderCancellationService injects this service). */
    @Inject
    jakarta.enterprise.inject.Instance<OrderCancellationService> cancellationInstance;
    @Inject
    PlateYieldService plateYield;
    @Inject
    OrderEventService events;
    @Inject
    MaintenanceService maintenance;

    private final List<PrintJob> jobs = new ArrayList<>();
    private final Map<String, BambuConst.GCodeState> lastState = new HashMap<>();
    /**
     * How long a printer that was mid-print must stay unreachable before the job is closed as "Offline".
     * A dropped MQTT session, a router reboot or a printer firmware hiccup reads OFFLINE for a minute or two
     * while the print carries on; closing the job on the first such reading threw away its order link and
     * queued a duplicate of a part that was still being made.
     */
    private static final Duration OFFLINE_GRACE = Duration.ofMinutes(5);
    /** {@link System#nanoTime()} when a mid-print printer was first seen OFFLINE; cleared when it is seen again. */
    private final Map<String, Long> offlineSince = new HashMap<>();
    private final Map<String, RunningJob> running = new HashMap<>();
    /** When a print was last seen to begin on each printer - see {@link #startedSince}. */
    private final Map<String, java.time.Instant> lastStartSeen = new HashMap<>();
    private final Map<String, Pending> pending = new HashMap<>();
    /** Ended, not yet in the history - see {@link EndedJob}. */
    private final List<EndedJob> ended = new ArrayList<>();
    /** Those of them that were left by the previous run, to be recorded on the first tick. */
    private final List<EndedJob> leftOver = new ArrayList<>();
    /** The looks as last written to disk, so that an unchanged print isn't saved every tick. */
    private final Map<String, LastLook> savedLooks = new HashMap<>();
    /** {@link System#nanoTime()} when a printer with a restored job was first seen without one. */
    private final Map<String, Long> endedSeen = new HashMap<>();
    private boolean dirty;

    /**
     * What the pages read: a finished copy, so that showing a page never waits for this service. The lock is held
     * while the history (a third of a megabyte) is written and read back, and while an ended print is recorded with
     * its camera picture; a page that needed the lock froze for that long.
     */
    private record Shown(List<PrintJob> jobs, Map<String, RunningJob> running, Map<String, Pending> pending) {
    }

    private volatile Shown shown = new Shown(List.of(), Map.of(), Map.of());

    /** After every change, once it is complete: a half-made one (off the pending list, not yet running) must not show. */
    private void publish() {
        shown = new Shown(shown.jobs().equals(jobs) ? shown.jobs() : List.copyOf(jobs), Map.copyOf(running), Map.copyOf(pending));
    }

    /** The print under way on this printer, as tracked here (with its start time). */
    public java.util.Optional<RunningJob> running(final String printer) {
        return java.util.Optional.ofNullable(shown.running().get(printer));
    }

    /** The order the print under way on this printer is for, if it is for one. */
    public java.util.Optional<OrderRef> runningOrder(final String printer) {
        final RunningJob job = shown.running().get(printer);
        return job == null ? java.util.Optional.empty() : java.util.Optional.ofNullable(job.orderRef());
    }

    /**
     * True when a print began on {@code printer} at or after {@code since}: one under way (paused included), or one
     * that has since ended. Read from the running and finished jobs, so it holds across a restart.
     * Waits for a change being made right now: whether a job is sent again depends on the answer.
     */
    public synchronized boolean startedSince(final String printer, final java.time.Instant since) {
        final RunningJob now = running.get(printer);
        if (now != null && !now.started().toInstant().isBefore(since)) {
            return true;
        }
        final java.time.Instant seen = lastStartSeen.get(printer);
        if (seen != null && !seen.isBefore(since)) {
            return true; // ended, possibly still waiting on its plate check before it is recorded
        }
        for (int i = jobs.size() - 1; i >= 0 && i >= jobs.size() - 50; i--) {
            final PrintJob j = jobs.get(i);
            if (printer.equals(j.printer()) && j.started() != null && !j.started().toInstant().isBefore(since)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Files of the prints under way, or commanded and about to start, for one order. Waits for a change being made
     * right now, for the callers that act on it; a page uses {@link #inFlightShown}.
     */
    public synchronized List<String> inFlightFiles(final String market, final String orderId) {
        return inFlight(running, pending, market, orderId);
    }

    private static boolean isFor(final OrderRef ref, final String market, final String orderId) {
        return ref != null && market.equals(ref.market()) && orderId.equals(ref.orderId());
    }

    /** Printer and file of each print for an order that isn't in the history yet, one waiting on its plate check included. */
    public synchronized Map<String, String> printingFor(final String market, final String orderId) {
        final Map<String, String> out = new java.util.TreeMap<>();
        ended.stream().filter(e -> isFor(e.job().orderRef(), market, orderId)).forEach(e -> out.put(e.job().printer(), e.job().file()));
        final OffsetDateTime now = OffsetDateTime.now();
        pending.forEach((p, j) -> {
            if (isFor(j.orderRef(), market, orderId) && j.expires().isAfter(now)) {
                out.put(p, j.file());
            }
        });
        running.forEach((p, j) -> {
            if (isFor(j.orderRef(), market, orderId)) {
                out.put(p, j.file());
            }
        });
        return out;
    }

    /** The label of an order something is being printed for. */
    public synchronized java.util.Optional<String> labelOf(final String market, final String orderId) {
        return java.util.stream.Stream.of(running.values().stream().map(RunningJob::orderRef),
                pending.values().stream().map(Pending::orderRef), ended.stream().map(e -> e.job().orderRef()))
                .flatMap(s -> s).filter(r -> isFor(r, market, orderId)).map(OrderRef::label).findFirst();
    }

    /** The same for showing: never waits, and can be a few seconds behind. */
    public List<String> inFlightShown(final String market, final String orderId) {
        final Shown s = shown;
        return inFlight(s.running(), s.pending(), market, orderId);
    }

    private static List<String> inFlight(final Map<String, RunningJob> running, final Map<String, Pending> pending,
            final String market, final String orderId) {
        final List<String> out = new ArrayList<>();
        running.values().stream()
                .filter(j -> j.orderRef() != null && market.equals(j.orderRef().market()) && orderId.equals(j.orderRef().orderId()))
                .forEach(j -> out.add(j.file()));
        pending.values().stream()
                .filter(j -> j.orderRef() != null && market.equals(j.orderRef().market()) && orderId.equals(j.orderRef().orderId()))
                .forEach(j -> out.add(j.file()));
        return out;
    }

    /**
     * Registers the expected filament weight for the next print started on a printer (e.g. from batch print / queue, where the plate weight is known).
     */
    public synchronized void registerExpectedWeight(final String printer, final String file, final double grams) {
        registerExpectedWeight(printer, file, grams, null, null);
    }

    /**
     * Variant that also records HOW the upcoming print was started ("auto-start" / "queue") and which
     * marketplace order it fulfills, for history filtering and ready-to-ship tracking.
     */
    public synchronized void registerExpectedWeight(final String printer, final String file, final double grams,
            final String trigger, final OrderRef orderRef) {
        pending.put(printer, new Pending(file, grams, OffsetDateTime.now().plusMinutes(15), trigger, orderRef));
        publish();
        saveInFlight();
    }

    private Pending consumePending(final String printer) {
        final Pending p = pending.remove(printer);
        if (p != null) {
            saveInFlight();
        }
        if (p == null || p.expires().isBefore(OffsetDateTime.now())) {
            return null;
        }
        return p;
    }

    private Path getPath() {
        return Path.of(config.historyFile());
    }

    /**
     * Sidecar holding the jobs that are mid-flight. Kept next to the history file rather than inside it so the
     * history format is untouched.
     * <p>
     * <b>Why this has to be persisted:</b> {@code running} and {@code pending} carry the trigger and the
     * {@link OrderRef}. Held only in memory, a restart during a print severed that link - the tick then saw a
     * printer already printing with no pending entry and rebuilt the job with a null order ref, so when it
     * finished the order was never credited and sat at 0/N forever.
     */
    private Path getInFlightPath() {
        final Path history = getPath();
        final String name = history.getFileName().toString().replaceFirst("\\.json$", "") + "-inflight.json";
        final Path parent = history.getParent();
        return parent != null ? parent.resolve(name) : Path.of(name);
    }

    private synchronized void saveInFlight() {
        try {
            JsonStore.write(mapper, getInFlightPath(),
                    new InFlight(new HashMap<>(running), new HashMap<>(pending), List.copyOf(ended)));
            savedLooks.clear();
            running.forEach((p, j) -> savedLooks.put(p, j.look()));
        } catch (IOException ex) {
            Log.errorf(ex, "PrintHistoryService: cannot save %s: %s", getInFlightPath(), ex.getMessage());
        }
    }

    private synchronized void loadInFlight() {
        final Path path = getInFlightPath();
        if (!JsonStore.exists(path)) {
            return;
        }
        try {
            final InFlight state = JsonStore.read(mapper, path, InFlight.class).value();
            if (state.running() != null) {
                state.running().forEach((p, j) -> running.put(p,
                        new RunningJob(j.file(), local(j.started()), j.grams(), j.trigger(), j.orderRef(), j.look())));
            }
            if (state.ended() != null) {
                // One already in the history was recorded just before the stop, and only its entry here was left.
                state.ended().stream()
                        .map(e -> new EndedJob(local(e.job()), e.tray()))
                        .filter(e -> jobs.stream().noneMatch(j -> isSamePrint(j, e.job())))
                        .forEach(leftOver::add);
                ended.addAll(leftOver);
            }
            if (state.pending() != null) {
                pending.putAll(state.pending());
            }
            Log.infof("PrintHistoryService: restored %d running, %d pending and %d just-ended job(s) from %s",
                    running.size(), pending.size(), leftOver.size(), path);
        } catch (IOException ex) {
            Log.errorf(ex, "PrintHistoryService: cannot load %s: %s", path, ex.getMessage());
        }
    }

    private static boolean isSamePrint(final PrintJob a, final PrintJob b) {
        return a.printer().equals(b.printer()) && a.started() != null && b.started() != null
                && a.started().toInstant().equals(b.started().toInstant());
    }

    /**
     * The mapper hands times back in UTC, whatever offset the file has. Shown and grouped as they are, prints from
     * before the last restart read 5 hours late and an evening's prints counted on the next day.
     */
    static OffsetDateTime local(final OffsetDateTime t) {
        return t == null ? null : t.atZoneSameInstant(java.time.ZoneId.systemDefault()).toOffsetDateTime();
    }

    private static PrintJob local(final PrintJob j) {
        return new PrintJob(j.printer(), j.file(), local(j.started()), local(j.ended()), j.durationSeconds(), j.result(),
                j.grams(), j.trigger(), j.orderRef());
    }

    @PostConstruct
    synchronized void load() {
        final Path path = getPath();
        if (JsonStore.exists(path)) {
            try {
                final List<PrintJob> loaded = JsonStore.read(mapper, path, new TypeReference<List<PrintJob>>() {
                }).value();
                loaded.forEach(j -> jobs.add(local(j)));
                Log.infof("PrintHistoryService: loaded %d job(s) from %s", loaded.size(), path);
            } catch (IOException ex) {
                Log.errorf(ex, "PrintHistoryService: cannot load %s: %s", path, ex.getMessage());
            }
        }
        // Always - a farm with no history yet can still have been restarted mid-print
        loadInFlight();
        publish();

        // The zone every calendar-day decision in the app is made in - "prints today", History's day grouping,
        // the daily-summary cron. A container with no TZ set runs in UTC, which silently rolls "today" over in
        // the evening for anyone west of Greenwich: the counter reads 0 while the printers are still warm, and
        // nothing anywhere says why. One line at startup turns that into a ten-second diagnosis.
        final java.time.ZoneId zone = java.time.ZoneId.systemDefault();
        Log.infof("PrintHistoryService: calendar days are counted in %s (local time now %s)%s", zone,
                java.time.LocalDateTime.now(zone).withNano(0),
                "UTC".equals(zone.getId()) || "Z".equals(zone.getId())
                        ? " - if that isn't your zone, set TZ on the container; 'today' will be wrong otherwise" : "");
    }

    private synchronized void save(final boolean force) {
        if (!dirty && !force) {
            return;
        }
        try {
            JsonStore.write(mapper, getPath(), jobs);
            dirty = false;
        } catch (IOException ex) {
            Log.errorf(ex, "PrintHistoryService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    /** Starts tracking a print, taking the trigger and order ref from the pending entry when there is one. */
    private void startRunning(final String name, final BambuPrinter printer) {
        final Pending p = consumePending(name);
        lastStartSeen.put(name, java.time.Instant.now());
        running.put(name, new RunningJob(printer.getLastPrintFile().orElse(""), OffsetDateTime.now(),
                p == null ? 0 : p.grams(), p == null ? null : p.trigger(), p == null ? null : p.orderRef()));
        saveInFlight();
        if (p == null) {
            Log.infof("PrintHistoryService: %s: print started with no pending entry - no trigger or order link", name);
        } else {
            events.record(p.orderRef(), OrderEventService.STARTED, name, "Printing " + OrderEventService.baseName(p.file()));
        }
    }

    private boolean isInJob(final BambuConst.GCodeState state) {
        return state.isPrinting() || state == BambuConst.GCodeState.PAUSE;
    }

    @Scheduled(every = "10s")
    synchronized void tick() {
        try {
            recordLeftOver();
            track();
        } finally {
            publish();
        }
        save(false);
    }

    /** Prints that had ended when the app stopped, but whose plate check never got to record them. */
    private void recordLeftOver() {
        if (leftOver.isEmpty()) {
            return;
        }
        final List<EndedJob> todo = List.copyOf(leftOver);
        leftOver.clear();
        todo.forEach(e -> {
            Log.infof("PrintHistoryService: %s: %s ended just before the restart and was not recorded yet - recording it now",
                    e.job().printer(), e.job().file());
            record(e, e.job(), "the app restarted before it could check the plate");
        });
    }

    /** How often a print that is simply carrying on is written to disk. Bounds what a crash makes the app forget. */
    private static final Duration LOOK_SAVE = Duration.ofMinutes(5);
    /** A finish time that moved by more than this is saved at once. */
    private static final Duration LOOK_DRIFT = Duration.ofMinutes(10);
    /** How long to wait for a printer's full status before deciding how a print ended without it. */
    private static final Duration FULL_STATUS_WAIT = Duration.ofMinutes(2);

    private static LastLook look(final BambuPrinter printer, final BambuConst.GCodeState state, final LastLook before,
            final OffsetDateTime now) {
        final int minutes = printer.getRemainingMinutes();
        final int tray = printer.getActiveTrayId();
        return new LastLook(now, state.isPrinting(),
                printer.getSubtaskName().orElse(before == null || before.jobName() == null ? "" : before.jobName()),
                minutes > 0 ? now.plusMinutes(minutes) : before == null ? null : before.expectedEnd(),
                tray >= 0 || before == null ? tray : before.tray());
    }

    static boolean worthSaving(final LastLook saved, final LastLook now) {
        if (saved == null || saved.printing() != now.printing() || !java.util.Objects.equals(saved.jobName(), now.jobName())
                || (saved.expectedEnd() == null) != (now.expectedEnd() == null)) {
            return true;
        }
        return Duration.between(saved.at(), now.at()).compareTo(LOOK_SAVE) >= 0
                || now.expectedEnd() != null
                && Duration.between(saved.expectedEnd(), now.expectedEnd()).abs().compareTo(LOOK_DRIFT) > 0;
    }

    private void takeLook(final String name, final BambuPrinter printer, final BambuConst.GCodeState state) {
        final RunningJob job = running.get(name);
        if (job == null) {
            return;
        }
        final LastLook now = look(printer, state, job.look(), OffsetDateTime.now());
        running.put(name, job.withLook(now));
        if (worthSaving(savedLooks.get(name), now)) {
            saveInFlight();
        }
    }

    /** True only when both names are known: a printer that doesn't say is no evidence of another print. */
    private static boolean isOtherJob(final LastLook look, final java.util.Optional<String> reported) {
        return look != null && look.jobName() != null && !look.jobName().isBlank()
                && reported.filter(r -> !r.isBlank() && !r.equals(look.jobName())).isPresent();
    }

    /**
     * How a print that ended while the app was down ended, as far as the printer still tells. It keeps showing the
     * last job as finished or failed until the next one starts or it is switched off.
     */
    static String resultAfterOutage(final BambuConst.GCodeState state, final boolean otherJob) {
        if (otherJob) {
            return UNKNOWN;
        }
        return switch (state) {
            case FINISH ->
                "Finished";
            case FAILED ->
                "Failed";
            default ->
                UNKNOWN;
        };
    }

    /** When it ended: what the printer last expected, but not before it was last seen running nor in the future. */
    static OffsetDateTime endAfterOutage(final LastLook look, final OffsetDateTime now) {
        if (look == null || look.expectedEnd() == null || look.expectedEnd().isAfter(now)) {
            return now;
        }
        return look.expectedEnd().isBefore(look.at()) ? look.at() : look.expectedEnd();
    }

    /**
     * Hours printed between the last look and {@code until} that nobody counted. A finish time that moved later in the
     * meantime is time the print stood still.
     */
    static double uncountedHours(final LastLook look, final OffsetDateTime until, final OffsetDateTime expectedEndNow) {
        if (look == null || !look.printing()) {
            return 0;
        }
        Duration d = Duration.between(look.at(), until);
        if (look.expectedEnd() != null && expectedEndNow != null && expectedEndNow.isAfter(look.expectedEnd())) {
            d = d.minus(Duration.between(look.expectedEnd(), expectedEndNow));
        }
        return Math.max(0, d.toSeconds() / 3600d);
    }

    /** A restored job whose print ended while the app was down: record it as well as it can still be known. */
    private void recordAfterOutage(final String name, final RunningJob job, final BambuConst.GCodeState state,
            final boolean otherJob) {
        final String result = resultAfterOutage(state, otherJob);
        final OffsetDateTime end = local(endAfterOutage(job.look(), OffsetDateTime.now()));
        final PrintJob done = new PrintJob(name, job.file(), job.started(), end,
                Math.max(0, Duration.between(job.started(), end).toSeconds()), result, job.grams(), job.trigger(), job.orderRef());
        Log.infof("PrintHistoryService: %s: %s ended while the app was down - recording it as %s, ended about %s", name,
                job.file(), result, end);
        if ("Finished".equals(result)) {
            maintenance.addPrintHours(name, uncountedHours(job.look(), end, null));
        }
        // Not checked for an empty plate: by now somebody may well have taken the part off, and a bare plate would
        // hold the printer and print the part again.
        final EndedJob e = markEnded(name, done, job.look() == null ? -1 : job.look().tray());
        record(e, done, "it ended while the app was down");
    }

    /**
     * First sight of this printer since the app started.
     *
     * @return false when it is too early to tell anything, so the next tick is still the first sight
     */
    private boolean firstSight(final String name, final BambuPrinter printer, final BambuConst.GCodeState current) {
        if (current == BambuConst.GCodeState.OFFLINE || !printer.hasReportedState()) {
            // Not heard from yet. This used to count as "the printer is idle", which dropped the restored job - and
            // with it the order link - of a print still running on a printer that was slow to connect.
            return false;
        }
        final RunningJob job = running.get(name);
        if (job == null) {
            if (isInJob(current)) {
                startRunning(name, printer);
            }
            return true;
        }
        if (isInJob(current)) {
            if (isOtherJob(job.look(), printer.getSubtaskName())) {
                recordAfterOutage(name, job, current, true);
                startRunning(name, printer);
                return true;
            }
            // Still the same print: kept as it is, since it carries the trigger and the order.
            if (current.isPrinting()) {
                final OffsetDateTime now = OffsetDateTime.now();
                final int minutes = printer.getRemainingMinutes();
                maintenance.addPrintHours(name, uncountedHours(job.look(), now, minutes > 0 ? now.plusMinutes(minutes) : null));
            }
            return true;
        }
        // It ended while the app was down. The printer's name for its last job may only come with the full status.
        final long since = endedSeen.computeIfAbsent(name, k -> System.nanoTime());
        if (printer.getFullStatus().isEmpty() && System.nanoTime() - since < FULL_STATUS_WAIT.toNanos()) {
            return false;
        }
        recordAfterOutage(name, job, current, isOtherJob(job.look(), printer.getReportedJob()));
        return true;
    }

    private void track() {
        printers.getPrinters().forEach(printer -> {
            final String name = printer.getName();
            final BambuConst.GCodeState current = printer.getGCodeState();
            if (current == BambuConst.GCodeState.OFFLINE) {
                final BambuConst.GCodeState before = lastState.get(name);
                if (before != null && isInJob(before)) {
                    final long since = offlineSince.computeIfAbsent(name, k -> System.nanoTime());
                    if (System.nanoTime() - since < OFFLINE_GRACE.toNanos()) {
                        // Not recorded as a state at all: if the printer comes back still printing nothing
                        // happened, and if it comes back finished or failed that is what gets recorded.
                        return;
                    }
                }
            } else if (offlineSince.remove(name) != null) {
                Log.infof("PrintHistoryService: %s: reachable again (%s) - the job in progress was kept", name,
                        current.getDescription());
            }
            if (!lastState.containsKey(name)) {
                if (firstSight(name, printer, current)) {
                    lastState.put(name, current);
                    if (isInJob(current)) {
                        takeLook(name, printer, current);
                    }
                }
                return;
            }
            final BambuConst.GCodeState previous = lastState.put(name, current);
            if (!isInJob(previous) && isInJob(current)) {
                startRunning(name, printer);
            }
            if (isInJob(current)) {
                takeLook(name, printer, current);
                return;
            }
            if (isInJob(previous)) {
                final RunningJob job = running.get(name);
                if (job == null) {
                    return;
                }
                final String result = switch (current) {
                    case FINISH ->
                        "Finished";
                    case FAILED ->
                        "Failed";
                    case IDLE ->
                        "Stopped";
                    case OFFLINE ->
                        "Offline";
                    default ->
                        current.getDescription();
                };
                final String file = job.file().isEmpty() ? printer.getLastPrintFile().orElse("") : job.file();
                final OffsetDateTime now = OffsetDateTime.now();
                final PrintJob done = new PrintJob(name, file, job.started(), now,
                        Duration.between(job.started(), now).toSeconds(), result, job.grams(), job.trigger(), job.orderRef());
                final EndedJob e = markEnded(name, done, printer.getActiveTrayId());
                if ("Finished".equals(result) && shouldVerifyPlate(done)) {
                    verifyPlateThenRecord(e);
                } else {
                    record(e, done, null);
                }
            }
        });
    }

    /** From running to ended in one save, so that there is no moment in which a restart would find neither. */
    private EndedJob markEnded(final String name, final PrintJob job, final int tray) {
        final EndedJob e = new EndedJob(job, tray);
        ended.add(e);
        running.remove(name);
        saveInFlight();
        return e;
    }

    /**
     * Puts an ended print in the history and does everything that follows from it.
     *
     * @param result the job as it is to be recorded - the plate check may have changed its result
     * @param late   null for a print recorded as it ended, otherwise why it is only recorded now
     */
    private void record(final EndedJob e, final PrintJob result, final String late) {
        addJob(result, e.tray(), late);
        save(false);
        if (!dirty) { // else it is still wanted: the history could not be written
            ended.remove(e);
            saveInFlight();
        }
    }

    /** Jobs shorter than this are not checked for an empty plate - too little plastic to be sure of. */
    private static final Duration MIN_VERIFIED_JOB = Duration.ofMinutes(15);
    /**
     * First look: soon enough that nobody has reached in for the part yet. On 2026-12-10 the only look was a
     * minute after FINISH; the owner had already taken a finished organizer off P1S-3, the bare plate read as "printed
     * nothing", the printer was held and the part was printed again.
     */
    private static final long FINISH_LOOK_MS = 15_000;
    /** Second look, only when the first saw a bare plate: by now the end gcode has surely parked everything. */
    private static final long PLATE_SETTLE_MS = 60_000;

    @Inject
    org.eclipse.microprofile.context.ManagedExecutor executor;
    @Inject
    FaultHoldService faultHold;
    @Inject
    jakarta.enterprise.inject.Instance<ShelfPlanService> shelfInstance;

    private boolean shouldVerifyPlate(final PrintJob job) {
        return config.ollama().emptyPlateCheck() && aiService.isEnabled()
                && job.durationSeconds() >= MIN_VERIFIED_JOB.toSeconds();
    }

    /**
     * Records a finished job only after looking at the plate. A printer reports FINISH whether or not plastic came
     * out: on 2026-12-02 P1S-3 "finished" a 3-hour organizer with a clogged nozzle, the order counted it as
     * printed, and the bare plate passed the next job's bed check - nothing anywhere said a part was missing.
     * <p>
     * The bed-clear check is the one judgement this app makes reliably (the model plus the pixel comparison
     * against the printer's empty-bed reference, with its second opinion), and right after a finish it answers
     * the question directly: "clear" means the job left nothing behind. Anything else - a part, no answer, a
     * check that could not run - records the finish as it always did.
     */
    private void verifyPlateThenRecord(final EndedJob ending) {
        final PrintJob job = ending.job();
        executor.submit(() -> {
            String result = job.result();
            String why = null;
            try {
                // positive = the bed is clear. A part seen right after the finish settles it: the job printed,
                // whatever the plate looks like once a person has been at it.
                Thread.sleep(FINISH_LOOK_MS);
                final long first = System.currentTimeMillis();
                final java.util.Optional<OllamaService.AiResult> atFinish = aiService.checkBedClear(job.printer(), "finish")
                        .get(5, java.util.concurrent.TimeUnit.MINUTES);
                if (atFinish.isEmpty() || atFinish.get().positive()) {
                    // A bare plate (or no answer): confirm on a second look once everything has settled. Both
                    // must say clear before a job is called empty and the printer held.
                    Thread.sleep(Math.max(0, PLATE_SETTLE_MS - FINISH_LOOK_MS - (System.currentTimeMillis() - first)));
                    final java.util.Optional<OllamaService.AiResult> check = aiService.checkBedClear(job.printer(), "post-print")
                            .get(5, java.util.concurrent.TimeUnit.MINUTES);
                    if (check.isPresent() && check.get().positive()) {
                        // The presence check watched this print. If its last look saw the part, a bare-looking
                        // plate now is the camera's mistake, not a clog: on 2026-12-15 and -16 the H2D's bed check
                        // missed two parts (the crop cut off the back of its plate, and
                        // the model missed a grey part even in full view), recorded both Empty, held the printer
                        // and queued a reprint - while the presence check had seen each part 13-17 minutes earlier.
                        // A clog is still caught: the presence check alerts mid-print when the part goes missing.
                        final java.util.Optional<String> seen = partSeen(aiService.getHistory(), job.printer(),
                                job.started() == null ? null : job.started().toInstant());
                        if (seen.isPresent()) {
                            Log.warnf("PrintHistoryService: %s: %s - the bed check saw an empty plate after the finish, "
                                    + "but the presence check saw the part %s; counted as printed", job.printer(), job.file(),
                                    seen.get());
                        } else {
                            result = "Empty";
                            why = check.get().description();
                        }
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                Log.warnf("PrintHistoryService: %s: could not check the plate after %s - recorded as finished: %s",
                        job.printer(), job.file(), ex.getMessage());
            }
            final PrintJob checked = new PrintJob(job.printer(), job.file(), job.started(), job.ended(),
                    job.durationSeconds(), result, job.grams(), job.trigger(), job.orderRef());
            synchronized (this) {
                try {
                    record(ending, checked, null);
                } finally {
                    publish();
                }
            }
            if (why != null) {
                Log.warnf("PrintHistoryService: %s: %s finished with an EMPTY plate - %s", job.printer(), job.file(), why);
                if (!faultHold.isHeld(job.printer())) {
                    faultHold.hold(job.printer(), "printed nothing - plate empty after %s (clogged nozzle?)"
                            .formatted(jobLabel(job)));
                }
            }
            save(false);
        });
    }

    /**
     * A human-readable name for a job, for alerts only.
     * <p>
     * {@link PrintJob#file()} is the SD filename, and it is empty for a print started outside this app on a
     * printer that doesn't report {@code gcode_file} - every H2D job here has a blank one. That produced the
     * alert "H2D Print failed: (1h 56m)", which names neither the part nor the plate at the moment you most
     * need both.
     * <p>
     * Falls back to the job name the printer last reported, which the H2D does send. Deliberately NOT folded into
     * {@code getLastPrintFile()} or into the stored {@code file}: that value is an SD path used by
     * {@code commandPrintAgain} to re-print, and matched exactly by the auto-requeue logic. A friendly label in
     * either place would break both.
     */
    private String jobLabel(final PrintJob job) {
        if (job.file() != null && !job.file().isBlank()) {
            return job.file();
        }
        return printers.getPrinterDetail(job.printer())
                .flatMap(d -> d.printer().getReportedJob())
                .orElse("(unnamed job)");
    }

    /** The alert for a print recorded after the fact. */
    static String lateMessage(final PrintJob job, final String label, final String late) {
        final String when = java.time.format.DateTimeFormatter.ofPattern("EEE h:mm a").format(job.ended());
        return switch (job.result()) {
            case "Finished" ->
                "Print finished: %s (%s, about %s) - %s. Check the part before you ship it."
                        .formatted(label, OrderEventService.duration(job.durationSeconds()), when, late);
            case UNKNOWN ->
                "%s was printing on %s when the app stopped and has ended since. The printer no longer says how it went - check the part."
                        .formatted(label, job.printer());
            default ->
                "Print %s: %s - %s.".formatted(job.result().toLowerCase(), label, late);
        };
    }

    private void addJob(final PrintJob job, final int tray, final String late) {
        jobs.add(job);
        while (jobs.size() > MAX_JOBS) {
            jobs.remove(0);
        }
        dirty = true;
        Log.infof("PrintHistoryService: %s: %s [%s] %ds", job.printer(), job.file(), job.result(), job.durationSeconds());
        final String event = switch (job.result()) {
            case "Finished" ->
                "finish";
            case "Failed" ->
                "fail";
            case "Empty" ->
                "print_empty";
            default ->
                "stopped";
        };
        final long h = job.durationSeconds() / 3600;
        final long m = job.durationSeconds() % 3600 / 60;
        // Attach the current camera frame so Discord/ntfy alerts show the finished (or failed) bed
        notificationService.notifyEvent(event, job.printer(), late != null ? lateMessage(job, jobLabel(job), late)
                : "Empty".equals(job.result())
                ? ("%s finished %s (%dh %dm) but the plate is EMPTY - nothing was printed. Likely a clogged nozzle or "
                        + "filament not feeding. %s is held until you check it; the part was not counted as printed.")
                        .formatted(job.printer(), jobLabel(job), h, m, job.printer())
                : "Print %s: %s (%dh %dm)".formatted(job.result().toLowerCase(), jobLabel(job), h, m),
                aiService.getSnapshot(job.printer()).orElse(null));

        if (job.orderRef() != null) {
            events.record(job.orderRef(), "Finished".equals(job.result()) ? OrderEventService.PRINTED : OrderEventService.FAILED,
                    job.printer(), "%s: %s (%s)%s".formatted(OrderEventService.resultWord(job.result()),
                            OrderEventService.baseName(job.file()), OrderEventService.duration(job.durationSeconds()),
                            late == null || UNKNOWN.equals(job.result()) ? "" : " - " + late));
        }
        // A print for an order that was cancelled while it ran: it is not progress towards anything, a failure
        // must not be retried, and a finished piece goes on the shelf instead (OrderCancellationService).
        final boolean cancelledOrder = job.orderRef() != null
                && cancellationInstance.get().isCancelled(job.orderRef().market(), job.orderRef().orderId());
        // A shelf stock print (ShelfPlanService) is not an order: no progress, no expected jobs, no retry.
        final boolean shelfJob = ShelfPlanService.isShelf(job.orderRef());

        // Ready-to-ship: count this finish towards its order; fires exactly once per completed order
        // One print is one piece, except an H2D plate sliced to hold several of the part (PlateYieldService).
        final int pieces = job.orderRef() == null ? 1 : plateYield.pieces(job.printer(), job.orderRef());
        boolean orderComplete = false;
        if (shelfJob) {
            shelfInstance.get().onShelfJobEnded(job, pieces);
        }
        if (!cancelledOrder && !shelfJob && job.orderRef() != null && "Finished".equals(job.result())) {
            for (int i = 0; i < pieces; i++) {
                orderComplete |= orderTracking.recordJobPrinted(job.orderRef().market(), job.orderRef().orderId());
            }
        }
        if (orderComplete) {
            Log.infof("PrintHistoryService: %s fully printed", job.orderRef().label());
            final boolean early = orderTracking.isShippedEarly(job.orderRef().market(), job.orderRef().orderId());
            events.record(job.orderRef(), OrderEventService.READY, null, "Every part printed - ready to ship");
            notificationService.notifyEvent("order_printed", job.orderRef().market(), (early
                    ? "%s is now fully printed. It was marked shipped before that, so check that it really goes out."
                    : "%s is fully printed - ready to ship").formatted(job.orderRef().label()));
        }

        // Decrement the (non-Bambu) spool assigned to the tray this print used, if any.
        // Only on a completed print: job.grams() is the weight the SLICER estimated for the whole plate, so
        // charging it against a print that failed or was cancelled part-way would badly over-count the spool.
        if (job.grams() > 0 && "Finished".equals(job.result())) {
            spoolService.recordUsage(job.printer(), tray, job.grams());
        }

        // Give the queue a chance to auto-requeue a failed queue-started job (opt-in, single retry)
        // - but not one recorded late: whoever was there meanwhile may already have dealt with it
        final boolean requeued = queueServiceInstance.get().onJobEnded(job, !cancelledOrder && !shelfJob && late == null);
        if (cancelledOrder) {
            cancellationInstance.get().onJobEnded(job, pieces);
        }
        if (!requeued) {
            // A retry is the same plate again and still makes the same pieces; anything else is the end of it.
            plateYield.clear(job.printer());
        }

        // A print that ended without producing a part must release the expectation it was covering, unless it was
        // auto-requeued (the retry still owes that part). Otherwise the expectation stays outstanding AND any
        // re-queue registers a second one for the same part, so the order over-counts and can never reach
        // "ready to ship": a stopped print left an order reading 0/2 for a single-item order.
        if (!cancelledOrder && !shelfJob && job.orderRef() != null && !"Finished".equals(job.result()) && !requeued) {
            orderTracking.removeExpectedJobs(job.orderRef().market(), job.orderRef().orderId(), pieces, true);
            Log.infof("PrintHistoryService: %s ended %s and was not requeued - released one expected job from %s,"
                    + " which now needs a re-queue before it can be ready to ship",
                    job.file(), job.result(), job.orderRef().label());
            // Its own event, separate from the generic "print stopped" one. A stop that costs you an ORDER is a
            // different thing from a stop you performed deliberately, and it needs an action: nothing will
            // reprint that part on its own. Found the hard way - an eBay order sat abandoned for five hours
            // because the only alert said "print stopped", which is not obviously something to act on.
            final String gone = orderTracking.isShippedEarly(job.orderRef().market(), job.orderRef().orderId())
                    ? " It is already marked shipped, so it isn't on the Orders page: if the part is still needed, print it from Files." : "";
            if (UNKNOWN.equals(job.result())) {
                events.record(job.orderRef(), OrderEventService.PROBLEM, job.printer(),
                        "%s: check the part - re-queue the order if it is no good".formatted(OrderEventService.baseName(job.file())));
                notificationService.notifyEvent("order_needs_requeue", job.orderRef().market(),
                        "%s: %s ended on %s while the app was down, so it is not counted as printed. If the part is good, ship it. If not, re-queue the order from the Orders page."
                                .formatted(job.orderRef().label(), OrderEventService.baseName(job.file()), job.printer()) + gone,
                        aiService.getSnapshot(job.printer()).orElse(null));
                return;
            }
            events.record(job.orderRef(), OrderEventService.PROBLEM, job.printer(),
                    "%s ended %s and nothing will reprint it - re-queue the order".formatted(
                            OrderEventService.baseName(job.file()), job.result().toLowerCase()));
            notificationService.notifyEvent("order_needs_requeue", job.orderRef().market(),
                    "%s: %s ended %s and nothing will reprint it. Re-queue the order from the Orders page."
                            .formatted(job.orderRef().label(), job.file(), job.result().toLowerCase()) + gone,
                    aiService.getSnapshot(job.printer()).orElse(null));
        }
    }

    /**
     * The last presence check of this job, when it saw the part: "at layer 264 of 284 (03:26)". Empty when the
     * job had no presence check (too short, or the check is off) or its last one didn't see a part.
     *
     * @param history newest first, as {@link PrintAiService#getHistory()} returns it
     */
    static java.util.Optional<String> partSeen(final List<PrintAiService.CheckRecord> history, final String printer,
            final java.time.Instant jobStart) {
        if (jobStart == null) {
            return java.util.Optional.empty();
        }
        return history.stream()
                .filter(r -> printer.equals(r.printer()) && "presence".equals(r.checkType()) && !r.at().isBefore(jobStart))
                .findFirst()
                .filter(r -> Boolean.TRUE.equals(r.good()))
                .map(r -> {
                    final java.util.regex.Matcher m = java.util.regex.Pattern.compile("Layer (\\d+) of (\\d+)")
                            .matcher(r.description() == null ? "" : r.description());
                    final String clock = java.time.format.DateTimeFormatter.ofPattern("h:mm a")
                            .format(r.at().atZone(java.time.ZoneId.systemDefault()));
                    return m.find() ? "at layer %s of %s (%s)".formatted(m.group(1), m.group(2), clock) : "at " + clock;
                });
    }

    /** "Failed", or "Empty" - a job that ran to the end and produced nothing. */
    public static boolean isFailed(final String result) {
        return "Failed".equals(result) || "Empty".equals(result);
    }

    @Shutdown
    synchronized void onShutdown() {
        save(false);
        saveInFlight(); // with the last look at each running print
    }

    public List<PrintJob> getJobs() {
        return shown.jobs();
    }

    public List<PrinterStats> getStats() {
        final Map<String, List<PrintJob>> byPrinter = new HashMap<>();
        shown.jobs().forEach(j -> byPrinter.computeIfAbsent(j.printer(), k -> new ArrayList<>()).add(j));
        return byPrinter.entrySet().stream()
                .map(e -> new PrinterStats(
                e.getKey(),
                e.getValue().size(),
                (int) e.getValue().stream().filter(j -> "Finished".equals(j.result())).count(),
                (int) e.getValue().stream().filter(j -> isFailed(j.result())).count(),
                e.getValue().stream().mapToLong(PrintJob::durationSeconds).sum(),
                e.getValue().stream().mapToDouble(PrintJob::grams).sum()))
                .sorted(java.util.Comparator.comparing(PrinterStats::printer))
                .toList();
    }

}
