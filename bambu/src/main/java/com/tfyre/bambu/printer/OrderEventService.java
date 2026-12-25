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
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What happened to each order, in order: received, queued or skipped, stock taken, every bed check, sent, started,
 * finished or failed, retried, held, withdrawn, cancelled, ready to ship, shipped.
 * <p>
 * Before this, answering "what happened to this order" meant reading the app log, the notification history, print
 * history and the pool file side by side. Each subsystem now adds a line here as it acts on an order.
 * <p>
 * For what happened before this log existed, {@link #timeline} adds lines rebuilt from print history, the
 * notification history and the order's queue time, marked as reconstructed - only up to the first recorded line,
 * so nothing appears twice.
 */
@ApplicationScoped
public class OrderEventService {

    private static final String STORE_FILENAME = "bambu-order-events.json";
    /** An order with nothing new for this long is dropped (shipped orders stop getting lines). */
    private static final Duration KEEP = Duration.ofDays(120);
    /** Lines kept per order; the oldest go first. */
    private static final int MAX_PER_ORDER = 300;
    /** Repeats of the same bed-check result on the same printer within this long are one line with a count. */
    private static final Duration COLLAPSE = Duration.ofHours(2);

    /** Kinds of line - drive the icon/colour on the Orders page. */
    public static final String RECEIVED = "received";
    public static final String QUEUED = "queued";
    public static final String SKIPPED = "skipped";
    public static final String STOCK = "stock";
    public static final String BED = "bed";
    public static final String SENT = "sent";
    public static final String STARTED = "started";
    public static final String PRINTED = "printed";
    public static final String FAILED = "failed";
    public static final String RETRY = "retry";
    public static final String HOLD = "hold";
    public static final String WITHDRAWN = "withdrawn";
    public static final String CANCELLED = "cancelled";
    public static final String READY = "ready";
    public static final String SHIPPED = "shipped";
    public static final String PROBLEM = "problem";
    public static final String NOTE = "note";

    /**
     * One recorded line.
     *
     * @param until when it last happened, for a line that stands for several ({@code count} > 1)
     */
    public record Event(Instant at, Instant until, int count, String kind, String printer, String text) {
    }

    /** One line of a timeline as shown. */
    public record Line(Instant at, Instant until, int count, String kind, String printer, String text, boolean reconstructed) {
    }

    @Inject
    ObjectMapper mapper;
    @Inject
    BambuConfig config;
    /** Lazy: these inject services that record here. */
    @Inject
    jakarta.enterprise.inject.Instance<PrintHistoryService> history;
    @Inject
    jakarta.enterprise.inject.Instance<NotificationService> notifications;
    @Inject
    jakarta.enterprise.inject.Instance<OrderTrackingService> tracking;

    private final Map<String, List<Event>> events = new HashMap<>();
    private boolean dirty;

    static String key(final String market, final String orderId) {
        return market + "|" + orderId;
    }

    // -------------------------------------------------------------------------
    // recording
    // -------------------------------------------------------------------------

    /** Records a line for the order {@code ref} is for. Nothing for a shelf print or a job with no order. */
    public void record(final OrderRef ref, final String kind, final String printer, final String text) {
        if (ref == null || ref.market() == null || ref.orderId() == null || ShelfPlanService.isShelf(ref)) {
            return;
        }
        record(ref.market(), ref.orderId(), kind, printer, text);
    }

    /** Records a line for the order whose print is under way on {@code printer}, if it is printing one. */
    public void forPrinter(final String printer, final String kind, final String text) {
        try {
            history.get().runningOrder(printer).ifPresent(ref -> record(ref, kind, printer, text));
        } catch (RuntimeException ex) {
            Log.debugf("OrderEventService: %s: %s", printer, ex.getMessage());
        }
    }

    public void record(final String market, final String orderId, final String kind, final String printer, final String text) {
        record(market, orderId, kind, printer, text, Instant.now());
    }

    synchronized void record(final String market, final String orderId, final String kind, final String printer,
            final String text, final Instant at) {
        if (market == null || orderId == null || orderId.isBlank()) {
            return;
        }
        final List<Event> list = events.computeIfAbsent(key(market, orderId), k -> new ArrayList<>());
        final String clean = text == null ? "" : text.strip();
        if (!list.isEmpty()) {
            final Event last = list.get(list.size() - 1);
            if (collapses(last, kind, printer, clean, at)) {
                list.set(list.size() - 1, new Event(last.at(), at, last.count() + 1, kind, printer, clean));
                dirty = true;
                return;
            }
        }
        list.add(new Event(at, at, 1, kind, printer, clean));
        while (list.size() > MAX_PER_ORDER) {
            list.remove(0);
        }
        dirty = true;
    }

    /**
     * True when a new line is a repeat of the last one: the same text again, or another bed-check refusal on the
     * same printer (the verdict's wording changes from check to check; the point - this bed wasn't clear - doesn't).
     */
    static boolean collapses(final Event last, final String kind, final String printer, final String text, final Instant at) {
        if (!last.kind().equals(kind) || !java.util.Objects.equals(last.printer(), printer)
                || Duration.between(last.until(), at).compareTo(COLLAPSE) > 0) {
            return false;
        }
        return BED.equals(kind) || last.text().equals(text);
    }

    // -------------------------------------------------------------------------
    // reading
    // -------------------------------------------------------------------------

    /** Every line for one order, oldest first, including the reconstructed ones from before recording began. */
    public List<Line> timeline(final String market, final String orderId) {
        final List<Event> recorded;
        synchronized (this) {
            recorded = List.copyOf(events.getOrDefault(key(market, orderId), List.of()));
        }
        final Instant firstRecorded = recorded.isEmpty() ? Instant.MAX : recorded.get(0).at();
        final List<Line> out = new ArrayList<>();
        recorded.forEach(e -> out.add(new Line(e.at(), e.until(), e.count(), e.kind(), e.printer(), e.text(), false)));
        reconstruct(market, orderId).stream()
                .filter(l -> l.at().isBefore(firstRecorded))
                .forEach(out::add);
        out.sort(Comparator.comparing(Line::at));
        return out;
    }

    /** Orders that have recorded lines, newest activity first - for looking up an order already shipped. */
    public synchronized List<String> knownOrders() {
        return events.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<String, List<Event>> e) -> e.getValue().get(e.getValue().size() - 1).until()).reversed())
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * An order a search turned up.
     *
     * @param last    its latest line
     * @param summary what it was for: its "Received" line where there is one, else its first line
     */
    public record Found(String market, String orderId, Instant last, String summary) {
    }

    private static final java.util.regex.Pattern ETSY_LABEL = java.util.regex.Pattern.compile("Etsy order #(\\d+)");
    private static final java.util.regex.Pattern EBAY_LABEL = java.util.regex.Pattern.compile("eBay order (\\d+-\\d+-\\d+)");

    /**
     * Orders whose number, buyer or items match {@code query} (any case), newest first: every order with recorded
     * lines, plus the older ones the notification history names (by their "Etsy order #… (buyer)" label).
     */
    public List<Found> search(final String query, final int limit) {
        final String q = query == null ? "" : query.strip().replaceFirst("^#", "").toLowerCase(java.util.Locale.ROOT);
        if (q.isEmpty()) {
            return List.of();
        }
        final Map<String, Found> found = new java.util.LinkedHashMap<>();
        synchronized (this) {
            events.forEach((k, list) -> {
                if (list.isEmpty()) {
                    return;
                }
                final boolean hit = k.toLowerCase(java.util.Locale.ROOT).contains(q)
                        || list.stream().anyMatch(e -> e.text().toLowerCase(java.util.Locale.ROOT).contains(q));
                if (hit) {
                    final int bar = k.indexOf('|');
                    final String summary = list.stream().filter(e -> RECEIVED.equals(e.kind())).findFirst()
                            .orElse(list.get(0)).text();
                    found.put(k, new Found(k.substring(0, bar), k.substring(bar + 1), list.get(list.size() - 1).until(), summary));
                }
            });
        }
        // From before recording began: the notification history names orders by label, buyer included.
        for (final NotificationService.LogEntry n : notificationLog()) {
            if (n.message() == null || !n.message().toLowerCase(java.util.Locale.ROOT).contains(q)) {
                continue;
            }
            final Instant at = parse(n.timestamp());
            for (final String[] m : List.of(new String[] { "etsy", null }, new String[] { "ebay", null })) {
                final java.util.regex.Matcher x = ("etsy".equals(m[0]) ? ETSY_LABEL : EBAY_LABEL).matcher(n.message());
                while (x.find()) {
                    final String k = key(m[0], x.group(1));
                    final Found old = found.get(k);
                    if (old == null) {
                        found.put(k, new Found(m[0], x.group(1), at == null ? Instant.EPOCH : at, shorten(n.message())));
                    } else if (at != null && at.isAfter(old.last())) {
                        found.put(k, new Found(old.market(), old.orderId(), at, old.summary()));
                    }
                }
            }
        }
        return found.values().stream()
                .sorted(Comparator.comparing(Found::last).reversed())
                .limit(limit)
                .toList();
    }

    /** Lines rebuilt from print history, the notification history and the queue time. */
    List<Line> reconstruct(final String market, final String orderId) {
        final List<Line> out = new ArrayList<>();
        for (final PrintHistoryService.PrintJob j : historyJobs()) {
            if (j.orderRef() == null || !market.equals(j.orderRef().market()) || !orderId.equals(j.orderRef().orderId())) {
                continue;
            }
            if (j.started() != null) {
                final Instant s = j.started().toInstant();
                out.add(new Line(s, s, 1, STARTED, j.printer(), "Printing %s".formatted(baseName(j.file())), true));
            }
            if (j.ended() != null) {
                final Instant e = j.ended().toInstant();
                out.add(new Line(e, e, 1, "Finished".equals(j.result()) ? PRINTED : FAILED, j.printer(),
                        "%s: %s (%s)".formatted(resultWord(j.result()), baseName(j.file()), duration(j.durationSeconds())), true));
            }
        }
        for (final NotificationService.LogEntry n : notificationLog()) {
            if (n.message() == null || !mentions(n.message(), orderId)) {
                continue;
            }
            final Instant at = parse(n.timestamp());
            if (at == null) {
                continue;
            }
            // Print starts and ends are already there from history, with better detail.
            if (List.of("finish", "fail", "stopped", "print_empty", "print_start").contains(n.event())) {
                continue;
            }
            out.add(new Line(at, at, 1, kindOf(n.event()), "dispatch pool".equals(n.printer()) ? null : printerOrNull(n.printer()),
                    shorten(n.message()), true));
        }
        // The queue time, unless the auto-queue notification already says it (an order queued by hand has none).
        if (out.stream().noneMatch(l -> QUEUED.equals(l.kind()))) {
            try {
                queuedAt(market, orderId).ifPresent(t -> out.add(new Line(t, t, 1, QUEUED, null, "Queued for printing", true)));
            } catch (RuntimeException ex) {
                Log.debugf("OrderEventService: no queue time for %s: %s", orderId, ex.getMessage());
            }
        }
        return out;
    }

    // The sources, behind methods a test can replace.

    Optional<Instant> queuedAt(final String market, final String orderId) {
        return tracking.get().queuedAt(market, orderId);
    }

    List<PrintHistoryService.PrintJob> historyJobs() {
        return history.get().getJobs();
    }

    List<NotificationService.LogEntry> notificationLog() {
        return notifications.get().getLog();
    }

    /** The order id as a whole word, so "123" doesn't match inside "41234". */
    static boolean mentions(final String message, final String orderId) {
        int i = message.indexOf(orderId);
        while (i >= 0) {
            final boolean before = i == 0 || !Character.isLetterOrDigit(message.charAt(i - 1));
            final int end = i + orderId.length();
            final boolean after = end >= message.length() || !Character.isLetterOrDigit(message.charAt(end));
            if (before && after) {
                return true;
            }
            i = message.indexOf(orderId, i + 1);
        }
        return false;
    }

    static String kindOf(final String event) {
        return switch (event == null ? "" : event) {
            case "new_order" -> RECEIVED;
            case "auto_queue" -> QUEUED;
            case "auto_queue_skipped" -> SKIPPED;
            case "order_from_stock" -> STOCK;
            case "auto_start" -> SENT;
            case "dispatch_blocked", "bed_check_stuck" -> BED;
            case "auto_requeue" -> RETRY;
            case "fault_hold" -> HOLD;
            case "order_printed" -> READY;
            case "order_cancelled" -> CANCELLED;
            case "order_needs_requeue", "shipped_early", "error" -> PROBLEM;
            default -> NOTE;
        };
    }

    private static String printerOrNull(final String printer) {
        return printer == null || printer.isBlank() || "Etsy".equals(printer) || "eBay".equals(printer)
                || "etsy".equals(printer) || "ebay".equals(printer) ? null : printer;
    }

    static String resultWord(final String result) {
        return switch (result == null ? "" : result) {
            case "Finished" -> "Printed";
            case "Empty" -> "Finished with an empty plate";
            case PrintHistoryService.UNKNOWN -> "Ended while the app was down, result unknown";
            default -> result;
        };
    }

    static String duration(final long seconds) {
        final long h = seconds / 3600;
        final long m = seconds % 3600 / 60;
        return h > 0 ? "%dh %02dm".formatted(h, m) : "%dm".formatted(m);
    }

    static String baseName(final String path) {
        if (path == null) {
            return "";
        }
        final String p = path.replace('\\', '/');
        return p.substring(p.lastIndexOf('/') + 1);
    }

    private static String shorten(final String s) {
        final String one = s.replace('\n', ' ').strip();
        return one.length() <= 400 ? one : one.substring(0, 397) + "...";
    }

    private static Instant parse(final String ts) {
        if (ts == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(ts).toInstant();
        } catch (RuntimeException ex) {
            try {
                return Instant.parse(ts);
            } catch (RuntimeException ex2) {
                return null;
            }
        }
    }

    // -------------------------------------------------------------------------
    // storage
    // -------------------------------------------------------------------------

    private Path getPath() {
        final Path parent = Path.of(config.maintenanceFile()).toAbsolutePath().getParent();
        return parent != null ? parent.resolve(STORE_FILENAME) : Path.of(STORE_FILENAME);
    }

    @PostConstruct
    synchronized void load() {
        final Path path = getPath();
        if (!JsonStore.exists(path)) {
            return;
        }
        try {
            final Map<String, List<Event>> loaded = JsonStore.read(mapper, path, new TypeReference<Map<String, List<Event>>>() {
            }).value();
            if (loaded != null) {
                loaded.forEach((k, v) -> events.put(k, new ArrayList<>(v)));
            }
            Log.infof("OrderEventService: timelines for %d order(s) from %s", events.size(), path);
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "OrderEventService: cannot load %s: %s", path, ex.getMessage());
        }
    }

    /** Written at most every half minute: a bed check refused every few minutes is not worth a write each. */
    @Scheduled(every = "30s", delayed = "30s", identity = "order-events-save")
    synchronized void save() {
        if (!dirty) {
            return;
        }
        final Instant cutoff = Instant.now().minus(KEEP);
        events.entrySet().removeIf(e -> e.getValue().isEmpty() || e.getValue().get(e.getValue().size() - 1).until().isBefore(cutoff));
        try {
            JsonStore.write(mapper, getPath(), events, false);
            dirty = false;
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "OrderEventService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    @Shutdown
    void onShutdown() {
        save();
    }

    /** For tests and the MCP tool: the recorded lines only. */
    synchronized Optional<List<Event>> recorded(final String market, final String orderId) {
        return Optional.ofNullable(events.get(key(market, orderId))).map(List::copyOf);
    }
}
