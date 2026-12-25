package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Where a failed order print gets its one automatic retry: on another printer, or on the one it failed on. Set on the
 * Automation page and kept in {@code data/bambu-retry.json}. Whether there is a retry at all is the Auto-Requeue switch
 * ({@link AutoQueueService#isAutoRequeueEnabled}).
 */
@ApplicationScoped
public class RetrySettingsService {

    private static final String STORE_FILENAME = "bambu-retry.json";
    static final int DEFAULT_WAIT_MINUTES = 60;
    static final int MAX_WAIT_MINUTES = 24 * 60;

    /**
     * @param elsewhere   retry on another printer when one can print it; null = on
     * @param waitMinutes how long the printer it failed on leaves it to the others; null = an hour
     */
    record Settings(Boolean elsewhere, Integer waitMinutes) {

        Settings {
            elsewhere = elsewhere == null || elsewhere;
            waitMinutes = waitMinutes == null ? DEFAULT_WAIT_MINUTES : Math.clamp(waitMinutes, 1, MAX_WAIT_MINUTES);
        }
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;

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
            Log.errorf(ex, "RetrySettingsService: cannot load %s, using the defaults: %s", path, ex.getMessage());
        }
    }

    public boolean isElsewhere() {
        return settings.elsewhere();
    }

    public Duration getWait() {
        return Duration.ofMinutes(settings.waitMinutes());
    }

    public synchronized void set(final boolean elsewhere, final Duration wait) {
        settings = new Settings(elsewhere, (int) wait.toMinutes());
        try {
            JsonStore.write(mapper, getPath(), settings);
        } catch (IOException ex) {
            Log.errorf(ex, "RetrySettingsService: cannot save %s: %s", getPath(), ex.getMessage());
        }
        Log.infof("RetrySettingsService: failed order prints are retried on %s", describe());
    }

    /** "another printer (1h 00m)" / "the same printer". */
    public String describe() {
        return isElsewhere() ? "another printer (%s)".formatted(DispatchQueueService.formatMinutes((int) getWait().toMinutes()))
                : "the same printer";
    }
}
