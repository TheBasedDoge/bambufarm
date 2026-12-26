package com.tfyre.bambu.settings;

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.parser.CronParser;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.FarmTimeZone;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.mcp.Redactor;
import io.quarkus.logging.Log;
import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.StartupEvent;
import io.smallrye.config.ConfigValidationException;
import io.smallrye.config.ConfigValue;
import io.smallrye.config.DotEnvConfigSourceProvider;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.SysPropConfigSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.eclipse.microprofile.config.ConfigProvider;

/**
 * Reads and writes the {@code .env} file behind the settings pages. The file stays the one place options live, so
 * editing it by hand keeps working.
 * <p>
 * The app reads the file once, when it starts, and an option it can't read stops it from starting. So nothing is
 * written before the whole new file has been read the way a start would read it, and every save keeps a copy of the
 * file it replaced.
 */
@ApplicationScoped
public class EnvSettingsService {

    /** Something the user can put right; the message is for them and never holds a secret. */
    public static class SettingsException extends Exception {

        public SettingsException(final String message) {
            super(message);
        }
    }

    /** The file as it was when a page read it. */
    public record Snapshot(String text, EnvFile file) {
    }

    /**
     * What to do with one key.
     *
     * @param value   null removes the key, so the default applies
     * @param literal true for text such as a password, where {@code ${...}} means just that and is not a reference
     */
    public record Change(String key, String value, boolean literal) {

        public static Change set(final String key, final String value) {
            return new Change(key, value, SettingsCatalog.isSecret(key, value));
        }

        public static Change remove(final String key) {
            return new Change(key, null, false);
        }
    }

    public record Backup(Path path, LocalDateTime time) {
    }

    public enum Restart {
        /** Under BambuFarm.exe, which starts the app again when it stops with {@link #RESTART_CODE}. */
        LAUNCHER,
        /** In a container, which Docker starts again if its restart policy says so. */
        CONTAINER,
        /** Nothing is known to start the app again. */
        BY_HAND
    }

    /** Not zero, so a restart policy of on-failure works too. */
    static final int RESTART_CODE = 75;
    /** The ordinal Quarkus gives the {@code .env} file: anything above it wins over the file. */
    private static final int ENV_ORDINAL = 295;
    private static final int KEEP_BACKUPS = 20;
    private static final String BACKUP_PREFIX = ".env.backup-";
    private static final DateTimeFormatter BACKUP_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final Set<String> AT_LEAST_A_SECOND = Set.of("bambu.refresh-interval", "bambu.etsy.poll-interval",
            "bambu.ebay.poll-interval", "bambu.ollama.failure-check-interval");

    private static final String REQUIRED = " is required.";
    private static final Pattern CONFIG_PROPERTY = Pattern.compile("config property ([^ ]+)");

    @Inject
    Redactor redactor;

    private final Path path = Path.of(System.getProperty("user.dir"), ".env").toAbsolutePath();
    /** What the running app was started with. */
    private Map<String, String> started = Map.of();

    void onStart(@Observes final StartupEvent ev) {
        try {
            started = read().file().entries();
        } catch (IOException ex) {
            Log.errorf("Settings: could not read %s: %s", path, ex.getMessage());
        }
    }

    public Path path() {
        return path;
    }

    public Snapshot read() throws IOException {
        final String text = Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : "";
        return new Snapshot(text, EnvFile.parse(text));
    }

    /** Keys whose saved value differs from the one the app is running with. */
    public Set<String> waitingForRestart() throws IOException {
        final Map<String, String> now = read().file().entries();
        return Stream.concat(now.keySet().stream(), started.keySet().stream())
                .filter(k -> !Objects.equals(now.get(k), started.get(k)))
                .collect(Collectors.toCollection(TreeSet::new));
    }

