package com.tfyre.bambu.printer;

import io.quarkus.logging.Log;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Says so when a printer is laying down a material its file was not sliced for, however the print was started - the
 * app, Bambu Studio or the printer's own screen. {@link PrintTrayService} keeps the app's own starts right; this
 * catches the rest. On 2026-12-21 an ASA part ran for 44 minutes in PETG and nothing noticed.
 * <p>
 * Compares the tray in use with the library file of the same name, so a print whose file isn't in the library can't
 * be judged. An H2D also says at the start where each filament will come from, so a wrong support tray is caught
 * hours before it is used. It only tells: pausing on a tray someone labelled wrongly would stop a good print.
 */
@ApplicationScoped
public class WrongFilamentService {

    /** The first layers' start can still show the last print's tray while the AMS swaps. */
    private static final int FROM_LAYER = 1;
    /** Stands for "the job's own plan" where {@link Seen} keeps a tray. */
    private static final int PLANNED = -2;

    @Inject
    BambuPrinters printers;
    @Inject
    PrintTrayService trays;
    @Inject
    NotificationService notifications;

    /** The file and tray last seen feeding wrong per printer, and whether it has been reported. */
    private record Seen(String file, int tray, boolean told) {
    }

    private final Map<String, Seen> seen = new ConcurrentHashMap<>();

    private record Job(String file, int plate, List<LibraryFileInfo.PlateFilamentInfo> filaments) {
    }

    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    @Scheduled(every = "30s", delayed = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void tick() {
        for (final BambuPrinter p : printers.getPrinters()) {
            try {
                check(p);
            } catch (RuntimeException ex) {
                Log.warnf("WrongFilamentService: %s: %s", p.getName(), ex.getMessage());
            }
        }
    }

    private void check(final BambuPrinter p) {
        final String name = p.getName();
        final String file = p.getLastPrintFile().orElse("");
        if (!p.getGCodeState().isPrinting() && p.getGCodeState() != BambuConst.GCodeState.PAUSE) {
            seen.remove(name); // the next print of the same file is judged afresh
            jobs.remove(name);
            return;
        }
        if (p.getGCodeState() != BambuConst.GCodeState.RUNNING) {
            return;
        }
        final int plate = trays.last(name).filter(c -> sameFile(c.filename(), file)).map(BambuPrinter.CommandPPF::plateId)
                .orElse(0);
        // Looked up once per job: it means walking the library.
        final Job job = file.isEmpty() ? new Job(file, plate, List.of()) : jobs.compute(name, (k, j) -> j != null && j.file().equals(file) && j.plate() == plate ? j
                : new Job(file, plate, trays.filaments(file, plate)));
        final Optional<String> planned = wrongPlan(job.filaments(), p.getJobTrays(), p.getAmsTrayTypes(), p.getAmsUnits());
        final Optional<String> wrong = planned.isPresent() || p.getLayerNum() < FROM_LAYER ? planned
                : wrong(job.filaments(), p.getAmsTrayTypes(), p.getActiveTrayId());
        if (wrong.isEmpty()) {
            seen.computeIfPresent(name, (k, s) -> s.told() ? s : null);
            return;
        }
        final Seen before = seen.get(name);
        final int tray = planned.isPresent() ? PLANNED : p.getActiveTrayId();
        final boolean again = before != null && before.file().equals(file) && before.tray() == tray;
        // Twice in a row before saying anything: one reading can fall in the middle of a filament change.
        final boolean told = before != null && before.told();
        seen.put(name, new Seen(file, tray, told || again));
        if (again && !told) {
            Log.errorf("WrongFilamentService: %s: %s - %s", name, file, wrong.get());
            notifications.notifyEvent("error", name, "Wrong filament on %s: %s, printing %s. Stop it, unless the tray is just labelled wrong."
                    .formatted(name, wrong.get(), file));
        }
    }

    private static boolean sameFile(final String a, final String b) {
        return a.substring(a.lastIndexOf('/') + 1).equalsIgnoreCase(b.substring(b.lastIndexOf('/') + 1));
    }

    /** "A1 holds PETG but the file was sliced for ASA", or empty when it matches or can't be told. */
    static Optional<String> wrong(final List<LibraryFileInfo.PlateFilamentInfo> filaments, final Map<Integer, String> types,
            final int activeTray) {
        final String loaded = types.getOrDefault(activeTray, "");
        final List<String> wants = filaments.stream().map(LibraryFileInfo.PlateFilamentInfo::type).distinct().toList();
        if (loaded.isBlank() || wants.isEmpty() || wants.contains("") || wants.stream().anyMatch(loaded::equalsIgnoreCase)) {
            return Optional.empty();
        }
        return Optional.of("%s holds %s but the file was sliced for %s".formatted(label(activeTray), loaded, String.join(" + ", wants)));
    }

    /**
     * What is wrong with where the running job says it will feed each filament from: a tray the printer doesn't have, or
     * one that holds another material. Empty when it is fine, or the printer doesn't report it.
     */
    static Optional<String> wrongPlan(final List<LibraryFileInfo.PlateFilamentInfo> filaments, final List<Integer> jobTrays,
            final Map<Integer, String> types, final java.util.Set<Integer> units) {
        final Optional<String> missing = PrintTrayService.missingTray(jobTrays.stream().map(BambuConst::trayNumber).toList(), units);
        if (missing.isPresent()) {
            return Optional.of("the print feeds from %s, which it doesn't have".formatted(missing.get()));
        }
        return filaments.stream().filter(f -> f.id() >= 1 && f.id() <= jobTrays.size() && !f.type().isBlank())
                .filter(f -> {
                    final String loaded = types.getOrDefault(jobTrays.get(f.id() - 1), "");
                    return !loaded.isBlank() && !loaded.equalsIgnoreCase(f.type());
                })
                .findFirst().map(f -> "%s is to come from %s, which holds %s".formatted(f.type(),
                        BambuConst.trayLabel(jobTrays.get(f.id() - 1)), types.get(jobTrays.get(f.id() - 1))));
    }

    private static String label(final int key) {
        final String l = BambuConst.trayLabel(key);
        return Character.toUpperCase(l.charAt(0)) + l.substring(1);
    }
}
