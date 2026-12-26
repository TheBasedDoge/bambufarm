package com.tfyre.bambu.printer;

import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.eclipse.microprofile.context.ManagedExecutor;

/**
 * Watches the first minutes of every print on a P1 and says so when nothing is landing on the plate - a clogged nozzle,
 * or filament that never arrived. The 5-minute failure check can't see that (nothing looks wrong with an empty plate) and
 * the "is there a part" question only starts at layer 40, so on 2026-12-21 a clogged P1S-3 ran unnoticed by the app.
 * <p>
 * Pictures are taken every 20 s from the start of layer 1 and compared by {@link PlateGrowth}. A verdict of "bare" takes
 * twelve minutes and three readings in a row; a plate that can't be read gives no verdict. It alerts and does not pause.
 * <p>
 * It is a hint, and says so. On 2026-12-22 it called a good print on P1S-3 clogged: thin parts at the back of the plate,
 * already there in the pictures it compares with. They were found nine seconds after the verdict, then at nine minutes
 * - plastic only gets easier to see as the layers build up, a clogged plate stays at nothing - hence twelve. What it
 * still can't see is a part printed where the head stood in every one of the first pictures.
 * <p>
 * No model is involved, so it runs with AI checks switched off or never set up. Its switch and limits are on the AI
 * checks page and kept in {@link BedDiffService}.
 */
@ApplicationScoped
public class PlateWatchService {

    /** The limits as they start out: real prints showed 735 pixels and up, the clogged one at most 201. */
    public static final int PLASTIC = 600;
    public static final int PLASTIC_MIN = 100;
    public static final int PLASTIC_MAX = 5000;
    /** In percent. */
    public static final int READABLE = 25;
    public static final int READABLE_MIN = 5;
    public static final int READABLE_MAX = 90;

    /** Pictures of the plate as the layer starts, spread out so the head is somewhere else in each. */
    private static final int EARLY = 6;
    private static final Duration EARLY_GAP = Duration.ofSeconds(40);
    private static final Duration GAP = Duration.ofSeconds(20);
    private static final Duration FIRST_READING = Duration.ofMinutes(6);
    private static final Duration READING_GAP = Duration.ofMinutes(1);
    private static final Duration VERDICT = Duration.ofMinutes(12);
    private static final Duration GIVE_UP = Duration.ofMinutes(17);
    private static final int IN_A_ROW = 3;
    /** Past this layer the plate has dropped too far to be compared with the start. */
    private static final int LAST_LAYER = 15;
    /** Heating and levelling can take a while. */
    private static final Duration WAIT_FOR_LAYER = Duration.ofMinutes(45);
    /** Prints whose pictures are kept, to tune the limits against. */
    private static final int KEEP = 40;

    enum Verdict {
        PRINTED, BARE, CANNOT_TELL
    }

    @Inject
    BambuConfig config;
    @Inject
    BambuPrinters printers;
    @Inject
    PrintAiService ai;
    @Inject
    BedDiffService settings;
    @Inject
    PrintHistoryService history;
    @Inject
    NotificationService notifications;
    @Inject
    OrderEventService events;
    @Inject
    ManagedExecutor executor;

    private final PlateGrowth growth = new PlateGrowth();
    /** The print each printer's watch belongs to, by its start time. */
    private final Map<String, Instant> watched = new ConcurrentHashMap<>();

