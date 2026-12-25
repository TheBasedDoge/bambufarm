package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.ftp.BambuFtp;
import io.quarkus.logging.Log;
import io.quarkus.runtime.Shutdown;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.apache.commons.net.ftp.FTPFile;
import org.eclipse.microprofile.context.ManagedExecutor;

/**
 * Per printer print queue. Entries reference files in the batch print library; starting the next job uploads the file to the printer SD card (skipped when
 * already present with the same size) and sends the print command. Jobs are only ever started by an explicit user action so a finished print is never printed
 * over.
 */
@ApplicationScoped
public class PrintQueueService {

    /**
     * @param orderRef the marketplace order this job fulfills, or {@code null} for jobs queued outside the
     *                 order flow (Batch Print page) and entries persisted before this field existed
     * @param part the mapping part this entry came from, when it originated from an order. Kept so the job can be
     *             put BACK in the dispatch pool intact if it's removed from this printer's queue - the command
     *             alone can't reproduce the filament requirement, and losing that would let the job re-dispatch
     *             onto a printer loaded with the wrong material. Null for manual/batch entries and for entries
     *             queued before this field existed.
     * @param retry set when this is the one automatic retry of a print that failed; null otherwise
     */
    public record QueueEntry(BambuPrinter.CommandPPF command, double grams, GcodeSource source, OrderRef orderRef,
            MappingPart part, String jobId, DispatchQueueService.Retry retry) {

        /** An entry not sent from the dispatch pool (or queued before entries carried the pool job's id). */
        public QueueEntry(final BambuPrinter.CommandPPF command, final double grams, final GcodeSource source,
                final OrderRef orderRef, final MappingPart part) {
            this(command, grams, source, orderRef, part, null, null);
        }

        /** Convenience constructor for the common case: a file from the batch print library. */
        public QueueEntry(final BambuPrinter.CommandPPF command, final double grams) {
            this(command, grams, GcodeSource.LIBRARY, null, null);
        }

        /** Backward-compatible constructor for entries with no order linkage. */
        public QueueEntry(final BambuPrinter.CommandPPF command, final double grams, final GcodeSource source) {
            this(command, grams, source, null, null);
        }

        /** Backward-compatible constructor for entries queued before the part was carried. */
        public QueueEntry(final BambuPrinter.CommandPPF command, final double grams, final GcodeSource source,
                final OrderRef orderRef) {
            this(command, grams, source, orderRef, null);
        }

    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    Instance<BambuFtp> clientInstance;
    @Inject
    ManagedExecutor executor;
    @Inject
    PrintHistoryService historyService;
    @Inject
    BambuPrinters printers;
    @Inject
    NotificationService notificationService;
    @Inject
    OrderEventService events;
    @Inject
    SimulationService simulation;
    @Inject
    PlateYieldService plateYield;
    @Inject
    LibraryFileInfo fileInfo;
    /** Lazy to avoid an eager circular reference (AutoQueueService injects this service). */
    @Inject
    jakarta.enterprise.inject.Instance<AutoQueueService> autoQueueInstance;
    /** Lazy to avoid an eager circular reference (DispatchQueueService injects this service). */
    @Inject
    jakarta.enterprise.inject.Instance<DispatchQueueService> dispatchInstance;
    @Inject
    FaultHoldService faultHold;
    @Inject
    RetrySettingsService retrySettings;
    @Inject
    jakarta.enterprise.inject.Instance<PrintAiService> aiInstance;

    private final Map<String, List<QueueEntry>> data = new HashMap<>();
    private boolean dirty;

    /** The last queue-started job per printer, so a failure can be matched back to its entry for auto-requeue. */
    record StartedJob(QueueEntry original, String effectiveFile) {
    }

    final Map<String, StartedJob> lastStarted = new java.util.concurrent.ConcurrentHashMap<>();
    /** printer|file|orderId → retry attempts, so a failing job is only auto-requeued once. */
    private final Map<String, Integer> retryCounts = new java.util.concurrent.ConcurrentHashMap<>();

    private Path getPath() {
        return Path.of(config.queueFile());
    }

    @PostConstruct
    synchronized void load() {
        final Path path = getPath();
        if (!JsonStore.exists(path)) {
            return;
        }
        try {
            final JsonStore.Loaded<Map<String, List<QueueEntry>>> loaded = JsonStore.read(mapper, path,
                    new TypeReference<Map<String, List<QueueEntry>>>() {
            });
            if (loaded.value() != null) {
                loaded.value().forEach((k, v) -> data.put(k, new ArrayList<>(v)));
                Log.infof("PrintQueueService: loaded queues for %d printer(s) from %s", loaded.value().size(), path);
            }
            if (loaded.problem() != null) {
                notificationService.notifyEvent("error", "print queues",
                        "The print queue file had a problem at startup: %s. Check the printer queues on the Automation page."
                                .formatted(loaded.problem()));
            }
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "PrintQueueService: cannot load %s: %s", path, ex.getMessage());
            notificationService.notifyEvent("error", "print queues",
                    "The printer queues could not be loaded at startup (%s), so they start EMPTY. The damaged file was kept beside it."
                            .formatted(ex.getMessage()));
        }
    }

