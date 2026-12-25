package com.tfyre.bambu.printer;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.ToIntBiFunction;
import java.util.function.UnaryOperator;

/**
 * The production schedule on the Automation page: what each printer is doing now, and where the waiting jobs would
 * go next, worked out by playing the dispatcher forward.
 * <p>
 * Only the current print is known. Everything after it is an estimate built on three guesses: how long a file
 * takes (its average in print history, else the slicer's figure), how long a finished bed waits before someone
 * clears it ({@link #CLEAR_WAIT}, and nobody clears one during the quiet hours), and that each waiting job goes to
 * whichever printer that can make it comes free first - which is what the dispatcher does. A planned job turns into
 * a real bar the moment the printer starts it, and everything after shifts to match.
 */
@ApplicationScoped
public class ScheduleService {

    /** How long a finished bed is assumed to wait before someone clears it, outside the quiet hours. */
    public static final Duration CLEAR_WAIT = Duration.ofMinutes(15);
    /** A print whose length nothing on record can say. */
    static final Duration UNKNOWN_LENGTH = Duration.ofHours(1);
    /** A print whose printer reports no time left - mid-heating, say. */
    static final Duration UNKNOWN_REMAINING = Duration.ofMinutes(30);
    /** A bed already waiting longer than {@link #CLEAR_WAIT}: assume it's cleared this soon rather than in the past. */
    static final Duration OVERDUE_CLEAR = Duration.ofMinutes(5);

    public enum Kind {
        /** Printing now. */
        PRINTING,
        /** Paused now. */
        PAUSED,
        /** Finished (or failed), part believed on the bed. */
        WAITING_CLEAR,
        /** From the printer's own queue, estimated. */
        QUEUED,
        /** From the dispatch pool, estimated. */
        PLANNED
    }

    /** One bar. {@code estimated} for everything that hasn't started. */
    public record Bar(Instant start, Instant end, Kind kind, String label, String detail, boolean estimated) {
    }

    /** One printer's row. {@code note} says why it takes no work ("held", "offline", "not in auto-queue"). */
    public record Row(String printer, String note, List<Bar> bars) {
    }

    /** {@code unplaced}: waiting jobs no printer can take now (no filament loaded for them, say). */
    public record Schedule(Instant now, List<Row> rows, List<String> unplaced) {
    }

    @Inject
    BambuPrinters printers;
    @Inject
    DispatchQueueService dispatch;
    @Inject
    PrintQueueService queue;
    @Inject
    AutoQueueService autoQueue;
    @Inject
    FaultHoldService faultHold;
    @Inject
    BedClearService bedClear;
    @Inject
    AutoStartService autoStart;
    @Inject
    PrintAiService ai;
    @Inject
    PrintHistoryService history;
    @Inject
    ProfitCalculator calculator;
    @Inject
    LibraryFileInfo fileInfo;
    @Inject
    BedWaitingService quiet;

    // -------------------------------------------------------------------------
    // the plan, without the app around it (tested on its own)
    // -------------------------------------------------------------------------

    /** One printer while planning: when it is next free, and its bars so far. */
    static final class Lane {

        final String printer;
        final boolean takesWork;
        Instant freeAt;
        final List<Bar> bars = new ArrayList<>();

        Lane(final String printer, final boolean takesWork, final Instant freeAt) {
            this.printer = printer;
            this.takesWork = takesWork;
            this.freeAt = freeAt;
        }
    }