    /** Where a key is set that wins over the file (a -D option or an environment variable), if it is. */
    public Optional<String> fixedBy(final String key) {
        final ConfigValue value = running().getConfigValue(key);
        if (value.getValue() == null || value.getConfigSourceOrdinal() <= ENV_ORDINAL) {
            return Optional.empty();
        }
        return Optional.of(value.getConfigSourceOrdinal() >= 400 ? "the app's start command" : "an environment variable");
    }

    /** What to show for a key besides the file's own value: the one that wins over it, else the built-in default. Not for secrets. */
    public Optional<String> valueOutsideFile(final String key) {
        final ConfigValue value = running().getConfigValue(key);
        return Optional.ofNullable(value.getConfigSourceOrdinal() == ENV_ORDINAL ? null : value.getValue());
    }

    private static SmallRyeConfig running() {
        return ConfigProvider.getConfig().unwrap(SmallRyeConfig.class);
    }

    /**
     * Applies the changes to the file.
     *
     * @param seen the snapshot the changes were made against; the save is refused if the file has changed since
     * @param by   who asked, for the log
     */
    public synchronized void save(final Snapshot seen, final Collection<Change> changes, final String by)
            throws IOException, SettingsException {
        checkUnchanged(seen);
        final EnvFile next = EnvFile.parse(seen.text());
        for (final Change c : changes) {
            if (c.value() == null) {
                next.remove(c.key());
            } else {
                next.set(c.key(), c.value());
            }
        }
        final Map<String, String> literals = new HashMap<>();
        changes.stream().filter(c -> c.value() != null && c.literal() && c.value().contains("$")).forEach(c -> {
            next.set(c.key(), escapeReferences(c.value()));
            literals.put(c.key(), c.value());
        });
        write(seen, next.render(), literals);
        // Names only: values include access codes and tokens
        Log.infof("Settings: %s changed %s", by, changes.stream().map(Change::key).sorted().toList());
    }

    public synchronized void restore(final Snapshot seen, final Backup backup, final String by) throws IOException, SettingsException {
        checkUnchanged(seen);
        write(seen, Files.readString(backup.path(), StandardCharsets.UTF_8), Map.of());
        Log.infof("Settings: %s went back to %s", by, backup.path().getFileName());
    }

    /** One option as it is in an earlier version of the file. */
    public Optional<String> valueIn(final Backup backup, final String key) throws IOException {
        return EnvFile.parse(Files.readString(backup.path(), StandardCharsets.UTF_8)).get(key);
    }

    private void checkUnchanged(final Snapshot seen) throws IOException, SettingsException {
        if (!read().text().equals(seen.text())) {
            throw new SettingsException("The settings file was changed somewhere else since you opened this page. "
                    + "Nothing was saved. Reload the page and make your changes again.");
        }
    }

    /** Newest first. */
    public List<Backup> backups() throws IOException {
        try (Stream<Path> files = Files.list(path.getParent())) {
            return files.filter(p -> p.getFileName().toString().startsWith(BACKUP_PREFIX))
                    .flatMap(p -> backupTime(p).map(t -> new Backup(p, t)).stream())
                    .sorted(Comparator.comparing(Backup::time).reversed())
                    .toList();
        }
    }

    private static Optional<LocalDateTime> backupTime(final Path p) {
        try {
            return Optional.of(LocalDateTime.parse(p.getFileName().toString().substring(BACKUP_PREFIX.length()), BACKUP_TIME));
        } catch (java.time.DateTimeException ex) {
            return Optional.empty();
        }
    }

