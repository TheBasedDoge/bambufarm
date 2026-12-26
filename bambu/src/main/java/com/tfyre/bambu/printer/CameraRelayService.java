package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.printer.MediamtxRelayClient.Live;
import com.tfyre.bambu.printer.MediamtxRelayClient.Path;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Keeps the camera relay (mediamtx) in step with the printers in the app, so nobody has to edit {@code printers.list}
 * and run a script after adding an X1 or H2 printer or changing its address or access code.
 * <p>
 * It only talks to the relay's control API, the one {@link CameraWatchdogService} already uses. The app has no say over
 * Docker, and the relay's files stay as they are. What is set through the API is gone when the relay restarts, and the
 * relay then has whatever {@code printers.env} says, maybe an old access code. So this looks every {@value #EVERY} and
 * puts things right again.
 * <p>
 * A camera that gives a picture is never touched. Left alone too: a path that pulls from anywhere but a printer's own
 * camera, and one that another program publishes to (the older setup with an ffmpeg container per printer).
 */
@ApplicationScoped
public class CameraRelayService {

    static final String EVERY = "20s";
    /** A fresh connection needs a few seconds; only after this is a missing picture a reason to look at the certificate. */
    static final Duration SETTLE = Duration.ofSeconds(30);
    static final int PORT = 322;
    private static final Pattern PRINTER_SOURCE = Pattern.compile("rtsps://[^/@]*@[^/@]+:" + PORT + "/streaming/live/1");
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.-]+");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]+");
    private static final String STORE_FILENAME = "bambu-camera-relay.json";

    /** How a printer's camera is doing in the relay, in words for the Printers page. */
    public record Status(boolean good, String text) {
    }

    /** The names this app has put in the relay, so it can take out the ones that are no longer in the app. */
    record Store(Set<String> paths) {
    }

    enum Action {
        /** It has a picture, or the last change needs a moment. */
        NOTHING,
        /** Somebody set this one up differently on purpose. */
        LEAVE,
        /** The relay doesn't have it, or has another address or access code. */
        SET,
        /** Everything matches and there is still no picture: the printer may have a new certificate. */
        CHECK_CERTIFICATE
    }

    @Inject
    BambuConfig config;
    @Inject
    BambuPrinters printers;
    @Inject
    MediamtxRelayClient relay;
    @Inject
    ObjectMapper mapper;

    private final Map<String, Status> status = new ConcurrentHashMap<>();
    /** When a path was last changed here, or first seen without a picture. */
    private final Map<String, Instant> waitingSince = new ConcurrentHashMap<>();
    private final Set<String> ours = new TreeSet<>();
    private String relayProblem = "";

    /** Whether X1 and H2 cameras get into the relay by themselves. */
    public boolean isOn() {
        return config.mediamtxSync() && relay.isConfigured();
    }

    public Optional<Status> status(final String printerId) {
        return Optional.ofNullable(status.get(printerId));
    }

    private java.nio.file.Path file() {
        return java.nio.file.Path.of(config.maintenanceFile()).toAbsolutePath().resolveSibling(STORE_FILENAME);
    }

    @PostConstruct
    void load() {
        if (!JsonStore.exists(file())) {
            return;
        }
        try {
            final Store loaded = JsonStore.read(mapper, file(), Store.class).value();
            if (loaded != null && loaded.paths() != null) {
                ours.addAll(loaded.paths());
            }
        } catch (IOException | RuntimeException ex) {
            Log.errorf("Camera relay: cannot read %s: %s", file(), ex.getMessage());
        }
    }

    @Scheduled(every = EVERY, delayed = "5s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        if (!isOn()) {
            return;
        }
        final List<BambuPrinters.PrinterDetail> wanted = printers.getPrintersDetail().stream()
                .filter(p -> p.config().stream().liveView() && p.config().stream().enabled()).toList();
        try {
            for (final BambuPrinters.PrinterDetail p : wanted) {
                sync(p.id(), p.name(), p.config());
            }
            removeOld(new TreeSet<>(wanted.stream().map(BambuPrinters.PrinterDetail::id).toList()));
            relayProblem = "";
        } catch (IOException ex) {
            final String problem = ex instanceof ConnectException ? "nothing answers at its control address"
                    : ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            if (!problem.equals(relayProblem)) {
                Log.warnf("Camera relay: it can't be brought up to date: %s", problem);
            }
            relayProblem = problem;
            wanted.forEach(p -> status.put(p.id(), new Status(false, "The camera relay can't be brought up to date: " + problem + ".")));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void sync(final String id, final String name, final BambuConfig.Printer printer) throws IOException, InterruptedException {
        if (!HOST.matcher(printer.ip()).matches() || !NAME.matcher(id).matches()) {
            status.put(id, new Status(false, "The relay can't use this printer's %s.".formatted(NAME.matcher(id).matches() ? "IP address" : "ID")));
            return;
        }
        final String source = source(printer.username(), printer.accessCode(), printer.ip());
        final Optional<Path> has = relay.path(id);
        final Optional<Live> live = relay.live(id);
        final Instant now = Instant.now();
        final Action action = decide(source, has, live, waitingSince.get(id), now);
        switch (action) {
            case NOTHING -> {
                if (live.filter(Live::ready).isPresent()) {
                    waitingSince.remove(id);
                    own(id);
                    status.put(id, new Status(true, "camera connected"));
                } else {
                    waitingSince.putIfAbsent(id, now);
                    if (has.filter(Path::onDemand).isPresent()) {
                        status.put(id, new Status(true, "camera connects when someone watches"));
                    }
                }
            }
            case LEAVE -> status.put(id, new Status(live.filter(Live::ready).isPresent(), "camera set up in the relay by hand"));
            case SET, CHECK_CERTIFICATE -> {
                final String fingerprint;
                try {
                    fingerprint = CameraCertificate.fingerprint(printer.ip(), PORT);
                } catch (IOException | GeneralSecurityException ex) {
                    Log.debugf("Camera relay: %s: no certificate from its camera: %s", name, ex.getMessage());
                    status.put(id, new Status(false, "Its camera doesn't answer. Is the printer on, with LAN Mode Liveview turned on?"));
                    waitingSince.put(id, now);
                    return;
                }
                if (action == Action.CHECK_CERTIFICATE && has.orElseThrow().fingerprint().equalsIgnoreCase(fingerprint)) {
                    status.put(id, new Status(false, "Its camera answers but gives no picture. Check the access code, and that LAN Mode Liveview is on."));
                    waitingSince.put(id, now);
                    return;
                }
                relay.put(id, new Path(source, fingerprint, false));
                own(id);
                waitingSince.put(id, now);
                status.put(id, new Status(true, "camera connecting"));
                Log.infof("Camera relay: %s: %s", name, has.isEmpty() ? "added its camera"
                        : action == Action.SET ? "changed its camera's address or access code" : "its camera has a new certificate, now using that");
            }
        }
    }

    static String source(final String user, final String code, final String ip) {
        return "rtsps://%s:%s@%s:%d/streaming/live/1".formatted(encode(user), encode(code), ip, PORT);
    }

    private static String encode(final String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static Action decide(final String source, final Optional<Path> has, final Optional<Live> live, final Instant waitingSince, final Instant now) {
        final boolean ready = live.filter(Live::ready).isPresent();
        if (has.isEmpty() && ready || has.isPresent() && !PRINTER_SOURCE.matcher(has.get().source()).matches()) {
            return Action.LEAVE;
        }
        final boolean settling = waitingSince != null && Duration.between(waitingSince, now).compareTo(SETTLE) < 0;
        if (has.isEmpty() || !has.get().source().equals(source)) {
            // Straight away the first time; a printer that didn't answer then gets a pause between tries
            return settling ? Action.NOTHING : Action.SET;
        }
        return ready || has.get().onDemand() || waitingSince == null || settling ? Action.NOTHING : Action.CHECK_CERTIFICATE;
    }

    /** Also takes a printer out again that an old {@code printers.env} brings back when the relay restarts. */
    private void removeOld(final Set<String> wanted) throws IOException, InterruptedException {
        status.keySet().retainAll(wanted);
        for (final String id : List.copyOf(ours)) {
            if (wanted.contains(id)) {
                continue;
            }
            waitingSince.remove(id);
            if (relay.path(id).filter(p -> PRINTER_SOURCE.matcher(p.source()).matches()).isPresent()) {
                relay.remove(id);
                Log.infof("Camera relay: took out %s, which no longer uses it", id);
            }
        }
    }

    private void own(final String id) {
        if (!ours.add(id)) {
            return;
        }
        try {
            JsonStore.write(mapper, file(), new Store(ours));
        } catch (IOException ex) {
            Log.errorf("Camera relay: cannot save %s: %s", file(), ex.getMessage());
        }
    }
}