    /**
     * Plays the dispatcher forward: each waiting job, orders before shelf stock and oldest first, goes to the
     * printer that can make it and comes free soonest. A printer whose file makes several pieces (an H2D plate of
     * two) takes a whole plate's worth of the same part for the same order, or isn't a candidate.
     *
     * @param canMake  whether a printer has what a job needs (filament loaded, a file for its type)
     * @param yield    pieces one print of the job makes on a printer
     * @param length   how long the job prints on a printer
     * @param label    what to call the job on a printer
     * @param clearAt  when a bed that frees at the given time will actually be cleared (quiet hours)
     * @return the jobs no printer can take
     */
    static List<DispatchQueueService.PendingJob> plan(final List<Lane> lanes, final List<DispatchQueueService.PendingJob> jobs,
            final BiPredicate<String, DispatchQueueService.PendingJob> canMake,
            final ToIntBiFunction<String, DispatchQueueService.PendingJob> yield,
            final BiFunction<String, DispatchQueueService.PendingJob, Duration> length,
            final BiFunction<String, DispatchQueueService.PendingJob, String> label,
            final UnaryOperator<Instant> clearAt) {
        final List<DispatchQueueService.PendingJob> left = new ArrayList<>();
        jobs.stream().filter(j -> !ShelfPlanService.isShelf(j.orderRef())).forEach(left::add);
        jobs.stream().filter(j -> ShelfPlanService.isShelf(j.orderRef())).forEach(left::add);
        final List<DispatchQueueService.PendingJob> unplaced = new ArrayList<>();
        while (!left.isEmpty()) {
            final DispatchQueueService.PendingJob job = left.remove(0);
            Lane best = null;
            List<DispatchQueueService.PendingJob> bestExtras = List.of();
            for (final Lane lane : lanes) {
                if (!lane.takesWork || !canMake.test(lane.printer, job)) {
                    continue;
                }
                final int pieces = Math.max(1, yield.applyAsInt(lane.printer, job));
                final List<DispatchQueueService.PendingJob> extras = new ArrayList<>();
                if (pieces > 1) {
                    for (final DispatchQueueService.PendingJob other : left) {
                        if (extras.size() >= pieces - 1) {
                            break;
                        }
                        if (sameOrderAndPart(job, other)) {
                            extras.add(other);
                        }
                    }
                    if (extras.size() < pieces - 1) {
                        continue; // a half-used plate would print pieces nobody ordered
                    }
                }
                if (best == null || lane.freeAt.isBefore(best.freeAt)) {
                    best = lane;
                    bestExtras = extras;
                }
            }
            if (best == null) {
                unplaced.add(job);
                continue;
            }
            left.removeAll(bestExtras);
            final Instant start = best.freeAt;
            final Instant end = start.plus(length.apply(best.printer, job));
            final String name = label.apply(best.printer, job) + (bestExtras.isEmpty() ? "" : " × " + (bestExtras.size() + 1));
            best.bars.add(new Bar(start, end, Kind.PLANNED, name,
                    job.orderRef() == null ? "" : job.orderRef().label(), true));
            best.freeAt = clearAt.apply(end.plus(CLEAR_WAIT));
        }
        return unplaced;
    }

    static boolean sameOrderAndPart(final DispatchQueueService.PendingJob a, final DispatchQueueService.PendingJob b) {
        return a.orderRef() != null && b.orderRef() != null && a.orderRef().market().equals(b.orderRef().market())
                && a.orderRef().orderId().equals(b.orderRef().orderId())
                && StockService.partKey(a.part()).equals(StockService.partKey(b.part()));
    }

    /** The first moment at or after {@code t} outside the quiet hours - nobody clears a bed at 3 am. */
    static Instant outsideQuiet(final Instant t, final LocalTime from, final LocalTime until, final ZoneId zone) {
        if (from == null || until == null || from.equals(until)) {
            return t;
        }
        final ZonedDateTime z = t.atZone(zone);
        if (!BedWaitingService.quiet(z.toLocalTime(), from, until)) {
            return t;
        }
        ZonedDateTime end = z.with(until);
        if (!end.isAfter(z)) {
            end = end.plusDays(1);
        }
        return end.toInstant();
    }

    /** "Balcony_Planter_SideWalls_H2D.gcode.3mf" → "Balcony Planter SideWalls". */
    static String pretty(final String file) {
        if (file == null || file.isBlank()) {
            return "Print";
        }
        String s = OrderEventService.baseName(file).replaceFirst("(?i)\\.gcode\\.3mf$", "").replaceFirst("(?i)\\.(3mf|gcode)$", "");
        s = s.replaceFirst("(?i)[_ -]H2D$", "");
        return s.replace('_', ' ').strip();
    }

    // -------------------------------------------------------------------------
    // the plan, from the farm as it is now
    // -------------------------------------------------------------------------

