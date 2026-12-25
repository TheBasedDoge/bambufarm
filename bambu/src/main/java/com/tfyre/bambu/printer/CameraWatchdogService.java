package com.tfyre.bambu.printer;

import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps the cameras that come through the mediamtx relay (the H2D) giving pictures.
 * <p>
 * On 2026-12-13 the H2D's picture froze inside a connection that stayed open: the relay showed the stream online,
 * every snapshot timed out, and nothing noticed until an order needed a bed check at 20:28 - the last saved H2D
 * frame before that was five days old. Restarting the whole stack fixed it at 22:53, because a restarted relay
 * opens a fresh connection to the printer.
 * <p>
 * Every 5 minutes, per relayed camera on a connected printer:
 * <ul>
 * <li>if nothing has asked it for a frame for {@link #IDLE_PROBE}, take one - so a freeze shows up while the
 * printer is idle, not when an order arrives;</li>
 * <li>after {@link #FAILURES_TO_ACT} failed grabs in a row (by anyone: AI checks, bed checks, this probe),
 * reconnect the relay's path ({@link MediamtxRelayClient}) and try again;</li>
 * <li>if that doesn't bring a picture back (or the relay API isn't configured), send {@code camera_down} once,
 * until a frame comes through again.</li>
 * </ul>
 * Reconnects are spaced at least {@link #RECONNECT_GAP} apart, so a camera that is simply switched off isn't
 * kicked every five minutes.
 */
@ApplicationScoped
public class CameraWatchdogService {

    static final int FAILURES_TO_ACT = 2;
    static final Duration IDLE_PROBE = Duration.ofMinutes(15);
    static final Duration RECONNECT_GAP = Duration.ofMinutes(30);
    static final Duration RECONNECT_SETTLE = Duration.ofSeconds(15);
    /** Telemetry older than this = the printer itself is off or unreachable; its camera is not ours to fix. */
    static final Duration PRINTER_STALE = Duration.ofMinutes(3);

    @Inject
    BambuPrinters printers;
    @Inject
    RtspSnapshotService snapshots;
    @Inject
    MediamtxRelayClient relay;
    @Inject
    NotificationService notifications;

    private final Map<String, Instant> lastReconnect = new ConcurrentHashMap<>();
    private final Map<String, Boolean> alerted = new ConcurrentHashMap<>();

    /** What the watchdog should do now for one camera, given its grab history. */
    enum Action {
        NOTHING, PROBE, RECONNECT, ALERT_ONLY
    }

    static Action decide(final Optional<RtspSnapshotService.Health> h, final Instant now, final Instant lastReconnect,
            final boolean canReconnect) {
        if (h.isEmpty() || Duration.between(h.get().lastAttempt(), now).compareTo(IDLE_PROBE) >= 0) {
            return Action.PROBE;
        }
        if (h.get().failures() < FAILURES_TO_ACT) {
            return Action.NOTHING;
        }
        if (canReconnect && (lastReconnect == null || Duration.between(lastReconnect, now).compareTo(RECONNECT_GAP) >= 0)) {
            return Action.RECONNECT;
        }
        return Action.ALERT_ONLY;
    }

    @Scheduled(every = "5m", delayed = "3m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        for (final BambuPrinters.PrinterDetail pd : printers.getPrintersDetail()) {
            try {
                check(pd);
            } catch (RuntimeException ex) {
                Log.warnf(ex, "CameraWatchdogService: %s: check failed: %s", pd.name(), ex.getMessage());
            }
        }
    }

    private void check(final BambuPrinters.PrinterDetail pd) {
        if (!snapshots.viaRelay(pd.config()) || !connected(pd)) {
            return;
        }
        Action action = decide(snapshots.health(pd.id()), Instant.now(), lastReconnect.get(pd.id()), relay.isConfigured());
        if (action == Action.PROBE) {
            snapshots.grabFrame(pd.id(), pd.name(), pd.config());
            action = decide(snapshots.health(pd.id()), Instant.now(), lastReconnect.get(pd.id()), relay.isConfigured());
            if (action == Action.PROBE) {
                action = Action.NOTHING;
            }
        }
        final Optional<RtspSnapshotService.Health> h = snapshots.health(pd.id());
        if (h.isPresent() && h.get().failures() == 0) {
            if (alerted.remove(pd.id()) != null) {
                Log.infof("CameraWatchdogService: %s: camera is giving pictures again", pd.name());
            }
            return;
        }
        switch (action) {
            case RECONNECT -> reconnect(pd, h.orElseThrow());
            case ALERT_ONLY -> alert(pd, h.orElseThrow(), relay.isConfigured()
                    ? "the relay was already reconnected at %s and it didn't help".formatted(clock(lastReconnect.get(pd.id())))
                    : "set bambu.mediamtx-api-url so the farm can reconnect the relay itself");
            default -> {
            }
        }
    }

    private void reconnect(final BambuPrinters.PrinterDetail pd, final RtspSnapshotService.Health h) {
        lastReconnect.put(pd.id(), Instant.now());
        Log.warnf("CameraWatchdogService: %s: no picture from the relay (%d failed grabs since %s) - reconnecting relay path %s",
                pd.name(), h.failures(), clock(h.firstFailure()), pd.id());
        final Optional<String> error = relay.reconnect(pd.id());
        if (error.isPresent()) {
            alert(pd, h, "reconnecting the relay failed: " + error.get());
            return;
        }
        try {
            Thread.sleep(RECONNECT_SETTLE.toMillis());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return;
        }
        snapshots.invalidate(pd.id());
        if (snapshots.grabFrame(pd.id(), pd.name(), pd.config()).isPresent()) {
            Log.warnf("CameraWatchdogService: %s: camera RECOVERED after reconnecting the relay (it had given no picture since %s)",
                    pd.name(), clock(h.firstFailure()));
            alerted.remove(pd.id());
        } else {
            alert(pd, h, "the relay was reconnected and there is still no picture - the printer's camera itself may "
                    + "have stopped (power-cycling the printer restarts it)");
        }
    }

    private void alert(final BambuPrinters.PrinterDetail pd, final RtspSnapshotService.Health h, final String detail) {
        if (alerted.putIfAbsent(pd.id(), Boolean.TRUE) != null) {
            return;
        }
        notifications.notifyEvent("camera_down", pd.name(), ("%s's camera has given no picture since %s (%d failed tries): "
                + "%s. Bed checks can't run on it, so it takes no automatic work until the camera is back. "
                + "Restarting the relay also reconnects it: docker compose restart mediamtx")
                .formatted(pd.name(), clock(h.firstFailure()), h.failures(), detail));
    }

    private static boolean connected(final BambuPrinters.PrinterDetail pd) {
        return pd.isRunning() && pd.printer().getStatus()
                .map(s -> s.lastUpdated().toInstant().isAfter(Instant.now().minus(PRINTER_STALE))).orElse(false);
    }

    private static String clock(final Instant at) {
        return at == null ? "?" : DateTimeFormatter.ofPattern("EEE h:mm a").format(at.atZone(ZoneId.systemDefault()));
    }
}