    private void write(final Snapshot seen, final String text, final Map<String, String> literals) throws IOException, SettingsException {
        final Path target = Files.exists(path) ? path.toRealPath() : path;
        final Path candidate = target.resolveSibling(".env.new");
        Files.deleteIfExists(candidate);
        create(candidate, target);
        try {
            Files.writeString(candidate, text, StandardCharsets.UTF_8);
            final List<String> before = Files.exists(target) ? problems(target, Map.of()) : List.of();
            if (!before.isEmpty()) {
                Log.warnf("Settings: already wrong in the file the app started with: %s", before);
            }
            // Only what this change breaks: a quirk the app already runs with must not block every other save
            final List<String> problems = problems(candidate, literals).stream().filter(p -> !before.contains(p)).toList();
            if (!problems.isEmpty()) {
                throw new SettingsException("Nothing was saved. " + String.join(" ", problems));
            }
            if (Files.exists(target)) {
                Files.copy(target, path.resolveSibling(BACKUP_PREFIX + BACKUP_TIME.format(LocalDateTime.now())),
                        StandardCopyOption.COPY_ATTRIBUTES);
            }
            replace(candidate, target, text);
        } finally {
            Files.deleteIfExists(candidate);
        }
        redactor.reload();
        for (final Backup old : backups().stream().skip(KEEP_BACKUPS).toList()) {
            Files.deleteIfExists(old.path());
        }
    }