    public Schedule build() {
        final Instant now = Instant.now();
        final ZoneId zone = ZoneId.systemDefault();
        final LocalTime qFrom = quiet.getQuietFrom().orElse(null);
        final LocalTime qUntil = quiet.getQuietUntil().orElse(null);
        final UnaryOperator<Instant> clearAt = t -> outsideQuiet(t, qFrom, qUntil, zone);
        final Map<String, ProfitCalculator.FileCost> costs = calculator.fileCosts();

        final List<Lane> lanes = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        final List<BambuPrinters.PrinterDetail> details = printers.getPrintersDetail().stream()
                .sorted(Comparator.comparing(BambuPrinters.PrinterDetail::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        for (final BambuPrinters.PrinterDetail pd : details) {
            final String name = pd.name();
            final BambuPrinter p = pd.printer();
            final BambuConst.GCodeState state = p.getGCodeState();
            final boolean offline = state == BambuConst.GCodeState.OFFLINE || state == BambuConst.GCodeState.UNKNOWN;
            final boolean held = faultHold.isHeld(name);
            final boolean optedIn = autoQueue.isPrinterEnabled(name);
            final String note = offline ? "offline" : held ? "held" : !optedIn ? "not in auto-queue" : null;
            notes.add(note);
            final Lane lane = new Lane(name, note == null, now);
            final int remaining = p.getRemainingMinutes();
            if (state.isPrinting() || state == BambuConst.GCodeState.PAUSE) {
                final Optional<PrintHistoryService.RunningJob> run = history.running(name);
                final Instant start = run.map(r -> r.started().toInstant()).orElse(now);
                final Instant end = now.plus(remaining >= 0 ? Duration.ofMinutes(remaining) : UNKNOWN_REMAINING);
                final String file = run.map(PrintHistoryService.RunningJob::file).filter(f -> !f.isBlank())
                        .or(p::getLastPrintFile).orElse("");
                final String order = run.map(PrintHistoryService.RunningJob::orderRef).map(OrderRef::label).orElse("");
                final boolean paused = state == BambuConst.GCodeState.PAUSE;
                lane.bars.add(new Bar(start, end, paused ? Kind.PAUSED : Kind.PRINTING,
                        (paused ? "Paused · " : "") + pretty(file), order, remaining < 0));
                lane.freeAt = clearAt.apply(end.plus(CLEAR_WAIT));
            } else if ((state == BambuConst.GCodeState.FINISH || state == BambuConst.GCodeState.FAILED) && !bedKnownClear(name)) {
                final Instant since = autoStart.stateSince(name).orElse(now);
                final Instant clear = clearAt.apply(later(now.plus(OVERDUE_CLEAR), since.plus(CLEAR_WAIT)));
                lane.bars.add(new Bar(since, clear, Kind.WAITING_CLEAR,
                        state == BambuConst.GCodeState.FAILED ? "Failed · awaiting bed clear" : "Awaiting bed clear", "", true));
                lane.freeAt = clear;
            }
            // Its own queue goes first: auto-start runs it before the dispatcher sends the printer anything.
            for (final PrintQueueService.QueueEntry e : queue.getQueue(name)) {
                final Instant start = lane.freeAt;
                final Instant end = start.plus(length(costs, e.command().filename()));
                lane.bars.add(new Bar(start, end, Kind.QUEUED, pretty(e.command().filename()),
                        e.orderRef() == null ? "in its own queue" : e.orderRef().label(), true));
                lane.freeAt = clearAt.apply(end.plus(CLEAR_WAIT));
            }
            lanes.add(lane);
        }

        final Map<String, BambuPrinters.PrinterDetail> byName = new java.util.HashMap<>();
        details.forEach(d -> byName.put(d.name(), d));
        final List<DispatchQueueService.PendingJob> jobs = dispatch.getPool().stream()
                .filter(j -> dispatch.getParkedReason(j.id()).isEmpty())
                .toList();
        final List<DispatchQueueService.PendingJob> unplaced = plan(lanes, jobs,
                (printer, job) -> autoQueue.resolveSlot(byName.get(printer), job.part()).isPresent(),
                (printer, job) -> job.part().yieldFor(byName.get(printer).printer().getModel()),
                (printer, job) -> length(costs, job.part().pathFor(byName.get(printer).printer().getModel()).orElse(job.part().path())),
                (printer, job) -> pretty(job.part().pathFor(byName.get(printer).printer().getModel()).orElse(job.part().path())),
                clearAt);

        final List<Row> rows = new ArrayList<>();
        for (int i = 0; i < lanes.size(); i++) {
            rows.add(new Row(lanes.get(i).printer, notes.get(i), List.copyOf(lanes.get(i).bars)));
        }
        return new Schedule(now, rows, unplaced.stream()
                .map(j -> pretty(j.part().path()) + (j.orderRef() == null ? "" : " (" + j.orderRef().label() + ")"))
                .toList());
    }

    /** A bed someone marked cleared, or one the camera has passed since the printer last changed state. */
    private boolean bedKnownClear(final String printer) {
        if (bedClear.isCleared(printer)) {
            return true;
        }
        final Optional<Instant> since = autoStart.stateSince(printer);
        return ai.getLastCheck(printer)
                .filter(c -> "bed-clear".equals(c.checkType()) && Boolean.TRUE.equals(c.good()))
                .filter(c -> since.isEmpty() || !c.at().isBefore(since.get()))
                .isPresent();
    }

    /** How long a file prints: its average in history, else the slicer's figure, else an hour. */
    private Duration length(final Map<String, ProfitCalculator.FileCost> costs, final String libraryPath) {
        final ProfitCalculator.FileCost c = costs.get(ProfitCalculator.baseName(libraryPath));
        if (c != null && c.seconds() > 60) {
            return Duration.ofSeconds((long) c.seconds());
        }
        try {
            final LibraryFileInfo.Details d = fileInfo.details(libraryPath);
            if (d != null && d.seconds() > 60) {
                return Duration.ofSeconds(d.seconds());
            }
        } catch (RuntimeException ex) {
            // unreadable file - fall through
        }
        return UNKNOWN_LENGTH;
    }

    private static Instant later(final Instant a, final Instant b) {
        return a.isAfter(b) ? a : b;
    }
}
