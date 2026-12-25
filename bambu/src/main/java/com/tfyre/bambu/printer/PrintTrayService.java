package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Which AMS trays a file already on a printer's SD card should print from, for "Print Again" and the SD card page.
 * <p>
 * A print command that uses the AMS but names no trays is not refused by the printer - it feeds from A1, whatever the
 * file was sliced for. On 2026-12-21 "Print Again" did that after a restart had cleared the last command from memory,
 * and an ASA part went down in the PETG that A1 held. So the last command is kept on disk here, its trays are checked
 * against the file before it is sent again, and a print nobody can name the trays for is refused.
 */
@ApplicationScoped
public class PrintTrayService {

    private static final String FILENAME = "bambu-last-prints.json";

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    LibraryFileInfo fileInfo;

    private final Map<String, BambuPrinter.CommandPPF> last = new ConcurrentHashMap<>();

    /** Either the command to send, or why there is none. */
    public record Checked(Optional<BambuPrinter.CommandPPF> command, String problem) {
    }

    @PostConstruct
    void load() {
        final Path path = path();
        if (!JsonStore.exists(path)) {
            return;
        }
        try {
            last.putAll(JsonStore.read(mapper, path, new TypeReference<Map<String, BambuPrinter.CommandPPF>>() {
            }).value());
        } catch (IOException | RuntimeException ex) {
            Log.warnf("PrintTrayService: cannot read %s: %s", path, ex.getMessage());
        }
    }

    private Path path() {
        final Path parent = Path.of(config.maintenanceFile()).toAbsolutePath().getParent();
        return (parent == null ? Path.of("") : parent).resolve(FILENAME);
    }

    /** The last print command the app sent to a printer, restarts included. */
    public Optional<BambuPrinter.CommandPPF> last(final String printer) {
        return Optional.ofNullable(last.get(printer));
    }

    public synchronized void remember(final String printer, final BambuPrinter.CommandPPF command) {
        if (command.equals(last.put(printer, command))) {
            return;
        }
        try {
            JsonStore.write(mapper, path(), new TreeMap<>(last));
        } catch (IOException ex) {
            Log.warnf("PrintTrayService: cannot save %s: %s", path(), ex.getMessage());
        }
    }

    /**
     * {@code command} with trays that hold what the file needs: its own when they still do, else ones that do. A
     * command that doesn't use the AMS is left alone.
     */
    public Checked check(final BambuPrinter printer, final BambuPrinter.CommandPPF command) {
        return check(command, filaments(command.filename(), command.plateId()), printer.getAmsTrayTypes(), printer.getActiveTrayId());
    }

    /** As {@link #check(BambuPrinter, BambuPrinter.CommandPPF)} for one tray a person picked: never swapped for another. */
    public Checked checkPicked(final BambuPrinter printer, final BambuPrinter.CommandPPF command) {
        return checkPicked(command, filaments(command.filename(), command.plateId()), printer.getAmsTrayTypes());
    }

    static Checked checkPicked(final BambuPrinter.CommandPPF c, final List<LibraryFileInfo.PlateFilamentInfo> filaments,
            final Map<Integer, String> types) {
        return WrongFilamentService.wrong(filaments, types, BambuConst.trayKey(c.amsMapping().get(0)))
                .map(w -> new Checked(Optional.empty(), w + " - if the tray is labelled wrong, correct that first"))
                .orElseGet(() -> new Checked(Optional.of(c), null));
    }

    static Checked check(final BambuPrinter.CommandPPF c, final List<LibraryFileInfo.PlateFilamentInfo> filaments,
            final Map<Integer, String> types, final int activeTray) {
        if (!c.useAms() && c.amsMapping().isEmpty()) {
            return new Checked(Optional.of(c), null);
        }
        if (filaments.isEmpty()) {
            return c.amsMapping().isEmpty()
                    ? new Checked(Optional.empty(), "the app doesn't know which filament this file needs - start it from the SD Card page and pick the tray")
                    : new Checked(Optional.of(c), null);
        }
        if (holds(c.amsMapping(), filaments, types)) {
            return new Checked(Optional.of(c), null);
        }
        final Optional<List<Integer>> picked = pick(filaments, types, activeTray);
        if (picked.isEmpty()) {
            return new Checked(Optional.empty(), "it needs %s, and no tray holds that".formatted(
                    String.join(" + ", filaments.stream().map(LibraryFileInfo.PlateFilamentInfo::type).toList())));
        }
        return new Checked(Optional.of(new BambuPrinter.CommandPPF(c.filename(), c.plateId(),
                !picked.get().contains(BambuConst.AMS_TRAY_VIRTUAL), c.timelapse(), c.bedLevelling(), c.flowCalibration(),
                c.vibrationCalibration(), picked.get())), null);
    }

