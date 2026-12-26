package com.tfyre.bambu;

import com.tfyre.bambu.settings.EnvFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.TimeZone;
import java.util.stream.Stream;

/**
 * {@code bambu.time-zone}: the zone the farm counts its days in. Everything in the app, its libraries and its log asks
 * Java for the zone, so it is set there, before any of them start. Without the option, Java's own choice stands: the
 * container's {@code TZ}, or the computer's zone.
 */
public final class FarmTimeZone {

    public static final String KEY = "bambu.time-zone";
    private static final String VARIABLE = "BAMBU_TIME_ZONE";

    private FarmTimeZone() {
    }

    /** Must never stop the app: a zone nobody knows leaves everything as it was. */
    static void apply() {
        configured(System.getProperties(), System.getenv(), Path.of(System.getProperty("user.dir"), ".env")).ifPresent(id -> {
            final Optional<ZoneId> zone = parse(id);
            zone.ifPresent(z -> TimeZone.setDefault(TimeZone.getTimeZone(z)));
            if (zone.isEmpty()) {
                System.err.printf("BambuFarm: %s isn't a time zone, so %s has no effect.%n", id, KEY);
            }
        });
    }

    /** Looked up by hand because Quarkus reads its settings later, in the order that it does. */
    static Optional<String> configured(final Properties properties, final Map<String, String> variables, final Path env) {
        return Stream.of(Optional.ofNullable(properties.getProperty(KEY)), Optional.ofNullable(variables.get(VARIABLE)), inFile(env))
                .flatMap(Optional::stream).findFirst().map(String::strip).filter(s -> !s.isEmpty());
    }

    private static Optional<String> inFile(final Path env) {
        try {
            return Files.isRegularFile(env) ? EnvFile.parse(Files.readString(env, StandardCharsets.UTF_8)).get(KEY) : Optional.empty();
        } catch (IOException | RuntimeException ex) {
            return Optional.empty(); // Quarkus reads the same file next, and says what is wrong with it
        }
    }

    public static Optional<ZoneId> parse(final String id) {
        try {
            return Optional.of(ZoneId.of(id.strip()));
        } catch (DateTimeException ex) {
            return Optional.empty();
        }
    }

    /** What the settings page offers: places such as {@code Europe/Berlin}, which know about summer time, and UTC. */
    public static List<String> choices() {
        return Stream.concat(Stream.of("UTC"), ZoneId.getAvailableZoneIds().stream()
                .filter(z -> z.matches("(Africa|America|Antarctica|Asia|Atlantic|Australia|Europe|Indian|Pacific)/.*")).sorted()).toList();
    }
}
