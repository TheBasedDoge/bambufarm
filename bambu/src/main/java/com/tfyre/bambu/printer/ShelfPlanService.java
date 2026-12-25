package com.tfyre.bambu.printer;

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
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The shelf planner: prints the parts that sell most while the farm would otherwise sit idle, so orders ship from
 * the shelf instead of waiting for a print.
 * <p>
 * <b>Demand.</b> Every sale line records the mapping it resolved to; that mapping lists the parts a unit needs. So
 * demand is counted per part (per stock key - file, plate, material, colour), not per listing: a shelf kit counts
 * each of its pieces, and two listings that share a part add up.
 * <p>
 * <b>Target.</b> For a part that sold at least {@link Settings#minSales} times in the look-back window:
 * {@code ceil(daily rate x cover days)}, capped at {@link Settings#maxPerPart}; the rate is the window's or the last
 * 30 days', whichever is higher. A part can instead be pinned to a
 * fixed number, or excluded.
 * <p>
 * <b>Printing.</b> A stock print is a normal dispatcher job tagged with an {@link OrderRef} whose market is
 * {@link #MARKET}, so it gets the same bed check, tray matching and start verification as an order job. The
 * dispatcher always serves order jobs first. This service only hands one over when nothing for an order is
 * waiting, the time window allows it, and enough printers stay free for the next order. A finished print adds its
 * pieces to stock ({@link #onShelfJobEnded}); a failed or empty one adds nothing and is not retried - the next
 * planning pass simply tries again.
 * <p>
 * Off by default, and in dry run when first switched on: it then only logs what it would have started.
 */
@ApplicationScoped
public class ShelfPlanService {

    /** {@link OrderRef#market()} of a stock print. The order id is the stock key it fills. */
    public static final String MARKET = "shelf";
    private static final String STORE_FILENAME = "bambu-shelf.json";
    private static final int LOG_MAX = 200;
    /** A stock job the dispatcher has not taken within this long is withdrawn, and that part rests for a while. */
    private static final Duration POOL_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration PART_REST = Duration.ofHours(2);
    /** Dry run: how often the same "would start" line may be logged for one part. */
    private static final Duration DRY_RUN_REPEAT = Duration.ofHours(6);
    /** Print time assumed for a file never printed here, when checking it ends inside the window. */
    static final Duration DEFAULT_ESTIMATE = Duration.ofHours(3);

    public enum Mode {
        AUTO, PIN, NEVER
    }

    /**
     * @param enabled           master switch
     * @param dryRun            plan and log, but start nothing
     * @param lookbackDays      sales window the rate is measured over
     * @param coverDays         how many days of sales to keep on the shelf
     * @param minSales          sales in the window before a part qualifies for AUTO
     * @param maxPerPart        cap on an AUTO target
     * @param reservePrinters   printers left free for orders - a stock print only starts when more are free
     * @param maxConcurrent     stock prints queued or printing at once
     * @param windowStart       stock prints start no earlier than this
     * @param windowEnd         ...and no later than this (earlier than start = the window runs overnight)
     * @param finishInWindow    also require the print to be done by {@code windowEnd}, so it is not left on a bed
     *                          while nobody is there to take it off
     * @param days              days of the week stock prints may start
     */
    public record Settings(boolean enabled, boolean dryRun, int lookbackDays, int coverDays, int minSales,
            int maxPerPart, int reservePrinters, int maxConcurrent, String windowStart, String windowEnd,
            boolean finishInWindow, Set<DayOfWeek> days) {

        public static Settings defaults() {
            return new Settings(false, true, 60, 5, 3, 3, 1, 2, "08:00", "22:00", true, EnumSet.allOf(DayOfWeek.class));
        }

        LocalTime start() {
            return parse(windowStart, LocalTime.of(8, 0));
        }

        LocalTime end() {
            return parse(windowEnd, LocalTime.of(22, 0));
        }

        private static LocalTime parse(final String s, final LocalTime fallback) {
            try {
                return LocalTime.parse(s);
            } catch (RuntimeException ex) {
                return fallback;
            }
        }
    }

    public record Override(Mode mode, int pinned) {
    }

    public record LogEntry(String at, String text) {
    }

    private record Store(Settings settings, Map<String, Override> overrides, List<LogEntry> log) {
    }

    /** What one part sold in the window, and the parts list to print it from. */
    public record Demand(String partKey, MappingPart template, int sold, int sold30) {
    }

    /**
     * One row of the plan.
     *
     * @param queued     stock pieces in the pool, in a printer queue or printing now
     * @param shortfall  target - on shelf - queued, never below 0
     * @param perWeek    sales per week over the window
     */
    public record Row(String partKey, String name, String material, String color, MappingPart template, int sold,
            int sold30, double perWeek, Mode mode, int target, int onShelf, int queued, int shortfall) {
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    SalesService sales;
    @Inject
    EtsyMappingService etsyMapping;
    @Inject
    EbayMappingService ebayMapping;
    @Inject
    StockService stock;
    @Inject
    Instance<DispatchQueueService> dispatch;
    @Inject
    PrintQueueService queueService;
    @Inject
    Instance<PrintHistoryService> history;
    @Inject
    BambuPrinters printers;
    @Inject
    AutoQueueService autoQueue;
    @Inject
    AutoStartService autoStart;
    @Inject
    PartCatalog catalog;

    private Settings settings = Settings.defaults();
    private final Map<String, Override> overrides = new LinkedHashMap<>();
    private final List<LogEntry> log = new ArrayList<>();
    /** part key → not offered again before this (a job the dispatcher never took). */
    private final Map<String, Instant> resting = new HashMap<>();
    /** pool job id → when it was handed to the dispatcher. */
    private final Map<String, Instant> handedOver = new HashMap<>();
    /** part key → last dry-run "would start" line. */
    private final Map<String, Instant> dryRunLogged = new HashMap<>();
    private volatile String status = "Not run yet";

    public static boolean isShelf(final OrderRef ref) {
        return ref != null && MARKET.equals(ref.market());
    }

    // -------------------------------------------------------------------------
    // persistence
    // -------------------------------------------------------------------------
    private Path path() {
        final Path parent = Path.of(config.maintenanceFile()).getParent();
        return parent != null ? parent.resolve(STORE_FILENAME) : Path.of(STORE_FILENAME);
    }

    @PostConstruct
    void load() {
        final Path p = path();
        if (!Files.exists(p)) {
            return;
        }
        try {
            final Store s = mapper.readValue(p.toFile(), new TypeReference<Store>() {
            });
            if (s.settings() != null) {
                settings = withDefaults(s.settings());
            }
            if (s.overrides() != null) {
                overrides.putAll(s.overrides());
            }
            if (s.log() != null) {
                log.addAll(s.log());
            }
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "ShelfPlanService: cannot load %s: %s", p, ex.getMessage());
        }
    }

    /** A settings file from an older version may lack fields: missing ones take the defaults. */
    private static Settings withDefaults(final Settings s) {
        final Settings d = Settings.defaults();
        return new Settings(s.enabled(), s.dryRun(), pos(s.lookbackDays(), d.lookbackDays()),
                pos(s.coverDays(), d.coverDays()), Math.max(0, s.minSales()), pos(s.maxPerPart(), d.maxPerPart()),
                Math.max(0, s.reservePrinters()), pos(s.maxConcurrent(), d.maxConcurrent()),
                s.windowStart() == null ? d.windowStart() : s.windowStart(),
                s.windowEnd() == null ? d.windowEnd() : s.windowEnd(), s.finishInWindow(),
                s.days() == null || s.days().isEmpty() ? d.days() : EnumSet.copyOf(s.days()));
    }

    private static int pos(final int v, final int fallback) {
        return v > 0 ? v : fallback;
    }

    private synchronized void save() {
        try {
            JsonStore.write(mapper, path(),
                    new Store(settings, new LinkedHashMap<>(overrides), new ArrayList<>(log)));
        } catch (IOException ex) {
            Log.errorf(ex, "ShelfPlanService: cannot save %s: %s", path(), ex.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // settings, overrides, log
    // -------------------------------------------------------------------------
    public synchronized Settings getSettings() {
        return settings;
    }

    public synchronized void setSettings(final Settings s) {
        final Settings before = settings;
        settings = withDefaults(s);
        if (before.enabled() != settings.enabled() || before.dryRun() != settings.dryRun()) {
            addLog(!settings.enabled() ? "Switched off" : settings.dryRun() ? "Switched on - dry run (nothing is printed)"
                    : "Switched on - printing for the shelf");
        }
        save();
    }

    public synchronized Override getOverride(final String partKey) {
        return overrides.getOrDefault(partKey, new Override(Mode.AUTO, 0));
    }

    public synchronized void setOverride(final String partKey, final Mode mode, final int pinned) {
        if (mode == Mode.AUTO) {
            overrides.remove(partKey);
        } else {
            overrides.put(partKey, new Override(mode, Math.max(0, pinned)));
        }
        save();
    }

    public synchronized List<LogEntry> getLog() {
        return List.copyOf(log);
    }

    public String getStatus() {
        return status;
    }

    private synchronized void addLog(final String text) {
        log.add(0, new LogEntry(OffsetDateTime.now().toString(), text));
        while (log.size() > LOG_MAX) {
            log.remove(log.size() - 1);
        }
        Log.infof("ShelfPlanService: %s", text);
        save();
    }

    // -------------------------------------------------------------------------
    // the plan
    // -------------------------------------------------------------------------

    /**
     * Pieces sold per part in the {@code lookbackDays} before {@code today}: each sale line's mapping expanded into
     * its parts, times the line's quantity and the part's pieces per unit. Cancelled and unmapped lines are
     * skipped. The template is the part as the newest sale's mapping lists it - tray and filament included.
     */
    static List<Demand> demand(final List<SalesService.Sale> lines, final Function<SalesService.Sale, List<MappingPart>> partsOf,
            final LocalDate today, final int lookbackDays) {
        final Map<String, int[]> counts = new LinkedHashMap<>();
        final Map<String, MappingPart> templates = new HashMap<>();
        final Map<String, String> templateDate = new HashMap<>();
        for (final SalesService.Sale s : lines) {
            if (s.cancelled() || s.mappingKey() == null || s.mappingKey().isBlank() || s.date() == null) {
                continue;
            }
            final LocalDate d;
            try {
                d = LocalDate.parse(s.date().substring(0, 10));
            } catch (RuntimeException ex) {
                continue;
            }
            final long age = java.time.temporal.ChronoUnit.DAYS.between(d, today);
            if (age < 0 || age >= lookbackDays) {
                continue;
            }
            for (final MappingPart p : partsOf.apply(s)) {
                if (p == null || p.path() == null || p.path().isBlank()) {
                    continue;
                }
                final String key = StockService.partKey(p);
                final int pieces = Math.max(1, s.quantity()) * Math.max(1, p.copiesPerUnit());
                final int[] c = counts.computeIfAbsent(key, k -> new int[2]);
                c[0] += pieces;
                if (age < 30) {
                    c[1] += pieces;
                }
                if (s.date().compareTo(templateDate.getOrDefault(key, "")) >= 0) {
                    templates.put(key, p);
                    templateDate.put(key, s.date());
                }
            }
        }
        final List<Demand> out = new ArrayList<>();
        counts.forEach((k, c) -> out.add(new Demand(k, templates.get(k), c[0], c[1])));
        return out;
    }

    /**
     * Sales per day: the window's average, or the last 30 days' when that is higher - a part that has started
     * selling faster gets a target for how it sells now, not diluted by a quiet month before.
     */
    static double perDay(final Settings s, final int sold, final int sold30) {
        final double window = (double) sold / Math.max(1, s.lookbackDays());
        return s.lookbackDays() > 30 ? Math.max(window, sold30 / 30.0) : window;
    }

    /** How many to keep on the shelf: see the class comment. */
    static int target(final Settings s, final Override o, final int sold, final int sold30) {
        if (o != null && o.mode() == Mode.NEVER) {
            return 0;
        }
        if (o != null && o.mode() == Mode.PIN) {
            return o.pinned();
        }
        if (sold < Math.max(1, s.minSales())) {
            return 0;
        }
        return (int) Math.min(s.maxPerPart(), Math.ceil(perDay(s, sold, sold30) * s.coverDays() - 1e-9));
    }

    /**
     * Whether a stock print may start at {@code now}: on an allowed day, inside the start window, and - when
     * {@code finishInWindow} - done before the window closes. A window whose end is before its start runs past
     * midnight (22:00-06:00); then the day that counts is the day it opened.
     */
    static Optional<String> outsideWindow(final Settings s, final LocalDateTime now, final Duration estimate) {
        final LocalTime start = s.start();
        final LocalTime end = s.end();
        final boolean overnight = end.isBefore(start);
        final LocalTime t = now.toLocalTime();
        final boolean inside = overnight ? !t.isBefore(start) || t.isBefore(end) : !t.isBefore(start) && t.isBefore(end);
        final String window = "%s-%s".formatted(start, end);
        if (!inside) {
            return Optional.of("outside the stock-print window (%s)".formatted(window));
        }
        final LocalDate opened = overnight && t.isBefore(end) ? now.toLocalDate().minusDays(1) : now.toLocalDate();
        if (!s.days().contains(opened.getDayOfWeek())) {
            return Optional.of("not a stock-print day (%s)".formatted(opened.getDayOfWeek().getDisplayName(
                    java.time.format.TextStyle.FULL, java.util.Locale.ENGLISH)));
        }
        if (s.finishInWindow()) {
            final LocalDateTime closes = (overnight ? opened.plusDays(1) : opened).atTime(end);
            if (now.plus(estimate).isAfter(closes)) {
                return Optional.of("a %s print would not finish before %s".formatted(hm(estimate), end));
            }
        }
        return Optional.empty();
    }

    private List<MappingPart> partsOf(final SalesService.Sale s) {
        if ("etsy".equals(s.market())) {
            final EtsyMappingService.MappingEntry e = etsyMapping.entries().get(s.mappingKey());
            return e == null || e.parts() == null ? List.of() : e.parts();
        }
        final EbayMappingService.MappingEntry e = ebayMapping.entries().get(s.mappingKey());
        return e == null || e.parts() == null ? List.of() : e.parts();
    }

    /** Stock pieces on their way, per part key: in the pool, in a printer queue, or printing now. */
    public Map<String, Integer> queued() {
        final Map<String, Integer> out = new HashMap<>();
        dispatch.get().getPool().stream().filter(j -> isShelf(j.orderRef()))
                .forEach(j -> out.merge(j.orderRef().orderId(), 1, Integer::sum));
        for (final BambuPrinters.PrinterDetail pd : printers.getPrintersDetail()) {
            queueService.getQueue(pd.name()).stream().filter(e -> isShelf(e.orderRef()))
                    .forEach(e -> out.merge(e.orderRef().orderId(), 1, Integer::sum));
            history.get().runningOrder(pd.name()).filter(ShelfPlanService::isShelf)
                    .ifPresent(r -> out.merge(r.orderId(), 1, Integer::sum));
        }
        return out;
    }

    /** The whole plan, biggest shortfall first. Parts that never sold but are pinned are included. */
    public List<Row> plan() {
        final Settings s = getSettings();
        final List<Demand> demand = demand(sales.getSales(), this::partsOf, LocalDate.now(), s.lookbackDays());
        final Map<String, Demand> byKey = new LinkedHashMap<>();
        demand.forEach(d -> byKey.put(d.partKey(), d));
        final Map<String, Override> ov;
        synchronized (this) {
            ov = new HashMap<>(overrides);
        }
        // A pinned part with no sales in the window still needs something to print it from.
        ov.forEach((k, o) -> {
            if (o.mode() == Mode.PIN && !byKey.containsKey(k)) {
                findTemplate(k).ifPresent(t -> byKey.put(k, new Demand(k, t, 0, 0)));
            }
        });
        final Map<String, Integer> onTheWay = queued();
        final List<Row> rows = new ArrayList<>();
        for (final Demand d : byKey.values()) {
            final Override o = ov.getOrDefault(d.partKey(), new Override(Mode.AUTO, 0));
            final int target = target(s, o, d.sold(), d.sold30());
            final int onShelf = stock.get(d.partKey());
            final int q = onTheWay.getOrDefault(d.partKey(), 0);
            final StockService.PartId id = StockService.describe(d.partKey());
            rows.add(new Row(d.partKey(), partName(d), id.material(), id.color(), d.template(), d.sold(), d.sold30(),
                    perDay(s, d.sold(), d.sold30()) * 7, o.mode(), target, onShelf, q,
                    Math.max(0, target - onShelf - q)));
        }
        rows.sort(Comparator.comparingInt(Row::shortfall).reversed()
                .thenComparing(Comparator.comparingInt(Row::sold).reversed())
                .thenComparing(Row::name));
        return rows;
    }

    private String partName(final Demand d) {
        if (d.template() != null) {
            final Optional<PartCatalog.Part> p = catalog.forMapping(d.template());
            if (p.isPresent() && p.get().name() != null && !p.get().name().isBlank()) {
                final int plate = d.template().plateId();
                return plate > 1 && p.get().slices().size() <= 1 ? "%s (plate %d)".formatted(p.get().name(), plate)
                        : p.get().name();
            }
        }
        return StockService.describe(d.partKey()).name();
    }

    /** Any mapping part, Etsy or eBay, whose stock key is {@code partKey}. */
    private Optional<MappingPart> findTemplate(final String partKey) {
        final List<MappingPart> all = new ArrayList<>();
        etsyMapping.entries().values().forEach(e -> {
            if (e.parts() != null) {
                all.addAll(e.parts());
            }
        });
        ebayMapping.entries().values().forEach(e -> {
            if (e.parts() != null) {
                all.addAll(e.parts());
            }
        });
        return all.stream().filter(p -> p != null && p.path() != null && partKey.equals(StockService.partKey(p))).findFirst();
    }

    /** Median finished duration of this file here, or {@link #DEFAULT_ESTIMATE}. */
    Duration estimate(final MappingPart part) {
        final String base = part.path().substring(part.path().lastIndexOf('/') + 1);
        final long[] d = history.get().getJobs().stream()
                .filter(j -> "Finished".equals(j.result()) && j.file() != null
                        && j.file().substring(j.file().lastIndexOf('/') + 1).equals(base))
                .mapToLong(PrintHistoryService.PrintJob::durationSeconds).sorted().toArray();
        return d.length == 0 ? DEFAULT_ESTIMATE : Duration.ofSeconds(d[d.length / 2]);
    }

    // -------------------------------------------------------------------------
    // the planning pass
    // -------------------------------------------------------------------------
    @Scheduled(every = "2m", delayed = "3m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        try {
            status = pass();
        } catch (RuntimeException ex) {
            status = "Error: " + ex.getMessage();
            Log.errorf(ex, "ShelfPlanService: planning pass failed: %s", ex.getMessage());
        }
    }

    /** One planning pass. Returns the line the Shelf page shows under its title. */
    String pass() {
        withdrawStale();
        final Settings s = getSettings();
        if (!s.enabled()) {
            return "Off";
        }
        final String mode = s.dryRun() ? "Dry run: " : "";
        if (!autoStart.isGloballyEnabled()) {
            return mode + "waiting - auto-start is switched off";
        }
        final DispatchQueueService d = dispatch.get();
        if (d.getPool().stream().anyMatch(j -> !isShelf(j.orderRef()))) {
            return mode + "waiting - order jobs come first";
        }
        final int onTheWay = queued().values().stream().mapToInt(Integer::intValue).sum();
        if (onTheWay >= s.maxConcurrent()) {
            return mode + "%d stock print%s on the way (limit %d)".formatted(onTheWay, onTheWay == 1 ? "" : "s", s.maxConcurrent());
        }
        final List<BambuPrinters.PrinterDetail> free = d.freePrinters();
        if (free.size() <= s.reservePrinters()) {
            return mode + "waiting - %d printer%s free, keeping %d for orders".formatted(free.size(),
                    free.size() == 1 ? "" : "s", s.reservePrinters());
        }
        final Instant now = Instant.now();
        final List<Row> plan = plan().stream().filter(r -> r.shortfall() > 0 && r.template() != null).toList();
        if (plan.isEmpty()) {
            return mode + "shelf is full - nothing to print";
        }
        String lastReason = null;
        for (final Row r : plan) {
            synchronized (this) {
                if (resting.getOrDefault(r.partKey(), Instant.MIN).isAfter(now)) {
                    continue;
                }
            }
            final MappingPart part = r.template();
            final List<String> can = free.stream()
                    .filter(pd -> autoQueue.resolveSlot(pd, part).isPresent())
                    .map(BambuPrinters.PrinterDetail::name).toList();
            if (can.isEmpty()) {
                lastReason = "no free printer has the file and filament for %s".formatted(r.name());
                continue;
            }
            final Optional<String> outside = outsideWindow(s, LocalDateTime.now(ZoneId.systemDefault()), estimate(part));
            if (outside.isPresent()) {
                lastReason = outside.get() + " (next: " + r.name() + ")";
                continue;
            }
            final String what = "%s - %d on the shelf, target %d (%s)".formatted(r.name(), r.onShelf(), r.target(),
                    String.join(" / ", can));
            if (s.dryRun()) {
                synchronized (this) {
                    if (dryRunLogged.getOrDefault(r.partKey(), Instant.MIN).plus(DRY_RUN_REPEAT).isBefore(now)) {
                        dryRunLogged.put(r.partKey(), now);
                        addLog("Would start " + what);
                    }
                }
                return "Dry run: would start " + what;
            }
            final OrderRef ref = new OrderRef(MARKET, r.partKey(), "Shelf stock: " + r.name());
            d.enqueue(part, ref);
            d.getPool().stream().filter(j -> isShelf(j.orderRef()) && r.partKey().equals(j.orderRef().orderId()))
                    .forEach(j -> {
                        synchronized (this) {
                            handedOver.putIfAbsent(j.id(), now);
                        }
                    });
            addLog("Started " + what);
            d.passNow();
            return "Starting " + what;
        }
        return mode + "waiting - " + (lastReason == null ? "every part with a shortfall is resting" : lastReason);
    }

    /**
     * A stock job the dispatcher did not take in {@link #POOL_TIMEOUT} - its bed was not clear, or the printer was
     * taken by an order - is withdrawn rather than left to wait in the pool like an order job.
     */
    private void withdrawStale() {
        final Instant now = Instant.now();
        final DispatchQueueService d = dispatch.get();
        final Set<String> inPool = new java.util.HashSet<>();
        for (final DispatchQueueService.PendingJob j : d.getPool()) {
            if (!isShelf(j.orderRef())) {
                continue;
            }
            inPool.add(j.id());
            final Instant since;
            synchronized (this) {
                since = handedOver.computeIfAbsent(j.id(), k -> now);
            }
            if (Duration.between(since, now).compareTo(POOL_TIMEOUT) > 0) {
                d.remove(j.id());
                synchronized (this) {
                    resting.put(j.orderRef().orderId(), now.plus(PART_REST));
                }
                addLog("Withdrew %s - no printer took it in %d min; trying again later"
                        .formatted(j.orderRef().label().replaceFirst("^Shelf stock: ", ""), POOL_TIMEOUT.toMinutes()));
            }
        }
        synchronized (this) {
            handedOver.keySet().retainAll(inPool);
        }
    }

    /** The dispatcher dropped a stock job (its bed was not clear): rest that part, the next pass tries another. */
    public void onDropped(final DispatchQueueService.PendingJob job, final String printer, final String why) {
        synchronized (this) {
            resting.put(job.orderRef().orderId(), Instant.now().plus(Duration.ofMinutes(30)));
            handedOver.remove(job.id());
        }
        addLog("%s: did not start %s - %s".formatted(printer,
                job.orderRef().label().replaceFirst("^Shelf stock: ", ""), why));
    }

    /** Called by {@link PrintHistoryService} when a stock print ends: a finished one goes on the shelf. */
    public void onShelfJobEnded(final PrintHistoryService.PrintJob job, final int pieces) {
        final String key = job.orderRef().orderId();
        final String name = job.orderRef().label().replaceFirst("^Shelf stock: ", "");
        if ("Finished".equals(job.result())) {
            final int now = stock.adjust(key, pieces, "Printed for the shelf on %s".formatted(job.printer()));
            addLog("%s finished %s - +%d, %d on the shelf".formatted(job.printer(), name, pieces, now));
        } else {
            addLog("%s: %s ended %s - nothing added".formatted(job.printer(), name, job.result().toLowerCase()));
        }
    }

    private static String hm(final Duration d) {
        final long h = d.toHours();
        final long m = d.toMinutesPart();
        return h > 0 ? "%dh %02dm".formatted(h, m) : "%dm".formatted(m);
    }
}