    /** The first tray of a print command that can't exist on a printer with these AMS units, by name; empty when all can. */
    static Optional<String> missingTray(final List<Integer> trays, final java.util.Set<Integer> units) {
        return trays.stream().filter(t -> t != null && t >= 0 && t != BambuConst.AMS_TRAY_VIRTUAL && t != BambuConst.AMS_TRAY_UNLOAD)
                .filter(t -> {
                    final boolean ams = t < 16;
                    final boolean ht = t >= 128 && t < 136;
                    // No units seen yet says nothing about which there are
                    return !ams && !ht || !units.isEmpty() && !units.contains(ams ? t / 4 : t);
                })
                .findFirst().map(t -> t >= 136 || t >= 16 && t < 128 ? "tray " + t : BambuConst.trayLabel(t));
    }

    /** True when every filament has a tray, and none is known to hold something else. */
    private static boolean holds(final List<Integer> trays, final List<LibraryFileInfo.PlateFilamentInfo> filaments,
            final Map<Integer, String> types) {
        return filaments.stream().allMatch(f -> {
            final Integer tray = f.id() <= trays.size() ? trays.get(f.id() - 1) : null;
            if (tray == null || tray < 0) {
                return false;
            }
            final String loaded = types.getOrDefault(BambuConst.trayKey(tray), "");
            return loaded.isBlank() || f.type().isBlank() || loaded.equalsIgnoreCase(f.type());
        });
    }

    /**
     * A tray for each filament, by material: the one in use when it fits, else the first that does. In the print
     * command's order, which has an entry for every filament number up to the highest. Empty when a material isn't
     * loaded, or the file doesn't name it.
     */
    static Optional<List<Integer>> pick(final List<LibraryFileInfo.PlateFilamentInfo> filaments, final Map<Integer, String> types,
            final int activeTray) {
        if (filaments.isEmpty()) {
            return Optional.empty();
        }
        final Map<Integer, Integer> byId = new TreeMap<>();
        for (final LibraryFileInfo.PlateFilamentInfo f : filaments) {
            if (f.type().isBlank()) {
                return Optional.empty();
            }
            final Optional<Integer> key = Stream.concat(Stream.of(activeTray), new TreeMap<>(types).keySet().stream())
                    .filter(k -> f.type().equalsIgnoreCase(types.get(k))).findFirst();
            if (key.isEmpty()) {
                return Optional.empty();
            }
            byId.put(f.id(), BambuConst.trayNumber(key.get()));
        }
        final List<Integer> out = new ArrayList<>(Collections.nCopies(Collections.max(byId.keySet()), byId.values().iterator().next()));
        byId.forEach((id, tray) -> out.set(id - 1, tray));
        return Optional.of(List.copyOf(out));
    }

    /** What an SD card file's plate feeds from, read from the library file of the same name; empty when there is none. */
    public List<LibraryFileInfo.PlateFilamentInfo> filaments(final String sdFile, final int plate) {
        final String name = sdFile.substring(sdFile.lastIndexOf('/') + 1);
        final Path root = Path.of(config.batchPrint().library());
        try (Stream<Path> files = Files.walk(root, 6)) {
            return files.filter(p -> p.getFileName().toString().equalsIgnoreCase(name)).filter(Files::isRegularFile).findFirst()
                    .map(p -> fileInfo.filaments(root.relativize(p).toString().replace('\\', '/'), plate)).orElse(List.of());
        } catch (IOException | RuntimeException ex) {
            Log.warnf("PrintTrayService: cannot look up %s: %s", name, ex.getMessage());
            return List.of();
        }
    }
}
