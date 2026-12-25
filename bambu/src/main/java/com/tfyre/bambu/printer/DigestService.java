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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Daily farm digest, sent to the configured notification channels (Discord/ntfy/MQTT).
 * <p>
 * Two ways to schedule it. The one you can reach from the app: a time of day on the Notification Settings
 * page, persisted in {@code bambu-digest.json} and checked once a minute. The original: a cron expression in
 * config, {@code bambu.digest-cron=0 0 7 * * ?}. Before 2026-09-16 only the cron existed, and the "Daily
 * Digest" checkbox on the settings page - which only controls suppression - read as if it were the switch; the
 * digest sat "enabled" for weeks and never fired once.
 * <p>
 * Contents are built around the thing the numbers say costs the most: finished parts sitting on beds. In 24
 * days of history the median gap between a print ending and the next one starting on that printer was 7.6
 * hours, so "which beds need clearing, and what is waiting for them" leads; the last-24h tallies follow.
 */
@ApplicationScoped
public class DigestService {

    private static final String STORE_FILENAME = "bambu-digest.json";

    @Inject
    ObjectMapper mapper;
    @Inject
    BambuConfig config;
    @Inject
    PrintHistoryService historyService;
    @Inject
    PrintQueueService queueService;
    @Inject
    DispatchQueueService dispatchQueue;
    @Inject
    BambuPrinters printers;
    @Inject
    EtsyOrderPollingService etsyPolling;
    @Inject
    EbayOrderPollingService ebayPolling;
    @Inject
    NotificationService notificationService;
    @Inject
    FaultHoldService faultHold;
    @Inject
    ShipmentWatchService shipments;
    @Inject
    com.tfyre.bambu.mcp.FarmTools farmTools;

    private final Map<String, String> settings = new ConcurrentHashMap<>();
    /** The local date the time-of-day schedule last fired, so a minute-long window can't send twice. */
    private LocalDate lastSent;

    private Path getPath() {
        final Path parent = Path.of(config.maintenanceFile()).getParent();
        return parent != null ? parent.resolve(STORE_FILENAME) : Path.of(STORE_FILENAME);
    }

    @PostConstruct
    void load() {
        final Path path = getPath();
        if (Files.exists(path)) {
            try {
                settings.putAll(mapper.readValue(path.toFile(), new TypeReference<Map<String, String>>() {
                }));
            } catch (IOException ex) {
                Log.errorf(ex, "DigestService: cannot load %s: %s", path, ex.getMessage());
            }
        }
        Log.infof("DigestService: daily digest %s", getTime().map(t -> "at " + t + " (from " + STORE_FILENAME + ")")
                .orElse("has no time set - set one on the Notification Settings page"
                        + (config.digestCron().filter(c -> !"off".equalsIgnoreCase(c)).isPresent() ? "; cron schedule is active" : "")));
    }

