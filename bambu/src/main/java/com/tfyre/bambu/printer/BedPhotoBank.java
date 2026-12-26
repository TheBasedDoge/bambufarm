package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Several photos of each printer's EMPTY bed, one per height it parks at.
 * <p>
 * The live pixel check ({@link BedDiffService}) compares against one photo. The bed parks at a height that depends
 * on the last print, so that photo stops matching: on 2026-12-21 an empty P1P read 6.36 against a limit of 6.0 for
 * hours and was refused 82 times while an order waited. Compared with an empty photo taken at the same height the
 * same frames read about 0.25.
 * <p>
 * Replayed over a week of this farm's bed frames (2026-12-22, {@code ai-eval/bench} plus the check history): no
 * occupied bed came closer than 3.3 to any empty photo, and empty beds whose height had been photographed read
 * 0.2-2.7. Hence {@link #MATCH}, which the AI checks page can change. A bed at a height with no photo yet reads 3-7 and says nothing - so the rule
 * is: <i>a match overrides a pixel block; no match changes nothing</i>. The AI has to say clear either way. Log only
 * until 2026-12-23: by then 62 refusals of P1P's empty bed had all matched at 0.6, and a box on P1S that the AI called
 * clear 29 times had never come closer than 7.1.
 * <p>
 * <b>What may become a photo</b>: a reference saved on the AI settings page (or adopted by the live check), and
 * the bed a person has just marked cleared, if the AI agrees it is empty. Never the AI's word alone.
 */
@ApplicationScoped
public class BedPhotoBank {

    /** At or below this against any photo, the bed is empty - unless set otherwise, {@link BedDiffService#getPhotoMatch}. */
    public static final double MATCH = 2.5;
    /** A new photo this close to one already kept shows the same height - not kept twice. */
    static final double DUPLICATE = 1.0;
    /** Any stricter, and a bed could be too close to a kept photo to get its own and too far from it to match. */
    public static final double MATCH_MIN = DUPLICATE;
    public static final double MATCH_MAX = 5.0;
    /** Photos kept per printer; past it the one that matched longest ago goes. */
    static final int MAX_PER_PRINTER = 24;
    private static final int KEEP_TRIALS = 500;
    private static final String DIR = "bambu-bed-bank";
    private static final String TRIALS = "bambu-bed-bank-trials.json";

    /** One kept photo. {@code source}: reference, hand or seed. */
    public record Photo(String id, Instant at, String source) {
    }

    /** The closest photo to a frame, and whether that is close enough. */
    public record Reading(double mean, String photo, int photos, boolean match) {
    }

    /**
     * One bed check, and what the photos said about it.
     *
     * @param aiClear      what the AI said by itself; null when it didn't answer
     * @param pixelBlocked whether the one-photo pixel check refused the bed
     * @param matched      whether {@code bank} was within the limit of that day; null before 2026-12-26, when it was fixed
     */
    public record Trial(Instant at, String printer, Boolean aiClear, Double livePixel, boolean pixelBlocked, double bank,
            String photo, int photos, Boolean matched) {

        public boolean match() {
            return matched == null ? bank <= MATCH : matched;
        }

        /** The AI said clear, the one-photo check refused, and an empty photo matches: a false block avoided. */
        public boolean unblocked() {
            return Boolean.TRUE.equals(aiClear) && pixelBlocked && match();
        }

        /** An empty photo matches a bed the AI saw something on - one of the two is wrong. */
        public boolean disagreesWithAi() {
            return Boolean.FALSE.equals(aiClear) && match();
        }
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    BedDiffService bedDiff;

    /** Photos ready to compare, by path and crop - decoding a JPEG costs more than the comparison. */
    private final Map<String, BedDiffService.Prepared> prepared = new ConcurrentHashMap<>();
    private List<Trial> trials;

    // -------------------------------------------------------------------------
    // the photos
    // -------------------------------------------------------------------------

    /** Newest first. */
    public List<Photo> photos(final String printer) {
        final Path dir = dir(printer);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(f -> f.getFileName().toString()).map(BedPhotoBank::parse).flatMap(Optional::stream)
                    .sorted(Comparator.comparing(Photo::at).reversed()).toList();
        } catch (IOException ex) {
            Log.warnf("BedPhotoBank: cannot list %s: %s", dir, ex.getMessage());
            return List.of();
        }
    }

    /** "1797894849571-hand.jpg" */
    static Optional<Photo> parse(final String file) {
        final java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{12,14})-([a-z]+)\\.jpg").matcher(file);
        return m.matches() ? Optional.of(new Photo(file, Instant.ofEpochMilli(Long.parseLong(m.group(1))), m.group(2)))
                : Optional.empty();
    }

    public Optional<byte[]> image(final String printer, final String id) {
        if (parse(id).isEmpty()) {
            return Optional.empty();
        }
        try {
            final Path f = dir(printer).resolve(id);
            return Files.isRegularFile(f) ? Optional.of(Files.readAllBytes(f)) : Optional.empty();
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    /**
     * Keeps a photo of an empty bed, unless one at this height is kept already or the photos are switched off.
     *
     * @return true when it was added
     */
    public synchronized boolean add(final String printer, final byte[] jpeg, final String source) {
        return bedDiff.isPhotoBank() && add(printer, jpeg, source, Instant.now());
    }

    synchronized boolean add(final String printer, final byte[] jpeg, final String source, final Instant at) {
        try {
            final Optional<Reading> near = closest(printer, jpeg);
            if (near.isPresent() && near.get().mean() <= DUPLICATE) {
                touch(printer, near.get().photo());
                return false;
            }
            final Path dir = dir(printer);
            Files.createDirectories(dir);
            final Path f = dir.resolve("%d-%s.jpg".formatted(at.toEpochMilli(), source));
            Files.write(f, jpeg);
            Log.infof("BedPhotoBank: %s: kept a new empty-bed photo (%s, closest other %s)", printer, source,
                    near.map(r -> "%.2f".formatted(r.mean())).orElse("none"));
            prune(printer, f);
            return true;
        } catch (IOException | RuntimeException ex) {
            Log.warnf("BedPhotoBank: %s: could not keep a photo: %s", printer, ex.getMessage());
            return false;
        }
    }

    public synchronized void remove(final String printer, final String id) {
        if (parse(id).isEmpty()) {
            return;
        }
        try {
            final Path f = dir(printer).resolve(id);
            Files.deleteIfExists(f);
            prepared.keySet().removeIf(k -> k.startsWith(f + "|"));
            Log.infof("BedPhotoBank: %s: removed photo %s", printer, id);
        } catch (IOException ex) {
            Log.warnf("BedPhotoBank: %s: could not remove %s: %s", printer, id, ex.getMessage());
        }
    }

    private void prune(final String printer, final Path justAdded) throws IOException {
        final List<Path> others;
        try (Stream<Path> files = Files.list(dir(printer))) {
            others = files.filter(f -> parse(f.getFileName().toString()).isPresent() && !f.equals(justAdded))
                    .sorted(Comparator.comparing(f -> f.toFile().lastModified())).toList();
        }
        others.stream().limit(Math.max(0, others.size() + 1 - MAX_PER_PRINTER))
                .forEach(f -> remove(printer, f.getFileName().toString()));
    }

    /** A photo's file time says when it last matched. */
    private void touch(final String printer, final String id) {
        try {
            Files.setLastModifiedTime(dir(printer).resolve(id), FileTime.from(Instant.now()));
        } catch (IOException ex) {
            Log.debugf("BedPhotoBank: %s", ex.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // comparing
    // -------------------------------------------------------------------------

    /** The closest photo to {@code frame}, or empty with no photos (or an unreadable frame). */
    public Optional<Reading> closest(final String printer, final byte[] frame) {
        final List<Photo> photos = photos(printer);
        if (photos.isEmpty()) {
            return Optional.empty();
        }
        try {
            final BedDiffService.Prepared current = bedDiff.prepare(printer, frame);
            double best = Double.MAX_VALUE;
            String id = null;
            for (final Photo p : photos) {
                final Path f = dir(printer).resolve(p.id());
                final BedDiffService.Prepared other = prepared(printer, f);
                if (other == null || other.pixels().length != current.pixels().length) {
                    continue;
                }
                final double mean = BedDiffService.alignedMean(current, other);
                if (mean < best) {
                    best = mean;
                    id = p.id();
                }
            }
            if (id == null) {
                return Optional.empty();
            }
            final double mean = Math.round(best * 100) / 100.0;
            return Optional.of(new Reading(mean, id, photos.size(), mean <= bedDiff.getPhotoMatch()));
        } catch (IOException | RuntimeException ex) {
            Log.warnf("BedPhotoBank: %s: could not compare (%s)", printer, ex.getMessage());
            return Optional.empty();
        }
    }

    private BedDiffService.Prepared prepared(final String printer, final Path f) {
        final String key = f + "|" + bedDiff.cropKey(printer);
        final BedDiffService.Prepared known = prepared.get(key);
        if (known != null) {
            return known;
        }
        try {
            final BedDiffService.Prepared p = bedDiff.prepare(printer, Files.readAllBytes(f));
            prepared.keySet().removeIf(k -> k.startsWith(f + "|")); // an older crop's
            prepared.put(key, p);
            return p;
        } catch (IOException | RuntimeException ex) {
            Log.warnf("BedPhotoBank: %s is unreadable: %s", f, ex.getMessage());
            return null;
        }
    }

    // -------------------------------------------------------------------------
    // what it said, kept
    // -------------------------------------------------------------------------

    /** Writes down what the photos said about a bed check. Never throws. */
    public void record(final String printer, final Reading r, final Boolean aiClear, final Double livePixel,
            final boolean pixelBlocked) {
        try {
            if (r.match()) {
                touch(printer, r.photo());
            }
            final Trial t = new Trial(Instant.now(), printer, aiClear, livePixel, pixelBlocked, r.mean(), r.photo(), r.photos(),
                    r.match());
            Log.infof("BedPhotoBank: %s: closest of %d empty photos %.2f (%s)%s", printer, t.photos(), t.bank(),
                    r.match() ? "a match" : "no match - this height isn't photographed, or the bed isn't empty",
                    t.unblocked() ? " - counted as clear; the one-photo check would have refused it"
                            : t.disagreesWithAi() ? " - but the AI saw something on the bed" : "");
            synchronized (this) {
                load();
                trials.add(0, t);
                while (trials.size() > KEEP_TRIALS) {
                    trials.remove(trials.size() - 1);
                }
                JsonStore.write(mapper, base().resolve(TRIALS), trials, false);
            }
        } catch (IOException | RuntimeException ex) {
            Log.warnf("BedPhotoBank: %s: reading not recorded: %s", printer, ex.getMessage());
        }
    }

    /** Newest first. */
    public synchronized List<Trial> trials() {
        load();
        return List.copyOf(trials);
    }

    private void load() {
        if (trials != null) {
            return;
        }
        trials = new ArrayList<>();
        final Path f = base().resolve(TRIALS);
        if (!JsonStore.exists(f)) {
            return;
        }
        try {
            final List<Trial> loaded = JsonStore.read(mapper, f, new TypeReference<List<Trial>>() {
            }).value();
            if (loaded != null) {
                trials.addAll(loaded);
            }
        } catch (IOException | RuntimeException ex) {
            Log.warnf("BedPhotoBank: cannot read %s (%s) - the log starts over", f, ex.getMessage());
        }
    }

    private Path base() {
        final Path parent = Path.of(config.maintenanceFile()).toAbsolutePath().getParent();
        return parent != null ? parent : Path.of(".");
    }

    private Path dir(final String printer) {
        return base().resolve(DIR).resolve(printer.replaceAll("[^a-zA-Z0-9_-]", "_"));
    }
}
