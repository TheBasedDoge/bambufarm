package com.tfyre.bambu.printer;

import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The print-file library as the Files page sees it: one entry per <b>part</b>, with the P1 slice and the H2D
 * slice of it side by side, what maps to it and how it has been printing - plus the few things that change the
 * library (save, restore, delete, attach an H2D file).
 * <p>
 * The library itself is unchanged: a folder of {@code .3mf} files, with sub-folders as projects. A file's path
 * in it is still the identity everything else uses (mappings, stock, queues), which is why nothing here renames
 * a file - replacing one keeps its name, so every mapping and every stock count stays attached.
 * <p>
 * Replacing or deleting keeps the outgoing file in a sibling folder, {@code <library>-previous}, one version per
 * path. Outside the library on purpose: inside it, a folder would be listed as a project.
 */
@ApplicationScoped
public class LibraryService {

    /** A listing (or one variation of it) that maps to a part. */
    public record Use(String market, String title, String variation, int piecesPerUnit) {
    }

    /**
     * One part, as the {@link PartCatalog} has it: one slice per printer family it can print on.
     *
     * @param key        the catalog key (main file|plate)
     * @param primary    the family of the main slice - the part's identity
     * @param slices     family → slice, the main one included
     * @param suggestion a part this one looks like another printer type's slice of, by name, or null
     * @param project    the project folder of the main file, or blank for the library root
     */
    public record Part(String key, String title, String project, String primary, Map<String, PartCatalog.Slice> slices,
            Suggestion suggestion, List<Use> uses, int finished, int failed, OffsetDateTime lastPrinted, String lastPrinter) {

        public String id() {
            return key;
        }

        /** The main slice's file - where the part's picture, project and group come from. */
        public String mainPath() {
            return slices.get(primary).path();
        }

        public Optional<PartCatalog.Slice> slice(final String family) {
            return Optional.ofNullable(slices.get(family));
        }

        public boolean mapped() {
            return !uses.isEmpty();
        }

        /** Failed prints as a share of those that ran to a verdict, 0-100. */
        public int failPct() {
            return finished + failed == 0 ? 0 : Math.round(100f * failed / (finished + failed));
        }
    }

    /** "This file is named like {@code part}'s slice for {@code family}" - offered, never done behind your back. */
    public record Suggestion(String partKey, String partTitle, String family) {
    }

    /** A mapping that points at a file the library does not have, or at a path on the printers' SD cards. */
    public record Loose(String path, boolean sdCard, List<Use> uses) {
    }

    public record Result(boolean ok, String message) {
    }

    @Inject
    BambuConfig config;
    @Inject
    GcodeMappingQueuer queuer;
    @Inject
    EtsyMappingService etsyMappings;
    @Inject
    EbayMappingService ebayMappings;
    @Inject
    MarketListingCache listingCache;
    @Inject
    PrintHistoryService history;
    @Inject
    LibraryFileInfo fileInfo;
    @Inject
    StockService stock;
    @Inject
    DispatchQueueService dispatch;
    @Inject
    PrintQueueService printQueue;
    @Inject
    BambuPrinters printers;
    @Inject
    PartCatalog catalog;

    private static final String GROUPS_FILENAME = "bambu-library-groups.json";
    /** Where parts with no group of their own, and no siblings to form one with, are listed. */
    public static final String OTHER_GROUP = "Other";

    @Inject
    com.fasterxml.jackson.databind.ObjectMapper mapper;

    /** Chosen groups: {@code project:<name>} or {@code file:<path>} → group. Anything absent is automatic. */
    private final Map<String, String> groupChoices = new java.util.concurrent.ConcurrentHashMap<>();