    private void save() {
        try {
            JsonStore.write(mapper, getPath(), settings);
        } catch (IOException ex) {
            Log.errorf(ex, "DigestService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    /** Local time of day the digest goes out, if one is set. */
    public Optional<LocalTime> getTime() {
        final String t = settings.get("time");
        if (t == null || t.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LocalTime.parse(t));
        } catch (DateTimeParseException ex) {
            return Optional.empty();
        }
    }

    /** {@code null} clears the schedule. */
    public void setTime(final LocalTime time) {
        if (time == null) {
            settings.remove("time");
        } else {
            settings.put("time", time.withSecond(0).withNano(0).toString());
        }
        lastSent = null;
        save();
        Log.infof("DigestService: daily digest %s", time == null ? "time cleared" : "scheduled for " + settings.get("time"));
    }

    @Scheduled(every = "1m", identity = "digest-time-of-day")
    void tick() {
        final Optional<LocalTime> at = getTime();
        if (at.isEmpty()) {
            return;
        }
        final LocalTime now = LocalTime.now().withSecond(0).withNano(0);
        final LocalDate today = LocalDate.now();
        if (now.equals(at.get()) && !today.equals(lastSent)) {
            lastSent = today;
            sendDigest();
        }
    }

    @Scheduled(cron = "${bambu.digest-cron:off}", identity = "digest-cron")
    void sendDigest() {
        notificationService.notifyEvent("digest", "farm", buildDigest());
    }

    /** The "Send now" button: same text, bypasses the schedule (but not the event filter). */
    public String sendNow() {
        final String text = buildDigest();
        notificationService.notifyEvent("digest", "farm", text);
        return text;
    }

    String buildDigest() {
        final OffsetDateTime since = OffsetDateTime.now().minusHours(24);
        final List<PrintHistoryService.PrintJob> recent = historyService.getJobs().stream()
                .filter(j -> j.ended() != null && j.ended().isAfter(since))
                .toList();
        final long finished = recent.stream().filter(j -> "Finished".equals(j.result())).count();
        final long failed = recent.size() - finished;
        final double grams = recent.stream().mapToDouble(PrintHistoryService.PrintJob::grams).sum();
        final int openOrders = etsyPolling.getReceipts().size() + ebayPolling.getOrders().size();
        final int queued = printers.getPrintersDetail().stream().mapToInt(d -> queueService.size(d.name())).sum();
        final int pooled = dispatchQueue.size();
        final int parked = dispatchQueue.parkedCount();
        final List<String> errored = printers.getPrinters().stream()
                .filter(p -> p.getPrintError() != 0).map(BambuPrinter::getName).sorted().toList();
        // No "finished parts waiting on beds" line any more (removed 2026-10-12). It was read from FINISH, which a
        // printer stays in until its next print starts - clearing the bed by hand doesn't change it - so after the
        // beds had been cleared the digest still listed every printer.
        final long printing = printers.getPrinters().stream().filter(p -> p.getGCodeState().isPrinting()).count();

        final StringBuilder sb = new StringBuilder("Farm digest. ");
        final List<String> attention = attention();
        if (!attention.isEmpty()) {
            sb.append("Needs attention: ").append(String.join(" · ", attention)).append(". ");
        }
        if (pooled > 0 || parked > 0) {
            sb.append("%d order job(s) waiting in the dispatch pool%s. ".formatted(pooled,
                    parked > 0 ? " (%d parked after repeated failures)".formatted(parked) : ""));
        }
        sb.append("Now: %d printing, %d open order(s), %d job(s) in printer queues%s. "
                .formatted(printing, openOrders, queued,
                        errored.isEmpty() ? "" : ", errors on " + String.join(", ", errored)));
        sb.append("Last 24h: %d finished, %d failed/stopped, %.0f g filament."
                .formatted(finished, failed, grams));
        // A hold nobody remembers keeps a printer idle for days (the H2D, Nov 13-22).
        final String held = faultHold.describeAll();
        if (!held.isEmpty()) {
            sb.append(" Held (no automatic work until released): ").append(held).append('.');
        }
        final String shipping = shipments.describe();
        if (!shipping.isEmpty()) {
            sb.append(' ').append(shipping);
        }
        return sb.toString();
    }


    /** A job this much slower than its file's usual time gets named. */
    static final double SLOW_FACTOR = 1.5;
    /** ...and at least this much slower, so a 20-minute part running 31 minutes stays quiet. */
    static final Duration SLOW_MIN_EXTRA = Duration.ofMinutes(45);
    /** Errors further apart than this count as separate occasions (one AMS retry cycle logs several). */
    static final Duration OCCASION_GAP = Duration.ofHours(1);
    static final Duration ERROR_WINDOW = Duration.ofHours(48);
    static final Duration LONG_HOLD = Duration.ofHours(24);
    static final long CERT_WARN_DAYS = 21;

    /**
     * Things worth a look that no single alert says. Each is a fixed rule over the app's own records - no model:
     * a digest is read and trusted as written, so every line in it has to be a fact.
     * <p>
     * Found by hand in the 2026-12-08 health check, none of which the digest mentioned: P1P took 16h for a 5h
     * adapter (paused at layer 0 on an extrusion error for hours), P1S-2 failed feeding from AMS A on two days
     * running before a job failed, P1S-3 had been held for 5 days, and the certificate had 13 days left.
     */
    List<String> attention() {
        final List<String> out = new ArrayList<>();
        final OffsetDateTime now = OffsetDateTime.now();
        out.addAll(slowJobs(historyService.getJobs(), now.minusHours(24)));
        out.addAll(repeatedErrors(notificationService.getLog(), now.minus(ERROR_WINDOW)));
        faultHold.all().forEach(e -> longHold(e.getKey(), e.getValue(), now.toInstant()).ifPresent(out::add));
        try {
            farmTools.tlsDaysLeft().filter(d -> d < CERT_WARN_DAYS).ifPresent(d -> out.add(d < 0
                    ? "the TLS certificate has EXPIRED"
                    : "the TLS certificate expires in %d day%s".formatted(d, d == 1 ? "" : "s")));
        } catch (RuntimeException ex) {
            Log.debugf("DigestService: certificate check failed: %s", ex.getMessage());
        }
        return out;
    }

    /**
     * Jobs that finished since {@code since} taking far longer than earlier finished runs of the same file (median
     * of at least two). A long run with a normal result usually means it sat paused - an error at the start, a
     * feed problem - which is often the first sign of a clog.
     */
    static List<String> slowJobs(final List<PrintHistoryService.PrintJob> jobs, final OffsetDateTime since) {
        final List<String> out = new ArrayList<>();
        final List<PrintHistoryService.PrintJob> sorted = jobs.stream()
                .filter(j -> j.ended() != null && j.file() != null && !j.file().isBlank())
                .sorted(java.util.Comparator.comparing(PrintHistoryService.PrintJob::ended))
                .toList();
        for (int i = 0; i < sorted.size(); i++) {
            final PrintHistoryService.PrintJob j = sorted.get(i);
            if (!j.ended().isAfter(since) || !"Finished".equals(j.result())) {
                continue;
            }
            final String file = baseName(j.file());
            final long[] before = sorted.subList(0, i).stream()
                    .filter(p -> "Finished".equals(p.result()) && baseName(p.file()).equals(file))
                    .mapToLong(PrintHistoryService.PrintJob::durationSeconds)
                    .sorted().toArray();
            if (before.length < 2) {
                continue;
            }
            final long usual = before.length % 2 == 1 ? before[before.length / 2]
                    : (before[before.length / 2 - 1] + before[before.length / 2]) / 2;
            if (j.durationSeconds() >= usual * SLOW_FACTOR && j.durationSeconds() - usual >= SLOW_MIN_EXTRA.toSeconds()) {
                out.add("%s took %s for %s (usually %s) - check whether it sat paused".formatted(j.printer(),
                        hm(j.durationSeconds()), stem(file), hm(usual)));
            }
        }
        return out;
    }

    private static final java.util.regex.Pattern ERROR_CODE = java.util.regex.Pattern.compile("\\[(\\p{XDigit}{4}-\\p{XDigit}{4})\\]");

    /**
     * Printers that hit printer errors on two or more separate occasions in the window. One error is noise; the
     * same printer erroring again a day later is a part wearing out (P1S-2's AMS feed, Dec 6 and 7). Running out
     * of filament is routine and not counted.
     */
    static List<String> repeatedErrors(final List<NotificationService.LogEntry> log, final OffsetDateTime since) {
        final Map<String, List<OffsetDateTime>> times = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Map<String, Map<String, Integer>> codes = new java.util.HashMap<>();
        for (final NotificationService.LogEntry e : log) {
            if (!"error".equals(e.event()) || e.printer() == null || e.printer().isBlank()
                    || e.message() == null || e.message().toLowerCase(java.util.Locale.ROOT).contains("ran out")) {
                continue;
            }
            final OffsetDateTime at;
            try {
                at = OffsetDateTime.parse(e.timestamp());
            } catch (RuntimeException ex) {
                continue;
            }
            if (!at.isAfter(since)) {
                continue;
            }
            times.computeIfAbsent(e.printer(), k -> new ArrayList<>()).add(at);
            final java.util.regex.Matcher m = ERROR_CODE.matcher(e.message());
            if (m.find()) {
                codes.computeIfAbsent(e.printer(), k -> new java.util.TreeMap<>()).merge(m.group(1), 1, Integer::sum);
            }
        }
        final List<String> out = new ArrayList<>();
        times.forEach((printer, at) -> {
            final List<OffsetDateTime> t = at.stream().sorted().toList();
            int occasions = 1;
            for (int i = 1; i < t.size(); i++) {
                if (Duration.between(t.get(i - 1), t.get(i)).compareTo(OCCASION_GAP) > 0) {
                    occasions++;
                }
            }
            if (occasions >= 2) {
                final String list = codes.getOrDefault(printer, Map.of()).entrySet().stream()
                        .map(c -> c.getValue() > 1 ? c.getKey() + " ×" + c.getValue() : c.getKey())
                        .collect(java.util.stream.Collectors.joining(", "));
                out.add("%s had printer errors on %d separate occasions in %dh%s".formatted(printer, occasions,
                        ERROR_WINDOW.toHours(), list.isEmpty() ? "" : " (" + list + ")"));
            }
        });
        return out;
    }

    /** "P1S-3 has been held 5 days (clog)" once a hold is a day old - a hold nobody remembers idles a printer. */
    static Optional<String> longHold(final String printer, final FaultHoldService.Hold hold, final java.time.Instant now) {
        try {
            final Duration d = Duration.between(java.time.Instant.parse(hold.since()), now);
            if (d.compareTo(LONG_HOLD) < 0) {
                return Optional.empty();
            }
            final long days = d.toDays();
            return Optional.of("%s has been held %d day%s (%s)".formatted(printer, days, days == 1 ? "" : "s",
                    hold.shortReason()));
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    private static String baseName(final String path) {
        return path == null ? "" : path.substring(path.lastIndexOf('/') + 1);
    }

    private static String stem(final String file) {
        return file.replaceFirst("(\\.gcode)?\\.3mf$", "").replaceFirst("\\.gcode$", "");
    }

    private static String hm(final long seconds) {
        final long h = seconds / 3600;
        final long m = seconds % 3600 / 60;
        return h > 0 ? "%dh %dm".formatted(h, m) : "%dm".formatted(m);
    }
}
