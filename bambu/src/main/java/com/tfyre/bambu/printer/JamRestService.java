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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Rests a printer that keeps jamming: after so many jams within so many days it is held (see {@link FaultHoldService})
 * and takes no more automatic work until a person releases it. A single jam is often cleared by hand and the print
 * goes on, so nothing else notices that the same printer needed that three days in a row.
 * <p>
 * Off unless switched on, on the Automation page. The settings and the jams counted so far are kept in
 * {@code data/bambu-jam-rest.json}.
 */
@ApplicationScoped
public class JamRestService {

    private static final String STORE_FILENAME = "bambu-jam-rest.json";
    static final int DEFAULT_JAMS = 3;
    public static final int MIN_JAMS = 2;
    public static final int MAX_JAMS = 10;
    static final int DEFAULT_DAYS = 3;
    public static final int MAX_DAYS = 30;
    /**
     * A jam reported this soon after one began is the same jam: a retry that didn't help, or the next message of the
     * same trouble (failed to extrude, then failed to pull the filament out).
     */
    static final Duration SAME_JAM = Duration.ofMinutes(30);
    /** However long a jam has lasted, one reported this soon after it cleared is that jam still. */
    static final Duration STILL_JAMMED = Duration.ofMinutes(5);

    /**
     * @param began when it was first reported
     * @param last  when it was last seen
     */
    private record Jam(Instant began, Instant last) {

        boolean isSame(final Instant now) {
            return began.isAfter(now.minus(SAME_JAM)) || last.isAfter(now.minus(STILL_JAMMED));
        }
    }

    /**
     * @param enabled null = off
     * @param jams    how many jams make a printer rest; null = {@link #DEFAULT_JAMS}
     * @param days    how far back they count; null = {@link #DEFAULT_DAYS}
     * @param seen    when each printer jammed (ISO instants), oldest first
     */
    record Settings(Boolean enabled, Integer jams, Integer days, Map<String, List<String>> seen) {

        Settings {
            enabled = enabled != null && enabled;
            jams = jams == null ? DEFAULT_JAMS : Math.clamp(jams, MIN_JAMS, MAX_JAMS);
            days = days == null ? DEFAULT_DAYS : Math.clamp(days, 1, MAX_DAYS);
            seen = seen == null ? Map.of() : Map.copyOf(seen);
        }
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    BambuPrinters printers;
    @Inject
    FaultHoldService holds;
    @Inject
    NotificationService notifications;

    private volatile Settings settings = new Settings(null, null, null, null);
    /** Each printer's latest jam, counted or not. */
    private final Map<String, Jam> latest = new ConcurrentHashMap<>();
    /** Printers heard from since the app started. */
    private final java.util.Set<String> heard = ConcurrentHashMap.newKeySet();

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
            final Settings loaded = JsonStore.read(mapper, path, Settings.class).value();
            if (loaded != null) {
                settings = loaded;
            }
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "JamRestService: cannot load %s, staying off: %s", path, ex.getMessage());
        }
    }

    private void save() {
        try {
            JsonStore.write(mapper, getPath(), settings);
        } catch (IOException ex) {
            Log.errorf(ex, "JamRestService: cannot save %s: %s", getPath(), ex.getMessage());
        }
    }

    public boolean isEnabled() {
        return settings.enabled();
    }

    public int getJams() {
        return settings.jams();
    }

    public int getDays() {
        return settings.days();
    }

    /** Switching it off forgets the jams counted so far, so switching it on again starts from none. */
    public synchronized void set(final boolean enabled, final int jams, final int days) {
        settings = new Settings(enabled, jams, days, enabled ? settings.seen() : null);
        save();
        Log.infof("JamRestService: resting a printer that keeps jamming: %s", describe());
    }

    /** "3 jams in 3 days" / "off". */
    public String describe() {
        return isEnabled() ? "%d jams in %s".formatted(getJams(), formatDays(getDays())) : "off";
    }

    private static String formatDays(final int days) {
        return days == 1 ? "1 day" : days + " days";
    }

    @Scheduled(every = "10s", delayed = "20s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void watch() {
        check(Instant.now());
    }

    synchronized void check(final Instant now) {
        for (final BambuPrinters.PrinterDetail detail : printers.getPrintersDetail()) {
            final BambuPrinter printer = detail.printer();
            if (!printer.hasReportedState()) {
                continue;
            }
            final String name = detail.name();
            final boolean first = heard.add(name);
            final int error = printer.getPrintError();
            if (!HmsCodes.isJam(error)) {
                continue;
            }
            final Jam before = latest.get(name);
            final boolean same = before != null && before.isSame(now);
            latest.put(name, new Jam(same ? before.began() : now, now));
            // One already there when the app starts may have been counted before it stopped
            if (first || same || !isEnabled() || holds.isHeld(name)) {
                continue;
            }
            count(name, HmsCodes.describeError(printer.getModel(), error), now);
        }
    }

    private void count(final String name, final String error, final Instant now) {
        final Instant from = now.minus(Duration.ofDays(getDays()));
        final List<String> jams = new ArrayList<>(settings.seen().getOrDefault(name, List.of()).stream()
                .filter(at -> Instant.parse(at).isAfter(from)).toList());
        jams.add(now.toString());
        final Map<String, List<String>> seen = new TreeMap<>(settings.seen());
        final boolean rest = jams.size() >= getJams();
        if (rest) {
            // Released means it's fixed: the next jam is the first one again
            seen.remove(name);
        } else {
            seen.put(name, List.copyOf(jams));
        }
        settings = new Settings(isEnabled(), getJams(), getDays(), seen);
        save();
        Log.infof("JamRestService: %s jammed, %d of %d in %s: %s", name, jams.size(), getJams(), formatDays(getDays()), error);
        if (!rest) {
            return;
        }
        final String reason = "jammed %d times in %s".formatted(jams.size(), formatDays(getDays()));
        holds.holdForJams(name, reason);
        notifications.notifyEvent("jam_rest", name,
                ("%s is resting: it %s. The latest: %s\nIt takes no order jobs or queued prints until you put it back to work. "
                        + "A print already on it can still be finished.\nOnce it's fixed, press Release hold on it.")
                        .formatted(name, reason, error));
    }
}
