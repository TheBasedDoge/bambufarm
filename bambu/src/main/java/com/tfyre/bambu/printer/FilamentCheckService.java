package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Whether a loaded spool has enough filament left for a waiting job. A spool that runs out halfway pauses the print
 * until someone brings a new one, which overnight costs the printer the rest of the night.
 * <p>
 * Off until switched on, on the Spools page. Only a spool whose amount is known can be passed over: one tracked there, or
 * one with a Bambu tag the AMS has read. The setting is kept in {@code data/bambu-filament-check.json}.
 */
@ApplicationScoped
public class FilamentCheckService {

    private static final String STORE_FILENAME = "bambu-filament-check.json";
    static final int DEFAULT_SPARE_GRAMS = 20;
    static final int MAX_SPARE_GRAMS = 500;

    /**
     * @param enabled    pass over a spool with too little left; null = off
     * @param spareGrams what has to be left over after the print; null = 20 g. Both amounts are estimates
     */
    record Settings(Boolean enabled, Integer spareGrams) {

        Settings {
            enabled = enabled != null && enabled;
            spareGrams = spareGrams == null ? DEFAULT_SPARE_GRAMS : Math.clamp(spareGrams, 0, MAX_SPARE_GRAMS);
        }
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    SpoolService spools;
    @Inject
    LibraryFileInfo fileInfo;

    private volatile Settings settings = new Settings(null, null);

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
            Log.errorf(ex, "FilamentCheckService: cannot load %s, leaving the check off: %s", path, ex.getMessage());
        }
    }

    public boolean isEnabled() {
        return settings.enabled();
    }

    public int getSpareGrams() {
        return settings.spareGrams();
    }

    public synchronized void set(final boolean enabled, final int spareGrams) {
        settings = new Settings(enabled, spareGrams);
        try {
            JsonStore.write(mapper, getPath(), settings);
        } catch (IOException ex) {
            Log.errorf(ex, "FilamentCheckService: cannot save %s: %s", getPath(), ex.getMessage());
        }
        Log.infof("FilamentCheckService: check %s, %d g to spare", isEnabled() ? "on" : "off", getSpareGrams());
    }

    /**
     * Grams left on the spool in a tray: the count of the spool tracked there, or else what the AMS reads from a Bambu tag.
     *
     * @param tray keyed as {@link BambuPrinter#getAmsTrayTypes()}
     */
    public OptionalDouble gramsLeft(final BambuPrinters.PrinterDetail detail, final int tray) {
        final Optional<Double> tracked = spools.getAssignedSpoolId(detail.name(), tray).flatMap(spools::getSpool)
                .map(SpoolService.Spool::remainingGrams);
        return tracked.or(() -> Optional.ofNullable(detail.printer().getAmsTrayGrams().get(tray)))
                .map(OptionalDouble::of).orElse(OptionalDouble.empty());
    }

    /** What the part's first filament needs on this printer; 0 when the file doesn't say. */
    double gramsNeeded(final BambuPrinters.PrinterDetail detail, final MappingPart part) {
        if (part.source() != GcodeSource.LIBRARY) {
            return 0;
        }
        return fileInfo.fileFor(part, detail.printer().getModel())
                .map(path -> fileInfo.plateGrams(path, fileInfo.plateFor(path, part.plateId()))).orElse(0d);
    }

    /** Why the spool in this tray is too short for the part, or empty when it is enough, not known, or not checked. */
    public Optional<String> tooLittle(final BambuPrinters.PrinterDetail detail, final int tray, final MappingPart part) {
        if (!isEnabled()) {
            return Optional.empty();
        }
        final OptionalDouble left = gramsLeft(detail, tray);
        if (left.isEmpty()) {
            return Optional.empty();
        }
        final double needed = gramsNeeded(detail, part);
        return needed <= 0 || left.getAsDouble() >= needed + getSpareGrams() ? Optional.empty()
                : Optional.of("%s on %s has about %.0f g, %s needs %.0f g".formatted(BambuConst.trayLabel(tray), detail.name(),
                        left.getAsDouble(), LibraryFileInfo.stem(part.path()), needed));
    }
}
