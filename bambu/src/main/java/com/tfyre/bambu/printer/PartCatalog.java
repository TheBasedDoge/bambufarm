package com.tfyre.bambu.printer;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The parts the farm makes, each with one slice per printer family - the authority on which file a part prints
 * from on which kind of printer, which plate of it, and how many pieces one print makes.
 * <p>
 * Listings keep mapping to a part the way they always have, by its main file and plate: that pair is the part's
 * identity, and it is also what on-hand stock, print history and every job already queued carry. What the
 * catalog adds is that the part's other slices live here, once, instead of being copied into every listing that
 * uses it - so an A1, P2 or second H2D slice added to a part reaches every listing, and a re-sliced file that
 * comes back on another plate is put right in one place (2026-11-30: a cover came back as plate 2
 * while two listings said plate 1, and three other slices were plates 4 and 6 mapped as 1).
 * <p>
 * Mappings are resolved through {@link #resolve} whenever they are read, so the dispatcher, the queuer and every
 * page see the catalog's slices. The mapping files still store the slices they were saved with, which is what an
 * older build reads after a rollback.
 */
@ApplicationScoped
public class PartCatalog {

    private static final String STORE = "bambu-parts.json";

    /**
     * One printer family's version of a part.
     *
     * @param makes pieces one print of this slice makes (an H2D bed may hold a pair of what the P1 prints singly)
     */
    public record Slice(String path, int plate, int makes) {

        public Slice {
            makes = Math.max(1, makes);
        }
    }

    /**
     * A part.
     *
     * @param primary the family of the slice that identifies the part (its file and plate are the part's key)
     * @param slices  family key → slice, the primary included
     */
    public record Part(String name, String primary, Map<String, Slice> slices) {

        public Part {
            slices = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(slices == null ? Map.of() : slices));
        }

        @JsonIgnore
        public Slice main() {
            return slices.get(primary);
        }

        @JsonIgnore
        public String key() {
            return keyOf(main().path(), main().plate());
        }

        /** The family whose slice prints from {@code path}, if any. */
        public Optional<String> familyOf(final String path) {
            return slices.entrySet().stream().filter(e -> e.getValue().path().equals(path)).map(Map.Entry::getKey).findFirst();
        }
    }

    record Store(int version, List<Part> parts) {
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    LibraryFileInfo fileInfo;
    @Inject
    Instance<GcodeMappingQueuer> queuer;
    @Inject
    Instance<EtsyMappingService> etsy;
    @Inject
    Instance<EbayMappingService> ebay;

    @Inject
    Instance<StockService> stock;

    /** key (main path|plate) → part. Null until first used, so loading never runs inside another bean's start-up. */
    private Map<String, Part> parts;
    /** Plates the first build corrected (mapped as 1, the file holds 4): stock under the old key moves after. */
    private List<Rekey> migrated = new ArrayList<>();

    /** Builds (or loads) the catalog at start-up, then moves stock for any plate the build corrected. */
    void onStart(@jakarta.enterprise.event.Observes io.quarkus.runtime.StartupEvent ev) {
        final List<Rekey> moves;
        synchronized (this) {
            parts();
            moves = migrated;
            migrated = new ArrayList<>();
        }
        if (stock.isResolvable()) {
            moves.forEach(r -> stock.get().renamePlate(r.path(), r.from(), r.to()));
        }
    }

    public static String keyOf(final String path, final int plate) {
        return path + "|" + plate;
    }

    // -------------------------------------------------------------------------
    // reading
    // -------------------------------------------------------------------------
    public synchronized List<Part> all() {
        final List<Part> out = new ArrayList<>(parts().values());
        out.sort(Comparator.comparing(Part::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    public synchronized Optional<Part> get(final String key) {
        return Optional.ofNullable(parts().get(key));
    }

    /** The part a mapped part refers to: by its file and plate, the plate as the file actually holds it. */
    public Optional<Part> forMapping(final MappingPart p) {
        if (p == null || p.source() != GcodeSource.LIBRARY) {
            return Optional.empty();
        }
        final Optional<Part> exact = get(keyOf(p.path(), p.plateId()));
        // Not under the lock: this may have to open the file, and every page reads its parts through here.
        return exact.isPresent() ? exact : get(keyOf(p.path(), fileInfo.plateFor(p.path(), p.plateId())));
    }

    /** Parts that print from {@code path} in any slice. */
    public synchronized List<Part> usingFile(final String path) {
        return parts().values().stream().filter(p -> p.familyOf(path).isPresent()).toList();
    }

    /**
     * {@code p} with the catalog's slices: plate of the main slice, and every other family's file, pieces per
     * print. A part the catalog does not know (an SD-card file, a file not in the library) comes back unchanged.
     */
    public MappingPart resolve(final MappingPart p) {
        final Optional<Part> part = forMapping(p);
        if (part.isEmpty()) {
            return p;
        }
        final Part c = part.get();
        final Map<String, String> variants = new LinkedHashMap<>();
        final Map<String, Integer> yields = new LinkedHashMap<>();
        c.slices().forEach((family, s) -> {
            if (!family.equals(c.primary())) {
                variants.put(family, s.path());
                yields.put(family, s.makes());
            }
        });
        return new MappingPart(p.source(), c.main().path(), c.main().plate(), p.copiesPerUnit(), p.amsSlot(),
                p.filamentType(), p.filamentColor(), variants, yields, p.extraSlots());
    }

    public List<MappingPart> resolve(final List<MappingPart> list) {
        return list == null ? List.of() : list.stream().map(this::resolve).toList();
    }

    /** The plate to print when {@code part} is sent as {@code path}: that slice's own plate. */
    public int plateFor(final MappingPart part, final String path) {
        if (part.source() == GcodeSource.LIBRARY) {
            final Optional<Part> c = forMapping(part);
            if (c.isPresent()) {
                final Optional<String> family = c.get().familyOf(path);
                if (family.isPresent()) {
                    return fileInfo.plateFor(path, c.get().slices().get(family.get()).plate());
                }
            }
            return fileInfo.plateFor(path, part.plateId());
        }
        return part.plateId();
    }

    // -------------------------------------------------------------------------
    // changing
    // -------------------------------------------------------------------------
    /**
     * Brings the catalog in line with a mapped part just saved by an editor that still speaks in files: its part
     * gets exactly the slices the editor sent. Pieces per print a family already had stay unless the editor said.
     */
    public synchronized void syncFrom(final MappingPart p) {
        if (p == null || p.source() != GcodeSource.LIBRARY || p.path() == null || p.path().isBlank()) {
            return;
        }
        final int plate = fileInfo.plateFor(p.path(), p.plateId());
        final String key = keyOf(p.path(), plate);
        final Part before = parts().get(key);
        final Part after = partFrom(p, plate, before, false);
        if (!after.equals(before)) {
            parts().put(key, after);
            save();
        }
    }

    /** A library file every slice of which is in no part yet becomes a part of its own, one per plate. */
    public synchronized void ensureFile(final String path) {
        if (!usingFile(path).isEmpty()) {
            return;
        }
        final List<Integer> plates = fileInfo.plateIds(path);
        final String family = familyOfFile(path);
        boolean changed = false;
        for (final int plate : plates.isEmpty() ? List.of(1) : plates) {
            final String key = keyOf(path, plate);
            if (!parts().containsKey(key)) {
                parts().put(key, new Part(nameOf(path, plates.size() > 1 ? plate : 0), family,
                        Map.of(family, new Slice(path, plate, 1))));
                changed = true;
            }
        }
        if (changed) {
            save();
        }
    }

    /** A file moved: every slice that printed from {@code from} now prints from {@code to}. */
    public synchronized void repoint(final String from, final String to) {
        boolean changed = false;
        for (final Part p : List.copyOf(parts().values())) {
            if (p.familyOf(from).isEmpty()) {
                continue;
            }
            final Map<String, Slice> slices = new LinkedHashMap<>();
            p.slices().forEach((f, s) -> slices.put(f, s.path().equals(from) ? new Slice(to, s.plate(), s.makes()) : s));
            final Part moved = new Part(p.name(), p.primary(), slices);
            parts().remove(p.key());
            parts().put(moved.key(), moved);
            changed = true;
        }
        if (changed) {
            save();
        }
    }

    /** A plate change that moved a part's key, for whoever keeps counts under the old one (stock). */
    public record Rekey(String path, int from, int to) {
    }

    /**
     * After {@code path} was replaced: slices on a plate the file no longer holds move to its only plate. With
     * several plates nothing is assumed. Returns the parts whose identity moved with it.
     */
    public synchronized List<Rekey> refreshPlates(final String path) {
        final List<Integer> plates = fileInfo.plateIds(path);
        final List<Rekey> moved = new ArrayList<>();
        if (plates.size() != 1) {
            return moved;
        }
        final int only = plates.get(0);
        boolean changed = false;
        for (final Part p : List.copyOf(parts().values())) {
            final Map<String, Slice> slices = new LinkedHashMap<>();
            boolean touched = false;
            for (final Map.Entry<String, Slice> e : p.slices().entrySet()) {
                final Slice s = e.getValue();
                if (s.path().equals(path) && s.plate() != only) {
                    slices.put(e.getKey(), new Slice(path, only, s.makes()));
                    touched = true;
                } else {
                    slices.put(e.getKey(), s);
                }
            }
            if (!touched) {
                continue;
            }
            final Part updated = new Part(p.name(), p.primary(), slices);
            parts().remove(p.key());
            if (parts().containsKey(updated.key())) {
                // The file's own plate already had a part of its own (an unmapped file listed per plate): the
                // mapped one, with its other slices and its name, is the one to keep.
                parts().remove(updated.key());
            }
            parts().put(updated.key(), updated);
            if (!updated.key().equals(p.key())) {
                moved.add(new Rekey(path, p.main().plate(), only));
            }
            changed = true;
        }
        if (changed) {
            save();
        }
        return moved;
    }

    /** Takes {@code path} out of every part: a part left with no slice goes; one whose main slice went keeps none. */
    public synchronized void removeFile(final String path) {
        boolean changed = false;
        for (final Part p : List.copyOf(parts().values())) {
            if (p.familyOf(path).isEmpty()) {
                continue;
            }
            if (p.main().path().equals(path)) {
                parts().remove(p.key());
            } else {
                final Map<String, Slice> slices = new LinkedHashMap<>(p.slices());
                slices.values().removeIf(s -> s.path().equals(path));
                parts().put(p.key(), new Part(p.name(), p.primary(), slices));
            }
            changed = true;
        }
        if (changed) {
            save();
        }
    }

    /** Sets (or with a null path removes) one family's slice of a part. The main slice cannot be removed here. */
    public synchronized Optional<Part> setSlice(final String key, final String family, final String path, final Integer plate,
            final Integer makes) {
        final Part p = parts().get(key);
        if (p == null || family == null || family.isBlank()) {
            return Optional.empty();
        }
        final String f = family.strip().toLowerCase(Locale.ROOT);
        final Map<String, Slice> slices = new LinkedHashMap<>(p.slices());
        if (path == null || path.isBlank()) {
            if (f.equals(p.primary())) {
                return Optional.of(p);
            }
            slices.remove(f);
        } else {
            final Slice old = slices.get(f);
            final int pl = plate != null ? plate : fileInfo.plateFor(path, old != null ? old.plate() : p.main().plate());
            if (f.equals(p.primary()) && (!path.equals(p.main().path()) || pl != p.main().plate())) {
                return Optional.of(p); // the main slice is the part's identity - changed by moving the file only
            }
            slices.put(f, new Slice(path, pl, makes != null ? makes : old != null ? old.makes() : 1));
        }
        final Part updated = new Part(p.name(), p.primary(), slices);
        parts().put(key, updated);
        // A file that was a part of its own and is now another part's slice is not listed twice.
        if (path != null && !path.isBlank() && !path.equals(p.main().path())) {
            final Part own = parts().get(keyOf(path, slices.get(f).plate()));
            if (own != null && own.slices().size() == 1 && !isMapped(own)) {
                parts().remove(own.key());
            }
        }
        save();
        return Optional.of(updated);
    }

    public synchronized Optional<Part> rename(final String key, final String name) {
        final Part p = parts().get(key);
        if (p == null || name == null || name.isBlank()) {
            return Optional.ofNullable(p);
        }
        final Part updated = new Part(name.strip(), p.primary(), p.slices());
        parts().put(key, updated);
        save();
        return Optional.of(updated);
    }

    /** True when some listing maps to {@code part}. */
    public boolean isMapped(final Part part) {
        return rawLibraryParts().stream().anyMatch(m -> part.key().equals(keyOf(m.path(), fileInfo.plateFor(m.path(), m.plateId())))
                || part.key().equals(keyOf(m.path(), m.plateId())));
    }

    // -------------------------------------------------------------------------
    // building
    // -------------------------------------------------------------------------
    private Part partFrom(final MappingPart p, final int plate, final Part before, final boolean merge) {
        final String primary = before != null ? before.primary() : familyOfFile(p.path());
        final Map<String, Slice> slices = new LinkedHashMap<>();
        slices.put(primary, new Slice(p.path(), plate, 1));
        if (merge && before != null) {
            before.slices().forEach(slices::putIfAbsent);
        }
        p.variants().forEach((family, path) -> {
            final Slice old = before == null ? null : before.slices().get(family);
            final Integer y = p.variantYields().get(family);
            final int makes = y != null ? y : old != null && old.path().equals(path) ? old.makes() : 1;
            slices.put(family, new Slice(path, fileInfo.plateFor(path, plate), makes));
        });
        return new Part(before != null ? before.name() : nameOf(p.path(), 0), primary, slices);
    }

    /** The family a file's slice belongs to; a file that does not say counts as the P1 family. */
    private String familyOfFile(final String path) {
        final String f = fileInfo.family(path);
        return f == null || f.isBlank() ? BambuConst.PrinterModel.FAMILY_P1 : f;
    }

    private static String nameOf(final String path, final int plate) {
        final String title = LibraryService.titleOf(path);
        return plate > 0 ? title + " (plate " + plate + ")" : title;
    }

    private List<MappingPart> rawLibraryParts() {
        final List<MappingPart> out = new ArrayList<>();
        if (etsy.isResolvable()) {
            etsy.get().rawEntries().values().forEach(e -> out.addAll(e.parts()));
        }
        if (ebay.isResolvable()) {
            ebay.get().rawEntries().values().forEach(e -> out.addAll(e.parts()));
        }
        return out.stream().filter(m -> m.source() == GcodeSource.LIBRARY && m.path() != null && !m.path().isBlank()).toList();
    }

    private Map<String, Part> parts() {
        if (parts == null) {
            parts = new LinkedHashMap<>();
            load();
        }
        return parts;
    }

    private void load() {
        final Path f = file();
        if (Files.isRegularFile(f)) {
            try {
                final Store s = mapper.readValue(f.toFile(), Store.class);
                for (final Part p : s.parts() == null ? List.<Part>of() : s.parts()) {
                    if (p.main() != null) {
                        parts.put(p.key(), p);
                    }
                }
                Log.infof("PartCatalog: %d part(s) from %s", parts.size(), f);
                return;
            } catch (IOException | RuntimeException ex) {
                Log.errorf(ex, "PartCatalog: cannot read %s - rebuilding it from the mappings: %s", f, ex.getMessage());
                parts.clear();
            }
        }
        migrate();
    }

    /**
     * First start: the catalog is built from what the mappings say (each mapped file and plate a part, its
     * variants its other slices), then every library file nothing maps becomes a part of its own.
     */
    private void migrate() {
        int fromMappings = 0;
        for (final MappingPart m : rawLibraryParts()) {
            final int plate = fileInfo.plateFor(m.path(), m.plateId());
            if (plate != m.plateId() && migrated.stream().noneMatch(r -> r.path().equals(m.path()) && r.from() == m.plateId())) {
                migrated.add(new Rekey(m.path(), m.plateId(), plate));
            }
            final String key = keyOf(m.path(), plate);
            final Part before = parts.get(key);
            parts.put(key, partFrom(m, plate, before, true));
            if (before == null) {
                fromMappings++;
            }
        }
        int loose = 0;
        if (queuer.isResolvable()) {
            for (final String path : queuer.get().listLibraryFiles()) {
                if (parts.values().stream().noneMatch(p -> p.familyOf(path).isPresent())) {
                    final List<Integer> plates = fileInfo.plateIds(path);
                    final String family = familyOfFile(path);
                    for (final int plate : plates.isEmpty() ? List.of(1) : plates) {
                        parts.putIfAbsent(keyOf(path, plate), new Part(nameOf(path, plates.size() > 1 ? plate : 0), family,
                                Map.of(family, new Slice(path, plate, 1))));
                        loose++;
                    }
                }
            }
        }
        Log.infof("PartCatalog: built %d part(s) from the mappings and %d from unmapped library files", fromMappings, loose);
        save();
    }

    private Path file() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve(STORE);
    }

    private void save() {
        final Path f = file();
        final Path tmp = f.resolveSibling(STORE + ".tmp");
        try {
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), new Store(1, all0()));
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException ex) {
            Log.warnf("PartCatalog: could not write %s: %s", f, ex.getMessage());
        }
    }

    private List<Part> all0() {
        final List<Part> out = new ArrayList<>(parts.values());
        out.sort(Comparator.comparing(Part::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /** For tests: start from what is on disk again. */
    synchronized void reset() {
        parts = null;
    }
}
