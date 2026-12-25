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
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Catches eBay packages that are late, from eBay's own tracking: eBay follows each package, fills in the
 * delivery time, and gives a latest-expected date. A package not delivered by the end of that day, or after
 * {@link #SLOW_DAYS} days in transit if that comes first, is late and sends one {@code shipment_late} alert.
 * <p>
 * Etsy is not covered: its API has the tracking number but nothing about delivery, and USPS's tracking API has
 * been closed to labels bought through the marketplaces since 2026-04-01.
 */
@ApplicationScoped
public class ShipmentWatchService {

    private static final String STORE = "bambu-shipments.json";
    /**
     * Days in transit that count as late even when eBay's estimate is later. eBay's "latest" dates are padded
     * (up to 11 days out) while the shop's eBay packages arrived in 2-7 days (Oct-Nov 2026), so the earlier of
     * the two is the early warning.
     */
    static final int SLOW_DAYS = 7;
    /** How far back to look. eBay's GetOrders cap. */
    static final int DAYS = 30;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE MMM d", Locale.US);

    public enum State {
        LATE, ON_THE_WAY, DELIVERED
    }

    /** A shipment and what the watcher makes of it. {@code due} is the local day it should arrive by. */
    public record Watched(EbayApiClient.Shipment shipment, State state, LocalDate due, String note) {

        public boolean late() {
            return state == State.LATE;
        }

        /** Whole days in transit, delivered or not. */
        public long days() {
            final Instant end = shipment.deliveredAt() != null ? shipment.deliveredAt() : Instant.now();
            return Math.max(0, Duration.between(shipment.shippedAt(), end).toDays());
        }
    }

    @Inject
    EbayApiClient ebay;
    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    BedWaitingService quietHours;
    @Inject
    Instance<NotificationService> notifications;

    private volatile List<Watched> current = List.of();
    private volatile Instant lastCheck;
    private volatile String lastError = "";
    /** orderId -> when its late alert went out, so a restart does not repeat it. */
    private final Map<String, String> alerted = new ConcurrentHashMap<>();

    @PostConstruct
    void load() {
        final Path f = file();
        if (Files.isRegularFile(f)) {
            try {
                alerted.putAll(mapper.readValue(f.toFile(), new TypeReference<Map<String, String>>() {
                }));
            } catch (IOException | RuntimeException ex) {
                Log.warnf("ShipmentWatchService: could not read %s: %s", f, ex.getMessage());
            }
        }
    }

    @Scheduled(every = "2h", delayed = "3m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        refresh(true);
    }

    /** Fetches from eBay and re-judges every shipment; alerts newly late ones when {@code alert} is set. */
    public synchronized void refresh(final boolean alert) {
        if (!ebay.isConnected()) {
            lastError = "eBay is not connected.";
            return;
        }
        final List<EbayApiClient.Shipment> fetched;
        try {
            fetched = ebay.getShipments(DAYS);
        } catch (Exception ex) {
            lastError = Optional.ofNullable(ex.getMessage()).orElse(ex.getClass().getSimpleName());
            Log.warnf("ShipmentWatchService: eBay fetch failed: %s", lastError);
            return;
        }
        final LocalDate today = LocalDate.now();
        current = fetched.stream().map(s -> judge(s, today, ZoneId.systemDefault()))
                .sorted(Comparator.comparing((Watched w) -> w.state().ordinal())
                        .thenComparing(Watched::due, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
        lastCheck = Instant.now();
        lastError = "";
        if (alert) {
            alertLate();
        }
        // Forget alerts for orders that have aged out of eBay's window.
        if (alerted.keySet().retainAll(fetched.stream().map(EbayApiClient.Shipment::orderId).toList())) {
            save();
        }
    }

    static Watched judge(final EbayApiClient.Shipment s, final LocalDate today, final ZoneId zone) {
        if (s.delivered()) {
            return new Watched(s, State.DELIVERED, null, "delivered " + DAY.format(s.deliveredAt().atZone(zone)));
        }
        final LocalDate slow = s.shippedAt().atZone(zone).toLocalDate().plusDays(SLOW_DAYS);
        final LocalDate est = s.estimatedMax() == null ? null : s.estimatedMax().atZone(zone).toLocalDate();
        final boolean byEstimate = est != null && !est.isAfter(slow);
        final LocalDate due = byEstimate ? est : slow;
        if (!today.isAfter(due)) {
            return new Watched(s, State.ON_THE_WAY, due, "due by " + DAY.format(due));
        }
        return new Watched(s, State.LATE, due, byEstimate
                ? "eBay expected it by %s, not delivered".formatted(DAY.format(due))
                : "%d+ days in transit, not delivered (%s)".formatted(SLOW_DAYS,
                        est == null ? "no eBay estimate" : "eBay's latest estimate " + DAY.format(est)));
    }

    private void alertLate() {
        // Held during the quiet hours set on the Automation page; the next check after they end sends it.
        if (quietHours.quiet(LocalTime.now())) {
            return;
        }
        boolean changed = false;
        for (final Watched w : current) {
            final EbayApiClient.Shipment s = w.shipment();
            if (!w.late() || alerted.containsKey(s.orderId())) {
                continue;
            }
            alerted.put(s.orderId(), Instant.now().toString());
            changed = true;
            try {
                notifications.get().notifyEvent("shipment_late", "eBay", message(w));
            } catch (RuntimeException ex) {
                Log.warnf("ShipmentWatchService: alert failed: %s", ex.getMessage());
            }
        }
        if (changed) {
            save();
        }
    }

    static String message(final Watched w) {
        final EbayApiClient.Shipment s = w.shipment();
        return "eBay package to %s is late (%s): shipped %s, %s. %s".formatted(
                s.buyer(), s.items().isBlank() ? "order " + s.orderId() : s.items(),
                DAY.format(s.shippedAt().atZone(ZoneId.systemDefault())), w.note(),
                s.tracking().isBlank() ? "No tracking number on the order." : "Track: " + s.trackingUrl());
    }

    public List<Watched> current() {
        return current;
    }

    public List<Watched> late() {
        return current.stream().filter(Watched::late).toList();
    }

    public List<Watched> onTheWay() {
        return current.stream().filter(w -> w.state() == State.ON_THE_WAY).toList();
    }

    /** Delivered within the last {@code days} days. */
    public List<Watched> deliveredWithin(final int days) {
        final Instant since = Instant.now().minus(Duration.ofDays(days));
        return current.stream().filter(w -> w.state() == State.DELIVERED && w.shipment().deliveredAt().isAfter(since)).toList();
    }

    public Optional<Instant> lastCheck() {
        return Optional.ofNullable(lastCheck);
    }

    public String lastError() {
        return lastError;
    }

    /** One line for the nightly digest; empty when there is nothing on the way. */
    public String describe() {
        final List<Watched> late = late();
        final int moving = onTheWay().size();
        if (late.isEmpty() && moving == 0) {
            return "";
        }
        final StringBuilder sb = new StringBuilder("eBay packages: %d on the way".formatted(moving + late.size()));
        if (!late.isEmpty()) {
            sb.append(", %d LATE (".formatted(late.size()));
            sb.append(String.join("; ", late.stream().map(w -> "%s, %s".formatted(w.shipment().buyer(), w.note())).toList()));
            sb.append(')');
        }
        return sb.append('.').toString();
    }

    private Path file() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve(STORE);
    }

    private synchronized void save() {
        final Path f = file();
        final Path tmp = f.resolveSibling(STORE + ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), Map.copyOf(alerted));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException ex) {
            Log.warnf("ShipmentWatchService: could not write %s: %s", f, ex.getMessage());
        }
    }

    /** For a list: newest first within each state, late at the top. */
    public static List<Watched> sorted(final List<Watched> in) {
        final List<Watched> out = new ArrayList<>(in);
        out.sort(Comparator.comparing((Watched w) -> w.state().ordinal())
                .thenComparing(w -> w.shipment().shippedAt(), Comparator.reverseOrder()));
        return out;
    }
}
