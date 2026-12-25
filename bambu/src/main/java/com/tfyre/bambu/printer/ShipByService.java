package com.tfyre.bambu.printer;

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
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The day each open order has to ship, and a reminder before it. The marketplaces count a late shipment against the shop,
 * and an order that waits for a printer looks the same here on its first day as on its last.
 * <p>
 * The reminder is off until switched on, on the Alerts page. It goes out once per order, in one message for all that are due,
 * from {@link #FROM} on and outside the quiet hours. Kept in {@code data/bambu-ship-by.json}.
 */
@ApplicationScoped
public class ShipByService {

    private static final String STORE_FILENAME = "bambu-ship-by.json";
    public static final int MAX_DAYS_BEFORE = 3;
    static final LocalTime FROM = LocalTime.of(8, 0);
    /**
     * eBay's deadline is the end of the day where its site is, which further east is the small hours of the next day. A
     * deadline before this time belongs to the evening before it.
     */
    private static final Duration NIGHT = Duration.ofHours(6);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.ENGLISH);

    /**
     * @param daysBefore remind this many days before the day, 0 = on the day; null = off
     * @param reminded   market|order to the day it was reminded about
     */
    record State(Integer daysBefore, Map<String, String> reminded) {

        State {
            daysBefore = daysBefore == null ? null : Math.clamp(daysBefore, 0, MAX_DAYS_BEFORE);
            reminded = reminded == null ? Map.of() : Map.copyOf(reminded);
        }
    }

    /** An open order with a day to ship by. */
    record Due(String key, String label, LocalDate day, OrderBoardService.Entry entry) {
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    EtsyOrderPollingService etsyPolling;
    @Inject
    EbayOrderPollingService ebayPolling;
    @Inject
    OrderBoardService board;
    @Inject
    BedWaitingService quietHours;
    @Inject
    NotificationService notifications;

    private volatile State state = new State(null, null);

    private Path getPath() {
        final Path parent = Path.of(config.maintenanceFile()).getParent();
        return parent != null ? parent.resolve(STORE_FILENAME) : Path.of(STORE_FILENAME);
    }

    @PostConstruct
    void load() {
        final Path path = getPath();
        if (!JsonStore.exists(path)) {
            return;
        }
        try {
            final State loaded = JsonStore.read(mapper, path, State.class).value();
            if (loaded != null) {
                state = loaded;
            }
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "ShipByService: cannot load %s, leaving the reminder off: %s", path, ex.getMessage());
        }
    }

    private void save(final State next) {
        state = next;
        try {
            JsonStore.write(mapper, getPath(), next);
        } catch (IOException ex) {
            Log.errorf(ex, "ShipByService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    /** Days before the ship-by day to remind, 0 = on the day itself; empty = no reminder. */
    public Optional<Integer> getDaysBefore() {
        return Optional.ofNullable(state.daysBefore());
    }

    public synchronized void setDaysBefore(final Optional<Integer> days) {
        // Moving it earlier reminds again about orders already reminded of, or the change would seem to do nothing.
        save(new State(days.orElse(null), Map.of()));
        Log.infof("ShipByService: reminder %s", days.map("%d day(s) before"::formatted).orElse("off"));
    }

    public static Optional<LocalDate> day(final EtsyApiClient.Receipt r, final ZoneId zone) {
        return r.shipBy().map(at -> at.atZone(zone).toLocalDate());
    }

    public static Optional<LocalDate> day(final EbayApiClient.Order o, final ZoneId zone) {
        return o.shipBy().map(at -> at.atZone(zone).minus(NIGHT).toLocalDate());
    }

    /** "today", "tomorrow", "Fri, Jan 9", or "Fri, Jan 9 (late)". */
    public static String describe(final LocalDate day, final LocalDate today) {
        return day.isBefore(today) ? DAY.format(day) + " (late)"
                : day.equals(today) ? "today" : day.equals(today.plusDays(1)) ? "tomorrow" : DAY.format(day);
    }

    @Scheduled(every = "10m", delayed = "4m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void check() {
        remind(LocalDate.now(), LocalTime.now());
    }

    private List<Due> open() {
        final ZoneId zone = ZoneId.systemDefault();
        final List<Due> out = new ArrayList<>();
        for (final EtsyApiClient.Receipt r : etsyPolling.getReceipts()) {
            final String id = String.valueOf(r.receiptId());
            day(r, zone).ifPresent(d -> out.add(new Due("etsy|" + id, OrderBoardService.label(r), d,
                    board.entry("etsy", id, OrderBoardService.label(r)))));
        }
        for (final EbayApiClient.Order o : ebayPolling.getOrders()) {
            day(o, zone).ifPresent(d -> out.add(new Due("ebay|" + o.orderId(), OrderBoardService.label(o), d,
                    board.entry("ebay", o.orderId(), OrderBoardService.label(o)))));
        }
        out.sort(Comparator.comparing(Due::day));
        return out;
    }

    synchronized void remind(final LocalDate today, final LocalTime now) {
        final Integer days = state.daysBefore();
        if (days == null || now.isBefore(FROM) || quietHours.quiet(now)) {
            return;
        }
        final List<Due> due = open().stream()
                .filter(d -> !today.isBefore(d.day().minusDays(days)))
                .filter(d -> !d.day().toString().equals(state.reminded().get(d.key())))
                .toList();
        if (due.isEmpty()) {
            return;
        }
        // Remembered by day, and dropped a month after it: an order that is shipped just stops being asked about.
        final Map<String, String> reminded = new LinkedHashMap<>(state.reminded());
        reminded.values().removeIf(d -> LocalDate.parse(d).isBefore(today.minusDays(30)));
        due.forEach(d -> reminded.put(d.key(), d.day().toString()));
        save(new State(days, reminded));
        notifications.notifyEvent("ship_by", "orders", message(due, today));
    }

    static String message(final List<Due> due, final LocalDate today) {
        final StringBuilder sb = new StringBuilder(due.size() == 1 ? "1 order to ship soon:" : due.size() + " orders to ship soon:");
        due.stream().limit(10).forEach(d -> sb.append("\n- %s, ship by %s: %s".formatted(d.label(), describe(d.day(), today), standing(d.entry()))));
        if (due.size() > 10) {
            sb.append("\nand %d more".formatted(due.size() - 10));
        }
        return sb.toString();
    }

    private static String standing(final OrderBoardService.Entry e) {
        final String done = e.expected() > 1 ? " (%d of %d done)".formatted(e.printed(), e.expected()) : "";
        return switch (e.stage()) {
            case FAILED -> "a part failed" + done;
            case NOT_QUEUED -> "not queued yet";
            case READY -> "ready to ship";
            case PRINTING -> "printing" + done;
            case WAITING -> "waiting for a printer" + done;
        };
    }
}