    private synchronized void save() {
        if (!dirty) {
            return;
        }
        try {
            JsonStore.write(mapper, getPath(), data);
            dirty = false;
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "PrintQueueService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    @Shutdown
    void onShutdown() {
        save();
    }

    public synchronized List<QueueEntry> getQueue(final String printer) {
        return List.copyOf(data.getOrDefault(printer, List.of()));
    }

    public synchronized int size(final String printer) {
        return data.getOrDefault(printer, List.of()).size();
    }

    /**
     * Runs {@code action} holding the queue lock, so nothing is added to, removed from or started off any queue
     * meanwhile. For a caller that must check a queue and act on what it saw as one step (the dispatcher's last
     * check before sending). The calls on this service inside {@code action} take the same lock again, which is fine.
     */
    public synchronized <T> T underLock(final java.util.function.Supplier<T> action) {
        return action.get();
    }

    /** True when an entry sent from the dispatch pool job {@code jobId} is waiting in any printer's queue. */
    public synchronized boolean hasJob(final String jobId) {
        return jobId != null && data.values().stream().flatMap(List::stream).anyMatch(e -> jobId.equals(e.jobId()));
    }

    /** Takes the entry sent from the dispatch pool job {@code jobId} off this printer's queue. False when it isn't there. */
    public synchronized boolean takeJob(final String printer, final String jobId) {
        final List<QueueEntry> queue = data.get(printer);
        if (queue == null || !queue.removeIf(e -> jobId.equals(e.jobId()))) {
            return false;
        }
        dirty = true;
        save();
        return true;
    }

    /**
     * Takes {@code entry} off the front of the printer's queue if it is still there, as the last step before its
     * print command goes out. False when it was removed or moved meanwhile.
     */
    private synchronized boolean takeIfStillFirst(final String printer, final QueueEntry entry) {
        final List<QueueEntry> queue = data.get(printer);
        if (!isFirst(queue, entry)) {
            return false;
        }
        queue.remove(0);
        dirty = true;
        save();
        return true;
    }

    /** True when {@code entry} itself (not an equal copy) is first in {@code queue}. */
    static boolean isFirst(final List<QueueEntry> queue, final QueueEntry entry) {
        return queue != null && !queue.isEmpty() && queue.get(0) == entry;
    }

    public synchronized Optional<QueueEntry> peek(final String printer) {
        final List<QueueEntry> queue = data.getOrDefault(printer, List.of());
        return queue.isEmpty() ? Optional.empty() : Optional.of(queue.get(0));
    }

    public synchronized void add(final String printer, final QueueEntry entry) {
        data.computeIfAbsent(printer, k -> new ArrayList<>()).add(entry);
        dirty = true;
        save();
    }

    /**
     * Removes the given entry (matched by identity, so safe against the queue having shifted since the UI
     * rendered it - a render-time index could silently delete a different job). No-op if the entry is no
     * longer queued.
     * <p>
     * An ORDER job goes back into the dispatch pool rather than being dropped: taking it off
     * this printer means "not here", not "don't print it" - the order still expects it, and silently losing it
     * leaves that order stuck at N-1/N forever. Cancelling for real is the bin on the dispatch pool itself, which
     * also tells the order to stop expecting the job.
     */
    public synchronized void removeEntry(final String printer, final QueueEntry entry) {
        final List<QueueEntry> queue = data.get(printer);
        if (queue == null) {
            return;
        }
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i) == entry) {
                queue.remove(i);
                dirty = true;
                save();
                returnToDispatchPool(entry, printer);
                return;
            }
        }
    }

    /**
     * Takes every not-yet-started job for one order off every printer's queue, for good - they are NOT handed
     * back to the dispatch pool. For a cancelled order only.
     *
     * @return what was removed
     */
    public synchronized List<QueueEntry> removeOrderEntries(final String market, final String orderId) {
        final List<QueueEntry> removed = new ArrayList<>();
        for (final List<QueueEntry> queue : data.values()) {
            final java.util.Iterator<QueueEntry> it = queue.iterator();
            while (it.hasNext()) {
                final QueueEntry e = it.next();
                if (e.orderRef() != null && market.equals(e.orderRef().market()) && orderId.equals(e.orderRef().orderId())) {
                    it.remove();
                    removed.add(e);
                }
            }
        }
        if (!removed.isEmpty()) {
            dirty = true;
            save();
        }
        return removed;
    }

    /** True when removing this entry will hand it back to the dispatch pool instead of discarding it. */
    public static boolean returnsToPool(final QueueEntry entry) {
        return entry.orderRef() != null && entry.part() != null;
    }

    private void returnToDispatchPool(final QueueEntry entry, final String printer) {
        if (!returnsToPool(entry)) {
            return;
        }
        for (int i = 0; i < piecesOn(entry, printer); i++) {
            dispatchInstance.get().enqueue(entry.part(), entry.orderRef(), entry.retry());
        }
        Log.infof("PrintQueueService: %s returned to the dispatch pool (removed from a printer queue)",
                entry.command().filename());
    }

    /**
     * One pool job per PIECE. An entry on the H2D for a plate of two stands for two pieces, and the pool
     * counts in pieces - handing back one would quietly lose the other from the order.
     */
    private int piecesOn(final QueueEntry entry, final String printer) {
        return printers.getPrinterDetail(printer).map(d -> entry.part().yieldFor(d.printer().getModel())).orElse(1);
    }

    private static String baseName(final String path) {
        final int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /** Bambu's print error for a cancelled task: a stop from the app, the printer's screen or Bambu Handy. */
    static final int PRINT_ERROR_CANCELLED = 0x0300400C;

    /**
     * Whether a print that ended Failed was stopped on purpose: the printer reports "cancelled", or this app sent
     * STOP during the job - unless the failure check had paused it, when the stop is the end of a real failure.
     */
    static boolean stoppedByPerson(final int printError, final Optional<java.time.Instant> lastStop,
            final java.time.Instant started, final boolean pausedForFailure) {
        if (pausedForFailure) {
            return false;
        }
        final boolean stopDuringJob = lastStop.isPresent() && started != null && !lastStop.get().isBefore(started);
        return printError == PRINT_ERROR_CANCELLED || stopDuringJob;
    }

    /** Puts an entry at the FRONT of a printer's queue (used by auto-requeue so the retry goes next). */
    public synchronized void requeueFront(final String printer, final QueueEntry entry) {
        data.computeIfAbsent(printer, k -> new ArrayList<>()).add(0, entry);
        dirty = true;
        save();
    }

    /** Moves an existing entry (matched by identity) to the front of its printer's queue. */
    public synchronized void moveToFront(final String printer, final QueueEntry entry) {
        final List<QueueEntry> queue = data.get(printer);
        if (queue == null) {
            return;
        }
        for (int i = 1; i < queue.size(); i++) {
            if (queue.get(i) == entry) {
                queue.remove(i);
                queue.add(0, entry);
                dirty = true;
                save();
                return;
            }
        }
    }

    /**
     * Called by {@link PrintHistoryService} when any print ends. When the ended print was queue-started, this
     * matches it back to its queue entry and - if auto-requeue is enabled - gives a failed job ONE retry
     * (auto-start's bed-clear gate still applies before it runs again): from the dispatch pool when another printer
     * can print it (see {@link DispatchQueueService.Retry}), else from the front of this printer's queue.
     * A second failure of the same job stops and alerts instead of looping filament into the bin.
     */
    /**
     * @return true when the job was put back on the queue for a retry. The caller needs this: a requeued job is
     *         still going to produce its part, so its order must keep expecting it, while one that ends here for
     *         good must release that expectation or the order can never complete.
     */
    public boolean onJobEnded(final PrintHistoryService.PrintJob job) {
        return onJobEnded(job, true);
    }

    /**
     * @param allowRequeue false when a failure must not be retried - the order the job was for has been
     *                     cancelled. The bookkeeping for the ended job is still cleared.
     */
    public boolean onJobEnded(final PrintHistoryService.PrintJob job, final boolean allowRequeue) {
        final StartedJob started = lastStarted.get(job.printer());
        // Compare basenames: a job started from an SD subfolder (the dedup path, e.g. "_Desk/x.gcode.3mf") is
        // reported back by the printer as just "x.gcode.3mf". Comparing the full path never matched those, so
        // every subfolder start ended "not requeued" and released its order's expected job (8 of 8 in the logs
        // through 2026-09-16; the only two that did requeue were root-level files).
        if (started == null || job.file() == null || job.file().isBlank()
                || !baseName(started.effectiveFile()).equals(baseName(job.file()))) {
            return false;
        }
        lastStarted.remove(job.printer());
        final String key = "%s|%s|%s".formatted(job.printer(), started.original().command().filename(),
                started.original().orderRef() == null ? "" : started.original().orderRef().orderId());
        if ("Finished".equals(job.result()) || !allowRequeue) {
            retryCounts.remove(key);
            return false;
        }
        // A stop a person chose is not a failure to retry. On 2026-12-10 the farm wrongly put an already-printed
        // organizer back in the pool, it started on P1S, the owner pressed Stop - and the retry queued it AGAIN.
        // The one exception: the failure check paused it first (spaghetti), and the stop finishes that failure.
        final Optional<BambuPrinter> printer = printers.getPrinter(job.printer());
        if (printer.isPresent() && stoppedByPerson(printer.get().getPrintError(), printer.get().getLastStopCommand(),
                job.started() == null ? null : job.started().toInstant(),
                job.started() != null && aiInstance.get().pausedForFailureSince(job.printer(), job.started().toInstant()))) {
            retryCounts.remove(key);
            Log.infof("PrintQueueService: %s: %s was stopped by a person - not retried", job.printer(), job.file());
            events.record(started.original().orderRef(), OrderEventService.NOTE, job.printer(), "Stopped by hand - not retried");
            return false;
        }
        // A hardware fault is not retried: the same job on the same broken printer fails the same way (the H2D's
        // bed leveling, 2026-11-12). Hold the printer for a person; the job goes back to its order's pool.
        final Optional<String> hardware = "Empty".equals(job.result())
                ? Optional.of("The job finished with nothing on the plate - a clogged nozzle or filament that never fed.")
                : printers.getPrinter(job.printer()).flatMap(p -> HmsCodes.hardwareFault(p,
                        job.started() == null ? null : job.started().toInstant(), java.time.Instant.now()));
        if (hardware.isPresent()) {
            return holdForFault(job, started.original(), key, hardware.get());
        }
        if (!autoQueueInstance.get().isAutoRequeueEnabled()) {
            return false;
        }
        final int attempts = retryCounts.getOrDefault(key, 0);
        if (attempts >= 1 || started.original().retry() != null) {
            retryCounts.remove(key);
            Log.warnf("PrintQueueService: %s: %s failed again after a retry - giving up", job.printer(), job.file());
            events.record(started.original().orderRef(), OrderEventService.PROBLEM, job.printer(), "Failed again after a retry - not retried");
            notificationService.notifyEvent("auto_requeue", job.printer(),
                    "%s failed AGAIN after an automatic retry - not requeueing, needs a human (%s)"
                            .formatted(job.file(), job.result()));
            return false;
        }
        // Another printer first: on 2026-12-21 a part failed on P1S-3 five times in two and a half hours, once as
        // this retry, before anybody moved it - and it printed at the first try on P1S-2.
        final QueueEntry entry = started.original();
        if (retrySettings.isElsewhere() && returnsToPool(entry)
                && dispatchInstance.get().anotherCanPrint(entry.part(), job.printer(), piecesOn(entry, job.printer()))) {
            dispatchInstance.get().enqueueRetry(entry.part(), entry.orderRef(), job.printer(), piecesOn(entry, job.printer()));
            events.record(entry.orderRef(), OrderEventService.RETRY, job.printer(),
                    "Print %s on %s - back in the pool for one retry on another printer".formatted(job.result().toLowerCase(), job.printer()));
            Log.infof("PrintQueueService: %s: %s ended %s - back in the pool for one retry on another printer",
                    job.printer(), job.file(), job.result());
            notificationService.notifyEvent("auto_requeue", job.printer(),
                    "Print %s: %s - it gets one automatic retry on another printer. If none has taken it within %s, %s can take it again."
                            .formatted(job.result().toLowerCase(), job.file(),
                                    DispatchQueueService.formatMinutes((int) retrySettings.getWait().toMinutes()), job.printer()));
            return true;
        }
        retryCounts.put(key, attempts + 1);
        requeueFront(job.printer(), started.original());
        events.record(started.original().orderRef(), OrderEventService.RETRY, job.printer(),
                "Print %s - put back first in %s's queue for one retry".formatted(job.result().toLowerCase(), job.printer()));
        Log.infof("PrintQueueService: %s: %s ended %s - auto-requeued at the front for one retry", job.printer(), job.file(), job.result());
        notificationService.notifyEvent("auto_requeue", job.printer(),
                "Print %s: %s - automatically requeued for one retry (bed-clear gate still applies)"
                        .formatted(job.result().toLowerCase(), job.file()));
        return true;
    }

    /**
     * @return true when the job is still going to be printed (back in the pool, or first in this printer's queue
     *         for when it is released), so its order keeps expecting it
     */
    private boolean holdForFault(final PrintHistoryService.PrintJob job, final QueueEntry entry, final String key,
            final String reason) {
        retryCounts.remove(key);
        faultHold.hold(job.printer(), reason);
        final boolean keep = autoQueueInstance.get().isAutoRequeueEnabled();
        final String where;
        if (!keep) {
            where = "Auto-requeue is off, so the job is not queued again.";
        } else if (returnsToPool(entry)) {
            returnToDispatchPool(entry, job.printer());
            where = "The job is back in the dispatch pool for %s - another printer that can print it takes it, or this one once released."
                    .formatted(entry.orderRef().label());
        } else {
            requeueFront(job.printer(), entry);
            where = "The job is first in %s's queue for when it is released.".formatted(job.printer());
        }
        events.record(entry.orderRef(), OrderEventService.HOLD, job.printer(),
                "%s held after a hardware fault - %s".formatted(job.printer(), where));
        Log.warnf("PrintQueueService: %s: %s ended %s with a hardware fault - printer held, not retried: %s",
                job.printer(), job.file(), job.result(), reason);
        notificationService.notifyEvent("fault_hold", job.printer(),
                "%s is held - %s %s with a hardware fault, so it was NOT retried:\n%s\n%s\nFix the printer, then press Release hold on it to put it back to work."
                        .formatted(job.printer(), job.file(), job.result().toLowerCase(), reason, where));
        return keep;
    }

    private synchronized void removeFirst(final String printer, final QueueEntry entry) {
        final List<QueueEntry> queue = data.get(printer);
        if (queue != null && !queue.isEmpty() && queue.get(0) == entry) {
            queue.remove(0);
            dirty = true;
        }
        save();
    }

    /** SD-card system folders that can't contain user project files - skipped by the subfolder scan. */
    private static final Set<String> SYSTEM_DIRS = Set.of("image", "ipcam", "logger", "recorder", "timelapse", "cache", "verify_job");

    /**
     * Ensures {@code filename} is available on the printer's SD card, uploading it only when necessary, and
     * returns the SD path the print should actually use. An identical file (same name and size) already
     * present at the root <b>or in a first-level subfolder</b> (e.g. a hand-organized {@code _Desk/part.3mf})
     * is reused in place instead of re-uploading a duplicate copy to the root.
     */
    private String uploadIfNeeded(final BambuPrinters.PrinterDetail detail, final String filename, final File file) throws IOException {
        final BambuFtp client = clientInstance.get().setup(detail, (total, bytes, stream) -> {
        });
        try {
            client.doConnect();
            if (!client.doLogin()) {
                throw new IOException("FTP login failed");
            }
            final FTPFile[] rootEntries = client.listFiles();
            final Optional<FTPFile> atRoot = Stream.of(rootEntries)
                    .filter(f -> f.isFile() && filename.equals(f.getName()))
                    .findAny();
            if (atRoot.isPresent() && atRoot.get().getSize() == file.length()) {
                Log.debugf("%s: queue file already on SD card: %s", detail.name(), filename);
                return filename;
            }
            // Not at the root - check first-level subfolders before uploading a duplicate
            for (final FTPFile dir : rootEntries) {
                if (!dir.isDirectory() || dir.getName().startsWith(".") || SYSTEM_DIRS.contains(dir.getName().toLowerCase())) {
                    continue;
                }
                final Optional<FTPFile> inDir = Stream.of(client.listFiles(dir.getName()))
                        .filter(f -> f.isFile() && filename.equals(f.getName()) && f.getSize() == file.length())
                        .findAny();
                if (inDir.isPresent()) {
                    final String path = dir.getName() + "/" + filename;
                    Log.infof("%s: queue file already on SD card in a subfolder, printing from there: %s", detail.name(), path);
                    return path;
                }
            }
            try (final FileInputStream stream = new FileInputStream(file)) {
                if (!client.doUpload(filename, stream)) {
                    throw new IOException("upload failed");
                }
            }
            // Confirm the bytes actually landed. A completed FTP conversation is not proof of an intact file -
            // a truncated transfer finishes cleanly and storeFile still returns true - and the printer's only
            // reply to a short .3mf is error 5004003, "problem parsing gcode.3mf", raised long after the
            // command was accepted. That failure mode cost an order a whole evening: the job left the pool,
            // never started, went back, uploaded the same broken file and failed again, eight times over.
            // Checking one number here turns it into an immediate, accurate error.
            final Optional<FTPFile> written = Stream.of(client.listFiles())
                    .filter(f -> f.isFile() && filename.equals(f.getName()))
                    .findAny();
            if (written.isEmpty()) {
                throw new IOException("upload reported success but %s is not on the SD card".formatted(filename));
            }
            if (written.get().getSize() != file.length()) {
                throw new IOException("upload was truncated - %s is %d bytes on the SD card, expected %d. The "
                        .formatted(filename, written.get().getSize(), file.length())
                        + "printer cannot parse a partial file; delete it from the card and retry.");
            }
            Log.infof("%s: uploaded %s (%d bytes, verified)", detail.name(), filename, file.length());
            return filename;
        } finally {
            try {
                client.doClose();
            } catch (IOException ex) {
                Log.error(ex.getMessage(), ex);
            }
        }
    }

    /**
     * Starts the next queued job on the printer. Caller is responsible for user confirmation (bed cleared). Callbacks run on a worker thread - wrap with
     * ui.access().
     */
    public void startNext(final String printerName, final Runnable onSuccess, final Consumer<String> onError) {
        startNext(printerName, "queue", onSuccess, onError);
    }

    /**
     * @param trigger recorded into print history so runs can be filtered by how they started -
     *                "queue" (manual Start Next) or "auto-start" (AI-gated auto-start)
     */
    public synchronized void startNext(final String printerName, final String trigger, final Runnable onSuccess, final Consumer<String> onError) {
        // synchronized closes the check-then-act race between isBlocked() below and setBlocked(true):
        // two sessions clicking Start Next at the same moment would otherwise both pass the check and
        // double-start the same job. The second caller now sees blocked=true and gets a clean error.
        final Optional<BambuPrinters.PrinterDetail> oDetail = printers.getPrinterDetail(printerName);
        if (oDetail.isEmpty()) {
            onError.accept("%s: unknown printer".formatted(printerName));
            return;
        }
        final BambuPrinters.PrinterDetail detail = oDetail.get();
        final Optional<QueueEntry> oEntry = peek(printerName);
        if (oEntry.isEmpty()) {
            onError.accept("%s: queue is empty".formatted(printerName));
            return;
        }
        if (!detail.printer().getGCodeState().isReady() || detail.printer().isBlocked()) {
            onError.accept("%s: printer is not ready".formatted(printerName));
            return;
        }
        final QueueEntry entry = oEntry.get();
        detail.printer().setBlocked(true);
        executor.submit(() -> {
            try {
                BambuPrinter.CommandPPF command = entry.command();
                // Rehearsal: everything that got us here ran for real - eligibility, filament match, the
                // bed-clear gate - but the irreversible half is skipped. No SD upload (don't leave files on a
                // printer), no expected-weight registration (no print will arrive to match it), no lastStarted
                // (nothing will end), and no print command. The entry still leaves the queue and onSuccess still
                // runs, so the dispatcher drains and reports exactly as it would for real.
                if (simulation.isEnabled()) {
                    removeFirst(printerName, entry);
                    Log.warnf("PrintQueueService: [SIMULATED] %s: would have started %s (plate %d) - simulate mode "
                            + "is on, so nothing was sent to the printer", printerName, command.filename(),
                            command.plateId());
                    notificationService.notifyEvent("simulate_mode", printerName,
                            "[SIMULATED] would have started %s on %s".formatted(command.filename(), printerName));
                    onSuccess.run();
                    return;
                }
                if (entry.source() == GcodeSource.LIBRARY) {
                    final File file = Path.of(config.batchPrint().library()).resolve(command.filename()).toFile();
                    if (!file.isFile()) {
                        onError.accept("%s: not in library: %s".formatted(printerName, command.filename()));
                        return;
                    }
                    // Last gate before anything reaches the printer, whatever queued the job (dispatch, auto-queue,
                    // Batch Print, a hand-edited queue): a file sliced for the other kind of printer is refused here.
                    // An H2D slice on a P1S moves outside its bed and calls a second nozzle it doesn't have.
                    final String wrong = fileInfo.mismatch(command.filename(), detail.printer().getModel());
                    if (wrong != null) {
                        Log.errorf("PrintQueueService: %s: REFUSED to start - %s", printerName, wrong);
                        // Out of this printer's queue, or auto-start would try it again every minute
                        removeFirst(printerName, entry);
                        notificationService.notifyEvent("error", printerName,
                                "Refused to start a job on %s: %s. Nothing was sent to the printer.".formatted(printerName, wrong));
                        onError.accept("%s: refused - %s".formatted(printerName, wrong));
                        return;
                    }
                    // A library entry may live in a project subfolder ("MyProject/part.3mf"), but the SD card only
                    // ever sees a bare filename - FTP upload and the existing-file scan both match on name alone.
                    // So resolve locally with the sub-path and hand the basename to the SD side.
                    final String sdName = Path.of(command.filename()).getFileName().toString();
                    final String sdPath = uploadIfNeeded(detail, sdName, file);
                    if (!sdPath.equals(command.filename())) {
                        // Either a project sub-path that must be flattened, or an identical file found in an SD
                        // subfolder that we print from instead of re-uploading a duplicate.
                        command = new BambuPrinter.CommandPPF(sdPath, command.plateId(), command.useAms(),
                                command.timelapse(), command.bedLevelling(), command.flowCalibration(),
                                command.vibrationCalibration(), command.amsMapping());
                    }
                }
                // SD_CARD entries reference a file already resident on the printer's SD card at this path -
                // nothing to upload, just send the print command directly.
                //
                // Last look before the command. The upload can take a minute, and meanwhile the entry may have been
                // removed (a person, a cancelled order) or reordered. It used to be sent regardless and only then
                // "removed" - so a job taken off the queue still printed, and a removed order job printed AND went
                // back to the pool. Taking it off the queue and deciding to send are now one step.
                if (!takeIfStillFirst(printerName, entry)) {
                    events.record(entry.orderRef(), OrderEventService.WITHDRAWN, printerName,
                            "Taken off %s's queue while its file was uploading - not started".formatted(printerName));
                    Log.warnf("PrintQueueService: %s: %s was removed from the queue while it was being prepared - not started",
                            printerName, command.filename());
                    onError.accept("%s: %s was taken off the queue while it was being prepared - not started"
                            .formatted(printerName, command.filename()));
                    return;
                }
                historyService.registerExpectedWeight(printerName, command.filename(), entry.grams(), trigger, entry.orderRef());
                lastStarted.put(printerName, new StartedJob(entry, command.filename()));
                // An H2D plate that holds two of a part counts as two when it finishes - recorded for every
                // start, so an ordinary one-piece print also clears what the last print left behind.
                plateYield.started(printerName, entry.orderRef(), entry.part(),
                        entry.part() == null ? 1 : entry.part().yieldFor(detail.printer().getModel()));
                try {
                    detail.printer().commandPrintProjectFile(command);
                } catch (RuntimeException ex) {
                    // Not sent: back where it was, so nothing is lost.
                    requeueFront(printerName, entry);
                    throw ex;
                }
                Log.infof("PrintQueueService: %s: started %s (plate %d)", printerName, command.filename(), command.plateId());
                onSuccess.run();
            } catch (Throwable ex) {
                Log.errorf(ex, "PrintQueueService: %s: %s", printerName, ex.getMessage());
                onError.accept("%s: %s".formatted(printerName, ex.getMessage()));
            } finally {
                detail.printer().setBlocked(false);
            }
        });
    }

}