    @Scheduled(every = "15s", delayed = "30s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        for (final BambuPrinter p : printers.getPrinters()) {
            // Only where the plate has been mapped: the other cameras look at it from elsewhere.
            if (p.getModel() != BambuConst.PrinterModel.P1S && p.getModel() != BambuConst.PrinterModel.P1P) {
                continue;
            }
            final String name = p.getName();
            if (history.running(name).isEmpty()) {
                ai.dropPlateWatch(name);
            }
            if (!settings.isPlateWatch()) {
                continue;
            }
            history.running(name).map(j -> j.started().toInstant()).ifPresent(started -> {
                if (!started.equals(watched.put(name, started))
                        && Duration.between(started, Instant.now()).compareTo(Duration.ofMinutes(5)) < 0) {
                    executor.submit(() -> {
                        try {
                            watch(p, started);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } catch (RuntimeException ex) {
                            Log.warnf(ex, "PlateWatchService: %s: %s", name, ex.getMessage());
                        }
                    });
                }
            });
        }
    }

    private boolean current(final BambuPrinter p, final Instant started) {
        return settings.isPlateWatch() && started.equals(watched.get(p.getName()))
                && history.running(p.getName()).map(j -> j.started().toInstant().equals(started)).orElse(false);
    }

    private void watch(final BambuPrinter p, final Instant started) throws InterruptedException {
        final String name = p.getName();
        // The layer count of the print before can linger, so layer 1 only counts once it has been seen below 1.
        boolean reset = false;
        while (true) {
            if (!current(p, started) || Duration.between(started, Instant.now()).compareTo(WAIT_FOR_LAYER) > 0) {
                return;
            }
            final int layer = p.getLayerNum();
            reset |= layer < 1;
            if (reset && layer >= 1 && p.getGCodeState() == BambuConst.GCodeState.RUNNING) {
                break;
            }
            Thread.sleep(5_000);
        }
        final Optional<BambuConst.LightMode> prior = ai.illuminateForCheck(name);
        try {
            follow(p, started, Instant.now());
        } finally {
            ai.restoreLight(name, prior);
        }
    }

    private void follow(final BambuPrinter p, final Instant started, final Instant layerOne) throws InterruptedException {
        final String name = p.getName();
        final Path keep = folder(name, started);
        // Read once: a limit changed halfway counts from the next print.
        final PlateGrowth.Limits limits = new PlateGrowth.Limits(settings.getPlatePlastic(), settings.getPlateReadable() / 100.0);
        final List<PlateGrowth.Frame> early = new ArrayList<>();
        final List<PlateGrowth.Frame> recent = new ArrayList<>();
        final List<PlateGrowth.Reading> readings = new ArrayList<>();
        byte[] last = null;
        Duration nextReading = FIRST_READING;
        while (true) {
            final Duration in = Duration.between(layerOne, Instant.now());
            if (!current(p, started) || p.getGCodeState() != BambuConst.GCodeState.RUNNING) {
                Log.infof("PlateWatchService: %s: print stopped or paused, or the watch switched off, %d min into layer 1 - no verdict", name, in.toMinutes());
                return;
            }
            final byte[] jpeg = ai.getSnapshot(name).orElse(null);
            // The same picture again means the camera has stalled, not that nothing changed.
            if (jpeg != null && !Arrays.equals(jpeg, last)) {
                last = jpeg;
                store(keep, in, jpeg);
                PlateGrowth.prepare(jpeg).ifPresent(early.size() < EARLY ? early::add : recent::add);
            }
            if (in.compareTo(nextReading) >= 0 && early.size() == EARLY && recent.size() >= 3) {
                nextReading = in.plus(READING_GAP);
                final PlateGrowth.Reading r = growth.measure(early, PlateGrowth.last(recent, 3));
                recent.clear();
                readings.add(r);
                Log.infof("PlateWatchService: %s: %d min into the first layers (layer %d): %d px of new plastic, %.0f%% of the "
                        + "plate readable", name, in.toMinutes(), p.getLayerNum(), r.plastic(), r.readable() * 100);
            }
            final Optional<Verdict> v = verdict(readings, in, p.getLayerNum(), limits);
            if (v.isPresent()) {
                conclude(p, v.get(), readings, in, last, limits);
                return;
            }
            Thread.sleep((early.size() < EARLY ? EARLY_GAP : GAP).toMillis());
        }
    }

    /** Empty while it is too soon to say. */
    static Optional<Verdict> verdict(final List<PlateGrowth.Reading> readings, final Duration in, final int layer,
            final PlateGrowth.Limits limits) {
        if (readings.stream().anyMatch(r -> r.printed(limits))) {
            return Optional.of(Verdict.PRINTED);
        }
        final List<PlateGrowth.Reading> tail = PlateGrowth.last(readings, IN_A_ROW);
        if (in.compareTo(VERDICT) >= 0 && tail.size() == IN_A_ROW && tail.stream().allMatch(r -> r.bare(limits))) {
            return Optional.of(Verdict.BARE);
        }
        return layer > LAST_LAYER || in.compareTo(GIVE_UP) >= 0 ? Optional.of(Verdict.CANNOT_TELL) : Optional.empty();
    }

    private void conclude(final BambuPrinter p, final Verdict v, final List<PlateGrowth.Reading> readings, final Duration in,
            final byte[] frame, final PlateGrowth.Limits limits) {
        final String name = p.getName();
        final String numbers = "%d min into the first layers, new plastic %s px (%d or more means printing)".formatted(in.toMinutes(),
                readings.stream().map(r -> String.valueOf(r.plastic())).toList(), limits.plastic());
        switch (v) {
            case PRINTED -> ai.recordPlateWatch(name, true, "Plate watch: plastic is landing on the plate - " + numbers, frame);
            case CANNOT_TELL -> Log.infof("PlateWatchService: %s: can't tell from these pictures - %s", name, numbers);
            case BARE -> {
                Log.warnf("PlateWatchService: %s: no plastic seen on the plate - %s", name, numbers);
                ai.recordPlateWatch(name, false, "Plate watch: no plastic seen on the plate yet - " + numbers, frame);
                events.forPrinter(name, OrderEventService.PROBLEM,
                        "No plastic seen on the plate %d min into the first layers (print not paused)".formatted(in.toMinutes()));
                notifications.notifyEvent("failure_detected", name,
                        ("I can't see any plastic on %s's plate %d minutes into the first layers. Check the photo: if the plate is "
                                + "bare, the nozzle may be clogged. A part right at the back or under the head can be missed, so if you "
                                + "see it, ignore this. The print has NOT been paused.")
                                .formatted(name, in.toMinutes()), frame);
            }
        }
    }

    // the pictures, to tune the limits against

    private Path root() {
        final Path parent = Path.of(config.maintenanceFile()).toAbsolutePath().getParent();
        return (parent == null ? Path.of("") : parent).resolve("bambu-plate-watch");
    }

    private Path folder(final String printer, final Instant started) {
        final Path dir = root().resolve(started.toEpochMilli() + "-" + printer.replaceAll("[^A-Za-z0-9_-]", "_"));
        try {
            Files.createDirectories(dir);
            try (Stream<Path> all = Files.list(root())) {
                final List<Path> old = all.sorted(Comparator.comparing((Path d) -> d.getFileName().toString()).reversed()).skip(KEEP).toList();
                for (final Path d : old) {
                    try (Stream<Path> files = Files.list(d)) {
                        for (final Path f : files.toList()) {
                            Files.delete(f);
                        }
                    }
                    Files.delete(d);
                }
            }
        } catch (IOException ex) {
            Log.warnf("PlateWatchService: cannot tidy %s: %s", root(), ex.getMessage());
        }
        return dir;
    }

    private static void store(final Path dir, final Duration in, final byte[] jpeg) {
        try {
            Files.write(dir.resolve("%04d.jpg".formatted(in.toSeconds())), jpeg);
        } catch (IOException ex) {
            Log.debugf("PlateWatchService: cannot keep a picture in %s: %s", dir, ex.getMessage());
        }
    }
}