    @jakarta.annotation.PostConstruct
    void loadGroups() {
        final Path path = groupsPath();
        if (!Files.exists(path)) {
            return;
        }
        try {
            groupChoices.putAll(mapper.readValue(path.toFile(),
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, String>>() {
            }));
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "LibraryService: cannot load %s: %s", path, ex.getMessage());
        }
    }

    private Path groupsPath() {
        final Path parent = Path.of(config.maintenanceFile()).getParent();
        return parent != null ? parent.resolve(GROUPS_FILENAME) : Path.of(GROUPS_FILENAME);
    }

    private synchronized void saveGroups() {
        try {
            JsonStore.write(mapper, groupsPath(), new java.util.TreeMap<>(groupChoices));
        } catch (IOException ex) {
            Log.errorf(ex, "LibraryService: cannot save %s: %s", groupsPath(), ex.getMessage());
        }
    }

    /** What a part's group is filed under: its project when it is in one (a project is in one group), else the file. */
    private static String groupKey(final Part p) {
        return p.project().isBlank() ? "file:" + p.mainPath() : "project:" + p.project();
    }

    /** The first word of a project or part name - "Garden", "Kitchen", "Desk" - which is how this library is named. */
    private static String autoGroup(final Part p) {
        final String name = (p.project().isBlank() ? p.title() : p.project()).strip();
        final int space = name.indexOf(' ');
        return space < 0 ? name : name.substring(0, space);
    }

    /**
     * The group each part is shown under, by {@link Part#id()}. A group you chose wins. Otherwise parts are
     * grouped by the first word of their name, and a first word nothing else shares goes under "Other" rather
     * than becoming a group of one.
     */
    public Map<String, String> groups(final List<Part> parts) {
        final Map<String, Integer> sizes = new HashMap<>();
        // Count by project-or-file, so a project of five files is one member, not five.
        final java.util.Set<String> counted = new java.util.HashSet<>();
        for (final Part p : parts) {
            if (!groupChoices.containsKey(groupKey(p)) && counted.add(groupKey(p))) {
                sizes.merge(autoGroup(p).toLowerCase(Locale.ENGLISH), 1, Integer::sum);
            }
        }
        // A chosen group with the same name as an automatic one is the same group.
        groupChoices.values().forEach(g -> sizes.merge(g.toLowerCase(Locale.ENGLISH), 2, Integer::sum));
        final Map<String, String> out = new HashMap<>();
        for (final Part p : parts) {
            final String chosen = groupChoices.get(groupKey(p));
            if (chosen != null) {
                out.put(p.id(), chosen);
            } else {
                final String auto = autoGroup(p);
                out.put(p.id(), sizes.getOrDefault(auto.toLowerCase(Locale.ENGLISH), 0) > 1 ? auto : OTHER_GROUP);
            }
        }
        return out;
    }

    /** Puts a part - or the whole project it is in - under {@code group}; blank goes back to automatic. */
    public void setGroup(final Part p, final String group) {
        if (group == null || group.isBlank()) {
            groupChoices.remove(groupKey(p));
        } else {
            groupChoices.put(groupKey(p), group.strip());
        }
        saveGroups();
    }

    /** Puts a loose file (one that is not in a project) under {@code group}; blank goes back to automatic. */
    public void setFileGroup(final String path, final String group) {
        if (group == null || group.isBlank()) {
            groupChoices.remove("file:" + path);
        } else {
            groupChoices.put("file:" + path, group.strip());
        }
        saveGroups();
    }

    private Path root() {
        return Path.of(config.batchPrint().library());
    }

    private Path previousRoot() {
        final Path lib = root().toAbsolutePath();
        return lib.resolveSibling(lib.getFileName() + "-previous");
    }

    private static String baseName(final String path) {
        final String p = path.replace('\\', '/');
        return p.substring(p.lastIndexOf('/') + 1);
    }

    private static String folderOf(final String path) {
        final int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }

    /** "Bird_House_RoofLeft_H2D.gcode.3mf" → "Bird House RoofLeft". */
    public static String titleOf(final String path) {
        String stem = LibraryFileInfo.stem(path);
        if (stem.toLowerCase(Locale.ENGLISH).endsWith("_h2d")) {
            stem = stem.substring(0, stem.length() - 4);
        }
        return stem.replace('_', ' ').replaceAll("\\s+", " ").strip();
    }

    // -------------------------------------------------------------------------
    // reading
    // -------------------------------------------------------------------------
    /** Every mapped part with the listing that maps it, both marketplaces. */
    private List<Map.Entry<MappingPart, Use>> mappedParts() {
        final Map<String, String> etsyTitles = new HashMap<>();
        listingCache.getEtsy().forEach(l -> etsyTitles.put(String.valueOf(l.listingId()), l.title()));
        final Map<String, String> ebayTitles = new HashMap<>();
        listingCache.getEbay().forEach(l -> ebayTitles.put(l.listingKey(), l.title()));
        final List<Map.Entry<MappingPart, Use>> out = new ArrayList<>();
        etsyMappings.entries().forEach((key, entry) -> entry.parts().forEach(p
                -> out.add(Map.entry(p, use("Etsy", key, etsyTitles, p)))));
        ebayMappings.entries().forEach((key, entry) -> entry.parts().forEach(p
                -> out.add(Map.entry(p, use("eBay", key, ebayTitles, p)))));
        return out;
    }

    private static Use use(final String market, final String storageKey, final Map<String, String> titles, final MappingPart part) {
        final int bar = storageKey.indexOf('|');
        final String listing = bar < 0 ? storageKey : storageKey.substring(0, bar);
        final String variation = bar < 0 || bar == storageKey.length() - 1 ? "" : storageKey.substring(bar + 1);
        final String title = titles.getOrDefault(listing, "");
        return new Use(market, unescape(title.isBlank() ? listing : title), unescape(variation), part.copiesPerUnit());
    }

    /** Listing titles and variation names arrive HTML-escaped from the marketplaces (6&quot; for 6"). */
    private static String unescape(final String s) {
        return s == null ? "" : s.replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&amp;", "&");
    }

    public List<Part> parts() {
        final List<Map.Entry<MappingPart, Use>> mapped = mappedParts();
        final Map<String, List<Use>> usesByKey = new HashMap<>();
        for (final Map.Entry<MappingPart, Use> e : mapped) {
            final MappingPart p = e.getKey();
            if (p.source() == GcodeSource.LIBRARY) {
                // Mappings are read through the catalog, so path and plate are the part's own.
                usesByKey.computeIfAbsent(PartCatalog.keyOf(p.path(), p.plateId()), k -> new ArrayList<>()).add(e.getValue());
            }
        }

        final Map<String, int[]> counts = new HashMap<>(); // finished, failed
        final Map<String, PrintHistoryService.PrintJob> last = new HashMap<>();
        for (final PrintHistoryService.PrintJob j : history.getJobs()) {
            if (j.file() == null || j.file().isBlank()) {
                continue;
            }
            final String name = baseName(j.file()).toLowerCase(Locale.ENGLISH);
            final int[] c = counts.computeIfAbsent(name, k -> new int[2]);
            if ("Finished".equals(j.result())) {
                c[0]++;
            } else if (PrintHistoryService.isFailed(j.result())) {
                c[1]++;
            }
            if (j.ended() != null) {
                last.merge(name, j, (a, b) -> a.ended().isAfter(b.ended()) ? a : b);
            }
        }

        final List<PartCatalog.Part> all = catalog.all();
        final List<Part> out = new ArrayList<>();
        for (final PartCatalog.Part c : all) {
            int finished = 0;
            int failed = 0;
            PrintHistoryService.PrintJob latest = null;
            for (final String n : c.slices().values().stream().map(s -> baseName(s.path()).toLowerCase(Locale.ENGLISH)).distinct().toList()) {
                final int[] k = counts.get(n);
                if (k != null) {
                    finished += k[0];
                    failed += k[1];
                }
                final PrintHistoryService.PrintJob l = last.get(n);
                if (l != null && (latest == null || l.ended().isAfter(latest.ended()))) {
                    latest = l;
                }
            }
            final List<Use> uses = List.copyOf(usesByKey.getOrDefault(c.key(), List.of()));
            out.add(new Part(c.key(), c.name(), folderOf(c.main().path()), c.primary(), c.slices(),
                    uses.isEmpty() ? suggestionFor(c, all) : null, uses, finished, failed,
                    latest == null ? null : latest.ended(), latest == null ? null : latest.printer()));
        }
        out.sort(Comparator.comparing(Part::project, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Part::title, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /**
     * A one-slice part whose file is named like another part plus a printer type ({@code Name_H2D},
     * {@code Name_A1}), sliced for that type, where that part has no slice for it yet.
     */
    private Suggestion suggestionFor(final PartCatalog.Part c, final List<PartCatalog.Part> all) {
        if (c.slices().size() != 1) {
            return null;
        }
        final Optional<String> family = namedFamily(c.main().path());
        if (family.isEmpty() || !family.get().equals(c.primary())) {
            return null;
        }
        final String stem = LibraryFileInfo.stem(c.main().path());
        final String wanted = stem.substring(0, stem.length() - family.get().length() - 1);
        return all.stream()
                .filter(o -> o != c && !o.slices().containsKey(family.get())
                        && LibraryFileInfo.stem(o.main().path()).equalsIgnoreCase(wanted))
                .min(Comparator.comparingInt((PartCatalog.Part o) -> folderOf(o.main().path()).equals(folderOf(c.main().path())) ? 0 : 1))
                .map(o -> new Suggestion(o.key(), o.name(), family.get())).orElse(null);
    }

    /** The printer family a file's name says it is for: {@code Name_H2D.gcode.3mf} → h2d. */
    static Optional<String> namedFamily(final String path) {
        final String stem = LibraryFileInfo.stem(path).toLowerCase(Locale.ENGLISH);
        return BambuConst.PrinterModel.FAMILIES.stream().map(BambuConst.PrinterModel.Family::key)
                .filter(k -> stem.endsWith("_" + k)).findFirst();
    }

    /** Joins {@code path} (a part of its own so far) to {@code partKey} as its slice for {@code family}. */
    public Result attachSlice(final String partKey, final String family, final String path) {
        final Optional<PartCatalog.Part> part = catalog.get(partKey);
        if (part.isEmpty()) {
            return new Result(false, "That part is no longer in the library");
        }
        final String fileFamily = fileInfo.family(path);
        if (fileFamily != null && !fileFamily.isBlank() && !fileFamily.equals(family)) {
            return new Result(false, "%s was sliced for %s, not %s".formatted(path, BambuConst.PrinterModel.familyLabel(fileFamily),
                    BambuConst.PrinterModel.familyLabel(family)));
        }
        if (!usesOf(path).isEmpty() && catalog.usingFile(path).stream().anyMatch(o -> o.main().path().equals(path) && catalog.isMapped(o))) {
            return new Result(false, "%s is mapped as a part of its own - change those mappings first".formatted(path));
        }
        catalog.setSlice(partKey, family, path, null, null);
        return new Result(true, "%s now prints %s on %s printers - every listing that uses it can use them"
                .formatted(part.get().name(), baseName(path), BambuConst.PrinterModel.familyLabel(family)));
    }

    /** Takes a printer type's slice off a part; its file stays in the library as a part of its own. */
    public Result detachSlice(final String partKey, final String family) {
        final Optional<PartCatalog.Part> part = catalog.get(partKey);
        if (part.isEmpty() || !part.get().slices().containsKey(family) || family.equals(part.get().primary())) {
            return new Result(false, "Nothing to take off");
        }
        final String path = part.get().slices().get(family).path();
        catalog.setSlice(partKey, family, null, null, null);
        catalog.ensureFile(path);
        return new Result(true, "%s printers no longer print %s".formatted(BambuConst.PrinterModel.familyLabel(family), part.get().name()));
    }

    /** How many pieces one print of a part's slice makes - a fact about the slice, so set once for every listing. */
    public Result setMakes(final String partKey, final String family, final int pieces) {
        final Optional<PartCatalog.Part> part = catalog.get(partKey);
        if (part.isEmpty() || !part.get().slices().containsKey(family)) {
            return new Result(false, "Nothing to change");
        }
        final PartCatalog.Slice s = part.get().slices().get(family);
        catalog.setSlice(partKey, family, s.path(), s.plate(), Math.max(1, pieces));
        return new Result(true, "One %s print of %s makes %d".formatted(BambuConst.PrinterModel.familyLabel(family),
                part.get().name(), Math.max(1, pieces)));
    }

    public Result rename(final String partKey, final String name) {
        return catalog.rename(partKey, name).map(p -> new Result(true, "Renamed to " + p.name()))
                .orElse(new Result(false, "That part is no longer in the library"));
    }

    /** Mappings that point somewhere the library is not: a missing file, or a path on the SD cards. */
    public List<Loose> loose() {
        final java.util.Set<String> files = new java.util.HashSet<>(queuer.listLibraryFiles());
        final Map<String, Loose> out = new LinkedHashMap<>();
        for (final Map.Entry<MappingPart, Use> e : mappedParts()) {
            final MappingPart p = e.getKey();
            final boolean sd = p.source() != GcodeSource.LIBRARY;
            final List<String> paths = new ArrayList<>(List.of(p.path()));
            if (!sd) {
                paths.addAll(p.variants().values());
            }
            for (final String path : paths) {
                if (sd || !files.contains(path)) {
                    final Loose before = out.get(path);
                    final List<Use> uses = new ArrayList<>(before == null ? List.of() : before.uses());
                    uses.add(e.getValue());
                    out.put(path, new Loose(path, sd, uses));
                }
            }
        }
        return new ArrayList<>(out.values());
    }

    public List<String> projects() {
        return queuer.listProjects();
    }

    public boolean hasPrevious(final String path) {
        return path != null && Files.isRegularFile(previousRoot().resolve(path));
    }

    // -------------------------------------------------------------------------
    // changing
    // -------------------------------------------------------------------------
    private static boolean safe(final String path) {
        return path != null && !path.isBlank() && !path.contains("..") && !path.startsWith("/") && !path.contains("\\")
                && path.toLowerCase(Locale.ENGLISH).endsWith(".3mf");
    }

    /** Moves the current file at {@code path}, if any, to the previous-versions folder, replacing what was there. */
    private void keepPrevious(final String path) throws IOException {
        final Path current = root().resolve(path);
        if (!Files.isRegularFile(current)) {
            return;
        }
        final Path keep = previousRoot().resolve(path);
        Files.createDirectories(keep.getParent());
        Files.move(current, keep, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Saves an uploaded file at {@code path} in the library. An existing file there is kept as the previous
     * version. A new file named like a part plus {@code _H2D} is attached to that part's mappings.
     */
    public Result save(final String path, final Path uploaded) {
        if (!safe(path)) {
            return new Result(false, "Not a library file name: " + path);
        }
        try {
            final Path target = root().resolve(path);
            final boolean replaced = Files.isRegularFile(target);
            if (!replaced) {
                // The same file name in two folders is two different files to the library and ONE file to a
                // printer's SD card, where project folders are flattened - each would overwrite the other.
                final Optional<String> twin = queuer.listLibraryFiles().stream()
                        .filter(f -> !f.equals(path) && baseName(f).equalsIgnoreCase(baseName(path))).findFirst();
                if (twin.isPresent()) {
                    return new Result(false, "%s is already in the library as %s - replace that one, or move it with the Project box"
                            .formatted(baseName(path), twin.get()));
                }
            }
            Files.createDirectories(target.getParent());
            // Landed beside the target first, so a failed upload cannot cost the file that was there.
            final Path incoming = target.resolveSibling(target.getFileName() + ".incoming");
            Files.copy(uploaded, incoming, StandardCopyOption.REPLACE_EXISTING);
            keepPrevious(path);
            Files.move(incoming, target, StandardCopyOption.REPLACE_EXISTING);
            String note = replaced ? "Replaced %s - the previous version is kept".formatted(path) : "Added %s".formatted(path);
            if (!replaced) {
                // Name_H2D (or _A1...) beside a part that has no slice for that printer type joins it.
                fileInfo.invalidate();
                queuer.invalidateLibraryListing();
                catalog.ensureFile(path);
                final Optional<Part> self = parts().stream().filter(p -> p.mainPath().equals(path) && p.suggestion() != null).findFirst();
                if (self.isPresent()) {
                    final Suggestion s = self.get().suggestion();
                    note += ". " + attachSlice(s.partKey(), s.family(), path).message();
                }
            }
            fileInfo.invalidate();
            queuer.invalidateLibraryListing();
            if (replaced) {
                note += resyncPlates(path);
            } else {
                catalog.ensureFile(path);
            }
            Log.infof("LibraryService: %s", note);
            return new Result(true, note);
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "LibraryService: cannot save %s: %s", path, ex.getMessage());
            return new Result(false, "Cannot save %s: %s".formatted(path, ex.getMessage()));
        }
    }

    /**
     * After {@code path} was replaced: mappings whose plate the new file no longer has. With one plate in the
     * file, they are moved to it (2026-11-30: a cover came back as plate 2, mapped as plate 1). With
     * several, nothing can be assumed - the returned note names the listings to fix, and printing would fail.
     */
    private String resyncPlates(final String path) {
        final List<Integer> plates = fileInfo.plateIds(path);
        if (plates.isEmpty()) {
            return "";
        }
        final List<PartCatalog.Rekey> rekeyed = catalog.refreshPlates(path);
        for (final PartCatalog.Rekey r : rekeyed) {
            stock.renamePlate(r.path(), r.from(), r.to());
        }
        final java.util.Set<String> stale = new java.util.TreeSet<>();
        // Mappings are read through the catalog, which has just moved the part; what is left here is a mapping
        // on a plate the file lacks while it holds several - which nothing can decide for you.
        final int[] moved = {rekeyed.size()};
        final java.util.function.UnaryOperator<List<MappingPart>> fix = parts -> {
            boolean any = false;
            final List<MappingPart> out = new ArrayList<>();
            for (final MappingPart p : parts) {
                if (p.source() == GcodeSource.LIBRARY && path.equals(p.path()) && !plates.contains(p.plateId())) {
                    if (plates.size() == 1) {
                        stock.renamePlate(path, p.plateId(), plates.get(0));
                        out.add(new MappingPart(p.source(), p.path(), plates.get(0), p.copiesPerUnit(), p.amsSlot(),
                                p.filamentType(), p.filamentColor(), p.variants(), p.variantYields(), p.extraSlots()));
                        any = true;
                        continue;
                    }
                    stale.add("plate " + p.plateId());
                }
                out.add(p);
            }
            return any ? out : null;
        };
        for (final Map.Entry<String, EtsyMappingService.MappingEntry> e : etsyMappings.entries().entrySet()) {
            final List<MappingPart> updated = fix.apply(e.getValue().parts());
            if (updated != null) {
                etsyMappings.putByKey(e.getKey(), new EtsyMappingService.MappingEntry(updated, e.getValue().productCode()));
                moved[0]++;
            }
        }
        for (final Map.Entry<String, EbayMappingService.MappingEntry> e : ebayMappings.entries().entrySet()) {
            final List<MappingPart> updated = fix.apply(e.getValue().parts());
            if (updated != null) {
                ebayMappings.putByKey(e.getKey(), new EbayMappingService.MappingEntry(updated, e.getValue().productCode()));
                moved[0]++;
            }
        }
        final StringBuilder sb = new StringBuilder();
        if (moved[0] > 0) {
            sb.append(" · the new file has only plate %d, so every listing using it now prints that plate".formatted(plates.get(0)));
        }
        if (!stale.isEmpty()) {
            sb.append(" · WARNING: mappings use %s, which the new file does not have (it has plates %s) - fix them under Listings or those orders will fail"
                    .formatted(String.join(", ", stale), plates));
        }
        return sb.toString();
    }

    /** Swaps the file at {@code path} with its kept previous version, so restoring can itself be undone. */
    public Result restorePrevious(final String path) {
        if (!safe(path) || !hasPrevious(path)) {
            return new Result(false, "No previous version of %s is kept".formatted(path));
        }
        try {
            final Path current = root().resolve(path);
            final Path kept = previousRoot().resolve(path);
            final Path swap = kept.resolveSibling(kept.getFileName() + ".swap");
            Files.move(kept, swap, StandardCopyOption.REPLACE_EXISTING);
            keepPrevious(path);
            Files.move(swap, current, StandardCopyOption.REPLACE_EXISTING);
            fileInfo.invalidate();
            queuer.invalidateLibraryListing();
            return new Result(true, "Restored the previous version of %s%s".formatted(path, resyncPlates(path)));
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "LibraryService: cannot restore %s: %s", path, ex.getMessage());
            return new Result(false, "Cannot restore %s: %s".formatted(path, ex.getMessage()));
        }
    }

    /** Jobs not yet started that would print from {@code path}: in the dispatch pool, or on a printer's queue. */
    private int waitingJobs(final String path) {
        int n = 0;
        for (final DispatchQueueService.PendingJob j : dispatch.getPool()) {
            if (j.part() != null && (path.equals(j.part().path()) || j.part().variants().containsValue(path))) {
                n++;
            }
        }
        for (final BambuPrinters.PrinterDetail d : printers.getPrintersDetail()) {
            for (final PrintQueueService.QueueEntry e : printQueue.getQueue(d.name())) {
                if (path.equals(e.command().filename())
                        || (e.part() != null && (path.equals(e.part().path()) || e.part().variants().containsValue(path)))) {
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * Moves a file into a project folder (blank = the library root) and re-points everything that refers to it
     * by path: every mapping that prints it, as the P1 file or as a variant, and the stock filed under it. The
     * file keeps its name, so print history and the copies already on the printers' SD cards still match.
     * <p>
     * Refused while a job that has not started yet would print from the old path - that job carries the path
     * with it and would fail to find the file.
     */
    public Result move(final String path, final String project) {
        final String target = (project == null || project.isBlank() ? "" : project.strip() + "/") + baseName(path);
        if (!safe(path) || !safe(target)) {
            return new Result(false, "Not a library file name: " + path);
        }
        if (target.equals(path)) {
            fileInfo.invalidate();
            queuer.invalidateLibraryListing();
            return new Result(true, "%s is already there".formatted(baseName(path)));
        }
        if (Files.exists(root().resolve(target))) {
            return new Result(false, "%s already exists".formatted(target));
        }
        final int waiting = waitingJobs(path);
        if (waiting > 0) {
            return new Result(false, "%d waiting job%s would print from %s - move it once they have started"
                    .formatted(waiting, waiting == 1 ? "" : "s", path));
        }
        try {
            final Path to = root().resolve(target);
            Files.createDirectories(to.getParent());
            Files.move(root().resolve(path), to);
            catalog.repoint(path, target);
            final Path kept = previousRoot().resolve(path);
            if (Files.isRegularFile(kept)) {
                final Path keptTo = previousRoot().resolve(target);
                Files.createDirectories(keptTo.getParent());
                Files.move(kept, keptTo, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "LibraryService: cannot move %s: %s", path, ex.getMessage());
            return new Result(false, "Cannot move %s: %s".formatted(path, ex.getMessage()));
        }
        int changed = 0;
        for (final Map.Entry<String, EtsyMappingService.MappingEntry> e : etsyMappings.entries().entrySet()) {
            final List<MappingPart> updated = repointed(e.getValue().parts(), path, target);
            if (updated != null) {
                etsyMappings.putByKey(e.getKey(), new EtsyMappingService.MappingEntry(updated, e.getValue().productCode()));
                changed++;
            }
        }
        for (final Map.Entry<String, EbayMappingService.MappingEntry> e : ebayMappings.entries().entrySet()) {
            final List<MappingPart> updated = repointed(e.getValue().parts(), path, target);
            if (updated != null) {
                ebayMappings.putByKey(e.getKey(), new EbayMappingService.MappingEntry(updated, e.getValue().productCode()));
                changed++;
            }
        }
        stock.renamePath(path, target);
        // A group chosen for the loose file does not follow it into a project: the project's group applies there.
        if (groupChoices.remove("file:" + path) != null) {
            saveGroups();
        }
        Log.infof("LibraryService: moved %s to %s, %d mapping(s) re-pointed", path, target, changed);
        fileInfo.invalidate();
            queuer.invalidateLibraryListing();
        return new Result(true, "Moved to %s%s".formatted(project == null || project.isBlank() ? "the library root" : project.strip(),
                changed == 0 ? "" : " · %d mapping%s updated".formatted(changed, changed == 1 ? "" : "s")));
    }

    /** {@code parts} with every reference to {@code from} replaced by {@code to}, or null when there is none. */
    private static List<MappingPart> repointed(final List<MappingPart> parts, final String from, final String to) {
        boolean any = false;
        final List<MappingPart> out = new ArrayList<>();
        for (final MappingPart p : parts) {
            if (p.source() != GcodeSource.LIBRARY || !(from.equals(p.path()) || p.variants().containsValue(from))) {
                out.add(p);
                continue;
            }
            final Map<String, String> variants = new LinkedHashMap<>();
            p.variants().forEach((family, file) -> variants.put(family, from.equals(file) ? to : file));
            out.add(new MappingPart(p.source(), from.equals(p.path()) ? to : p.path(), p.plateId(), p.copiesPerUnit(),
                    p.amsSlot(), p.filamentType(), p.filamentColor(), variants, p.variantYields(), p.extraSlots()));
            any = true;
        }
        return any ? out : null;
    }

    /** Listings that would break if {@code path} went away: those using it as the P1 file or as a variant. */
    public List<Use> usesOf(final String path) {
        final List<Use> out = new ArrayList<>();
        for (final Map.Entry<MappingPart, Use> e : mappedParts()) {
            final MappingPart p = e.getKey();
            if (p.source() == GcodeSource.LIBRARY && (path.equals(p.path()) || p.variants().containsValue(path))) {
                out.add(e.getValue());
            }
        }
        return out;
    }

    /** Removes a file nothing maps to. It is moved to the previous-versions folder, not destroyed. */
    public Result delete(final String path) {
        if (!safe(path)) {
            return new Result(false, "Not a library file name: " + path);
        }
        final List<Use> uses = usesOf(path);
        if (!uses.isEmpty()) {
            return new Result(false, "%s is still mapped by %s%s - change that mapping first".formatted(path,
                    uses.get(0).market() + " · " + uses.get(0).title(),
                    uses.size() > 1 ? " and %d more".formatted(uses.size() - 1) : ""));
        }
        final int waiting = waitingJobs(path);
        if (waiting > 0) {
            return new Result(false, "%d waiting job%s would print from %s - delete it once they have started"
                    .formatted(waiting, waiting == 1 ? "" : "s", path));
        }
        try {
            keepPrevious(path);
            // A part whose main file goes leaves its other slices' files behind: each becomes a part of its own.
            final List<String> orphans = catalog.usingFile(path).stream().filter(c -> c.main().path().equals(path))
                    .flatMap(c -> c.slices().values().stream().map(PartCatalog.Slice::path)).filter(f -> !f.equals(path)).distinct().toList();
            catalog.removeFile(path);
            orphans.forEach(catalog::ensureFile);
            fileInfo.invalidate();
            queuer.invalidateLibraryListing();
            return new Result(true, "Deleted %s".formatted(path));
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "LibraryService: cannot delete %s: %s", path, ex.getMessage());
            return new Result(false, "Cannot delete %s: %s".formatted(path, ex.getMessage()));
        }
    }

    /** Sets {@code h2dPath} as the H2D slice of the part whose main file is {@code p1Path}. */
    public Result attachH2d(final String p1Path, final String h2dPath) {
        final String problem = fileInfo.mismatch(h2dPath, BambuConst.PrinterModel.H2D);
        if (problem != null) {
            return new Result(false, problem);
        }
        return catalog.all().stream().filter(c -> c.main().path().equals(p1Path)).findFirst()
                .map(c -> attachSlice(c.key(), BambuConst.PrinterModel.FAMILY_H2D, h2dPath))
                .orElse(new Result(false, "No part prints from %s".formatted(p1Path)));
    }

    /** Sets how many pieces one H2D print makes, for the part whose main file is {@code p1Path}. */
    public Result setH2dMakes(final String p1Path, final int pieces) {
        return catalog.all().stream().filter(c -> c.main().path().equals(p1Path)).findFirst()
                .map(c -> setMakes(c.key(), BambuConst.PrinterModel.FAMILY_H2D, pieces))
                .orElse(new Result(false, "No part prints from %s".formatted(p1Path)));
    }

    private static List<MappingPart> withMakes(final List<MappingPart> parts, final String p1Path, final int makes) {
        boolean any = false;
        final List<MappingPart> out = new ArrayList<>();
        for (final MappingPart p : parts) {
            if (p.source() == GcodeSource.LIBRARY && p1Path.equals(p.path()) && p.h2dPath().isPresent() && p.h2dYield() != makes) {
                out.add(p.withVariantYield(BambuConst.PrinterModel.FAMILY_H2D, makes));
                any = true;
            } else {
                out.add(p);
            }
        }
        return any ? out : null;
    }

    private static List<MappingPart> withH2d(final List<MappingPart> parts, final String p1Path, final String h2dPath) {
        boolean any = false;
        final List<MappingPart> out = new ArrayList<>();
        for (final MappingPart p : parts) {
            if (p.source() == GcodeSource.LIBRARY && p1Path.equals(p.path()) && p.h2dPath().isEmpty()) {
                out.add(p.withVariant(BambuConst.PrinterModel.FAMILY_H2D, h2dPath));
                any = true;
            } else {
                out.add(p);
            }
        }
        return any ? out : null;
    }
}