    /** An empty file with the permissions of the one it will replace, before any secret goes into it. */
    private static void create(final Path file, final Path like) throws IOException {
        Files.createFile(file);
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(file, Files.exists(like) ? Files.getPosixFilePermissions(like)
                    : PosixFilePermissions.fromString("rw-------"));
        }
    }

    private static void replace(final Path candidate, final Path target, final String text) throws IOException {
        try {
            Files.move(candidate, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            // A .env mounted into a container as a single file can be written but not replaced
            Log.debugf("Settings: %s can't be replaced (%s), writing into it", target, ex.getMessage());
            Files.writeString(target, text, StandardCharsets.UTF_8);
        }
    }

    // ---- Would the app start with it? ----

    /** Everything wrong with a settings file, in words for the page. Empty when the app would start with it. */
    static List<String> problems(final Path env, final Map<String, String> literals) {
        final SmallRyeConfig candidate;
        try {
            candidate = builder(env).build();
        } catch (RuntimeException ex) {
            return List.of("The settings can't be read: " + ex.getMessage() + ".");
        }
        final List<String> result = new ArrayList<>();
        literals.forEach((key, value) -> {
            if (!value.equals(candidate.getConfigValue(key).getValue())) {
                result.add("%s has a $ in a place the settings file can't hold.".formatted(nameOf(key)));
            }
        });
        checkValues(candidate, result);
        try {
            checkEntries(load(env),
                    EnvFile.parse(Files.readString(env, StandardCharsets.UTF_8)), result);
        } catch (IOException ex) {
            result.add("The settings can't be read: " + ex.getMessage() + ".");
        } catch (ConfigValidationException ex) {
            final List<String> refused = new ArrayList<>();
            for (int i = 0; i < ex.getProblemCount(); i++) {
                refused.add(refusal(ex.getProblem(i).getMessage()));
            }
            // The library reports a value the checks above have explained better; its own words come only without them
            refused.stream().filter(r -> result.isEmpty() || r.endsWith(REQUIRED)).forEach(result::add);
        }
        return result;
    }

    /** What the app would run with. */
    static BambuConfig load(final Path env) {
        return builder(env).withMapping(BambuConfig.class).build().getConfigMapping(BambuConfig.class);
    }

    private static SmallRyeConfigBuilder builder(final Path env) {
        return new SmallRyeConfigBuilder()
                .addDefaultInterceptors()
                .addDiscoveredConverters()
                // Not addSystemSources(): that also reads the current .env, which would hide everything a save takes out
                .withSources(new SysPropConfigSource(), new EnvConfigSource(System.getenv(), 300))
                .withSources(new DotEnvConfigSourceProvider(env.toUri().toString()).getConfigSources(EnvSettingsService.class.getClassLoader()))
                .withDefaultValue(SmallRyeConfig.SMALLRYE_CONFIG_MAPPING_VALIDATE_UNKNOWN, "false");
    }

    /** The library's message in the page's words, and without the value, which it quotes. */
    private static String refusal(final String message) {
        final Matcher m = CONFIG_PROPERTY.matcher(message);
        if (!m.find()) {
            return "The app couldn't start with these settings.";
        }
        return nameOf(m.group(1)) + (message.contains("required") ? REQUIRED : " has a value the app can't use.");
    }

    private static void checkValues(final SmallRyeConfig candidate, final List<String> result) {
        for (final String key : new TreeSet<>(names(candidate))) {
            final Optional<SettingsCatalog.Setting> setting = SettingsCatalog.find(key);
            if (setting.isEmpty()) {
                continue;
            }
            final ConfigValue found = candidate.getConfigValue(key);
            final String value = found.getValue();
            if (value == null && found.getRawValue() != null && found.getRawValue().contains("${")) {
                result.add("%s refers to something that isn't set.".formatted(nameOf(key)));
            }
            if (value == null || value.isBlank()) {
                continue;
            }
            valueProblem(key, setting.get(), value, candidate).ifPresent(p -> result.add(nameOf(key) + " " + p));
        }
    }

    /** Whether a key in the file, which may be spelled as an environment variable, is this option. */
    public static boolean sameKey(final String fileKey, final String key) {
        return EnvFile.same(fileKey, key);
    }

    private static List<String> names(final SmallRyeConfig config) {
        final List<String> result = new ArrayList<>();
        config.getPropertyNames().forEach(result::add);
        return result;
    }

    private static Optional<String> valueProblem(final String key, final SettingsCatalog.Setting s, final String value,
            final SmallRyeConfig candidate) {
        switch (s.kind()) {
            case CHOICE -> {
                if (!s.choices().contains(value.toLowerCase())) {
                    return Optional.of("must be one of %s.".formatted(String.join(", ", s.choices())));
                }
            }
            case TOGGLE -> {
                if (!Set.of("true", "false", "yes", "no", "on", "off", "1", "0", "y", "n", "t", "f").contains(value.toLowerCase())) {
                    return Optional.of("must be true or false.");
                }
            }
            case WHOLE_NUMBER -> {
                final Optional<BigDecimal> number = number(value);
                final boolean port = key.endsWith("port");
                if (key.equals(SettingsCatalog.CLEAR_CONFIDENCE) && (number.isEmpty() || !value.strip().matches("[0-9]{1,2}|100"))) {
                    return Optional.of("must be a whole number from 0 to 100.");
                }
                if (number.isEmpty() || number.get().stripTrailingZeros().scale() > 0 || number.get().signum() < 0
                        || port && (number.get().signum() == 0 || number.get().compareTo(BigDecimal.valueOf(65535)) > 0)) {
                    return Optional.of(port ? "must be a port number from 1 to 65535." : "must be a whole number, 0 or more.");
                }
            }
            case NUMBER -> {
                final Optional<BigDecimal> number = number(value);
                if (number.isEmpty() || number.get().signum() < 0) {
                    return Optional.of("must be a number, 0 or more.");
                }
                if (key.startsWith("bambu.bed-diff.") && number.get().compareTo(BigDecimal.ONE) > 0) {
                    return Optional.of("must be between 0 and 1.");
                }
            }
            case TIME_ZONE -> {
                if (FarmTimeZone.parse(value).isEmpty()) {
                    return Optional.of("must be a time zone such as America/New_York.");
                }
            }
            case DURATION -> {
                final Duration d;
                try {
                    d = candidate.getValue(key, Duration.class);
                } catch (RuntimeException ex) {
                    return Optional.of("must be a time such as 30s, 5m or 1h.");
                }
                if (d.isNegative() || AT_LEAST_A_SECOND.contains(key) && d.toSeconds() < 1) {
                    return Optional.of("must be at least %s.".formatted(d.isNegative() ? "0s" : "1s"));
                }
            }
            default -> {
                return textProblem(key, value);
            }
        }
        return Optional.empty();
    }

    private static Optional<BigDecimal> number(final String value) {
        try {
            return Optional.of(new BigDecimal(value.strip()));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    private static Optional<String> textProblem(final String key, final String value) {
        if (key.equals("bambu.digest-cron") && !Set.of("off", "disabled").contains(value.toLowerCase())) {
            try {
                new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.QUARTZ)).parse(value).validate();
            } catch (IllegalArgumentException ex) {
                return Optional.of("isn't a Quartz schedule. For 7 AM every day, use 0 0 7 * * ?");
            }
        }
        if (key.equals("quarkus.http.limits.max-body-size") && !value.matches("(?i)[0-9]+[kmgt]?")) {
            return Optional.of("must be a size such as 200M or 1G.");
        }
        if (key.endsWith("level") && !value.matches("(?i)off|fatal|error|severe|warn|warning|info|config|debug|fine|finer|finest|trace|all")) {
            return Optional.of("must be a log level such as INFO or DEBUG.");
        }
        if (key.endsWith("url") || key.endsWith("redirect-uri") || key.endsWith(".tasmota")) {
            // {id} in an order link isn't legal in an address, and isn't there once the link is made
            final String address = value.replace("{id}", "1");
            if (!address.startsWith("/") && !address.matches("[A-Za-z][A-Za-z0-9+.-]*://\\S+")) {
                return Optional.of("must be a full address, starting with something like http://");
            }
        }
        if (key.endsWith("desktop.token") && value.length() < 24) {
            return Optional.of("must be at least 24 characters.");
        }
        return Optional.empty();
    }

    private static void checkEntries(final BambuConfig config, final EnvFile file, final List<String> result) {
        duplicates(config.printers().keySet().stream().map(String::toLowerCase))
                .forEach(id -> result.add("Two printers have the ID %s.".formatted(id)));
        duplicates(config.printers().entrySet().stream().map(e -> e.getValue().name().orElse(e.getKey())))
                .forEach(name -> result.add("Two printers are named %s.".formatted(name)));
        duplicates(config.printers().values().stream().map(p -> p.deviceId().toUpperCase()))
                .forEach(serial -> result.add("Two printers have the serial number %s.".formatted(serial)));
        // From the file: the config library lists a user with capitals in the name a second time, in lower case
        duplicates(SettingsCatalog.ids(file, SettingsCatalog.USERS).stream().map(String::toLowerCase))
                .forEach(name -> result.add("Two users are named %s.".formatted(name)));
        if (!config.autoLogin() && config.users().values().stream().noneMatch(u -> SystemRoles.ROLE_ADMIN.equals(u.role()))) {
            result.add("At least one user must be an admin, or nobody could change the settings.");
        }
    }

    private static List<String> duplicates(final Stream<String> values) {
        return values.collect(Collectors.groupingBy(v -> v, Collectors.counting())).entrySet().stream()
                .filter(e -> e.getValue() > 1).map(Map.Entry::getKey).sorted().toList();
    }

    /** "Etsy: Shop ID", or "printer1: IP address". */
    static String nameOf(final String key) {
        return SettingsCatalog.find(key).map(s -> {
            final String entry = SettingsCatalog.entryId(key, SettingsCatalog.PRINTERS)
                    .or(() -> SettingsCatalog.entryId(key, SettingsCatalog.USERS)).orElse(s.group().label());
            return entry + ": " + s.label();
        }).orElse(key);
    }

    /** Only where it's needed, so a bcrypt password ($2a$12$...) stays readable: in a value, $$ stands for one $. */
    static String escapeReferences(final String value) {
        return value.contains("${") || value.contains("$$") ? value.replace("$", "$$") : value;
    }

    // ---- Restart ----

    public Restart restartMode() {
        if (Boolean.getBoolean("bambufarm.launcher")) {
            return Restart.LAUNCHER;
        }
        return Files.exists(Path.of("/.dockerenv")) ? Restart.CONTAINER : Restart.BY_HAND;
    }

    public void restart(final String by) {
        if (restartMode() == Restart.BY_HAND) {
            throw new IllegalStateException("nothing here would start the app again");
        }
        Log.infof("Settings: %s restarted the app to use the saved settings", by);
        Quarkus.asyncExit(RESTART_CODE);
    }
}
