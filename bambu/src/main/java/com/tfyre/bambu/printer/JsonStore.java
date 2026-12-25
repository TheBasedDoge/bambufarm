package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.logging.Log;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Writes and reads the app's JSON state files so that neither a crash nor a damaged file costs the data in them.
 * <p>
 * Writing straight over the live file left a half-written file whenever the app was stopped mid-write, and the
 * next start read nothing from it - then saved its now-empty list over it. Here a save goes to a temporary file
 * first, is read back, and only then replaces the live file; the version it replaces is kept beside it as
 * {@code <name>.prev}. A load that can't parse the live file copies it aside as {@code <name>.damaged-<time>}
 * (so nothing that follows can overwrite it) and falls back to {@code .prev}.
 */
public final class JsonStore {

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /** What a load found. {@code problem} is null for a clean load and says what happened otherwise. */
    record Loaded<T>(T value, String problem) {
    }

    /** Parses one JSON tree into the stored shape. */
    @FunctionalInterface
    interface Parser<T> {

        T parse(JsonNode node) throws IOException;
    }

    private static final java.util.Map<Path, Object> LOCKS = new java.util.concurrent.ConcurrentHashMap<>();

    private JsonStore() {
    }

    static Path prev(final Path path) {
        return path.resolveSibling(path.getFileName() + ".prev");
    }

    /** True when there is anything to load: the live file, or the previous version a crash left on its own. */
    static boolean exists(final Path path) {
        return Files.exists(path) || Files.exists(prev(path));
    }

    public static void write(final ObjectMapper mapper, final Path path, final Object value) throws IOException {
        write(mapper, path, value, true);
    }

    static void write(final ObjectMapper mapper, final Path path, final Object value, final boolean pretty) throws IOException {
        final Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        // One save of a file at a time: two would share the temporary file.
        synchronized (LOCKS.computeIfAbsent(path, p -> new Object())) {
            (pretty ? mapper.writerWithDefaultPrettyPrinter() : mapper.writer()).writeValue(tmp.toFile(), value);
            // Read it back: a full disk or an interrupted write must never become the live file.
            mapper.readTree(tmp.toFile());
            if (Files.exists(path)) {
                // A copy, so there is no moment without a live file: a load that looks only at that would start from nothing.
                Files.copy(path, prev(path), StandardCopyOption.REPLACE_EXISTING);
            }
            move(tmp, path);
        }
    }

    private static void move(final Path from, final Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static <T> Loaded<T> read(final ObjectMapper mapper, final Path path, final TypeReference<T> type) throws IOException {
        return read(mapper, path, node -> mapper.convertValue(node, type));
    }

    static <T> Loaded<T> read(final ObjectMapper mapper, final Path path, final Class<T> type) throws IOException {
        return read(mapper, path, node -> mapper.convertValue(node, type));
    }

    /**
     * Loads {@code path}, falling back to its previous version when it is missing or can't be parsed.
     *
     * @return the value (null when there is no file at all) and what went wrong, if anything
     * @throws IOException when neither the file nor its previous version can be read; the damaged file has
     *                     already been copied aside by then, so saving afresh over it loses nothing
     */
    static <T> Loaded<T> read(final ObjectMapper mapper, final Path path, final Parser<T> parser) throws IOException {
        final Path prev = prev(path);
        String problem = null;
        if (Files.exists(path)) {
            try {
                return new Loaded<>(parse(mapper, path, parser), null);
            } catch (IOException | IllegalArgumentException ex) {
                final Path kept = path.resolveSibling(path.getFileName() + ".damaged-" + LocalDateTime.now().format(STAMP));
                Files.copy(path, kept, StandardCopyOption.REPLACE_EXISTING);
                problem = "%s could not be read (%s) - it was kept as %s".formatted(path.getFileName(),
                        firstLine(ex.getMessage()), kept.getFileName());
                Log.errorf("JsonStore: %s", problem);
            }
        } else if (!Files.exists(prev)) {
            return new Loaded<>(null, null);
        } else {
            problem = "%s was missing (the app stopped mid-save)".formatted(path.getFileName());
            Log.warnf("JsonStore: %s - loading %s", problem, prev.getFileName());
        }
        if (!Files.exists(prev)) {
            throw new IOException(problem + ", and there is no previous version to fall back on");
        }
        try {
            final T value = parse(mapper, prev, parser);
            problem += "; the previous version (%s) was loaded instead".formatted(prev.getFileName());
            Log.warnf("JsonStore: %s", problem);
            return new Loaded<>(value, problem);
        } catch (IOException | IllegalArgumentException ex) {
            throw new IOException(problem + ", and the previous version can't be read either: " + firstLine(ex.getMessage()), ex);
        }
    }

    private static <T> T parse(final ObjectMapper mapper, final Path file, final Parser<T> parser) throws IOException {
        final JsonNode node = mapper.readTree(file.toFile());
        if (node == null || node.isMissingNode()) {
            throw new IOException("the file is empty");
        }
        return parser.parse(node);
    }

    private static String firstLine(final String s) {
        if (s == null) {
            return "unknown error";
        }
        final int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }
}
