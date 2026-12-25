package com.tfyre.bambu.settings;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * The text of a {@code .env} file, edited in place: comments, blank lines, ordering, line endings and keys nobody
 * here knows about all survive. Quarkus reads the file as a Java properties file, so this does too - each entry is
 * parsed by {@link Properties} itself rather than by a second opinion on what its escapes mean.
 */
public final class EnvFile {

    /** One entry or one comment/blank line, with the line ending it came with; {@code key} is null for the latter. */
    private record Chunk(String text, String key, String value) {
    }

    private static final Pattern LINE = Pattern.compile("[^\\r\\n]*(?:\\r\\n|\\r|\\n|$)");

    private final List<Chunk> chunks;

    private EnvFile(final List<Chunk> chunks) {
        this.chunks = chunks;
    }

    public static EnvFile parse(final String text) {
        final List<String> lines = LINE.matcher(text).results().map(MatchResult::group).filter(l -> !l.isEmpty()).toList();
        final List<Chunk> result = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            if (isCommentOrBlank(lines.get(i))) {
                result.add(new Chunk(lines.get(i), null, null));
                continue;
            }
            final StringBuilder sb = new StringBuilder(lines.get(i));
            while (continues(lines.get(i)) && i + 1 < lines.size()) {
                sb.append(lines.get(++i));
            }
            result.add(entry(sb.toString()));
        }
        return new EnvFile(result);
    }

    private static String ending(final String text) {
        return text.endsWith("\r\n") ? "\r\n" : text.endsWith("\n") || text.endsWith("\r") ? text.substring(text.length() - 1) : "";
    }

    private static boolean isCommentOrBlank(final String line) {
        final String s = line.stripLeading();
        return s.isEmpty() || s.startsWith("#") || s.startsWith("!");
    }

    private static boolean continues(final String text) {
        final String line = text.substring(0, text.length() - ending(text).length());
        int slashes = 0;
        for (int i = line.length() - 1; i >= 0 && line.charAt(i) == '\\'; i--) {
            slashes++;
        }
        return slashes % 2 == 1;
    }

    private static Chunk entry(final String text) {
        final Properties p = new Properties();
        try {
            p.load(new StringReader(text));
        } catch (IOException | IllegalArgumentException ex) {
            // A malformed unicode escape. The app cannot have started with it; keep the line, touch nothing.
            return new Chunk(text, null, null);
        }
        return p.stringPropertyNames().stream().findFirst()
                .map(k -> new Chunk(text, k, p.getProperty(k)))
                .orElseGet(() -> new Chunk(text, null, null));
    }

    /** {@code bambu.dark-mode} as an environment variable name, which the file may use instead. */
    static String envName(final String key) {
        return key.replaceAll("[^A-Za-z0-9]", "_").toUpperCase();
    }

    static boolean same(final String fileKey, final String key) {
        return fileKey != null && (fileKey.equals(key) || fileKey.equals(envName(key)));
    }

    /** The value as written, with {@code ${...}} references left alone. The last of several duplicates counts. */
    public Optional<String> get(final String key) {
        final int i = lastIndexOf(key);
        return i < 0 ? Optional.empty() : Optional.of(chunks.get(i).value());
    }

    private int lastIndexOf(final String key) {
        for (int i = chunks.size() - 1; i >= 0; i--) {
            if (same(chunks.get(i).key(), key)) {
                return i;
            }
        }
        return -1;
    }

    /** Every entry, in file order. */
    public Map<String, String> entries() {
        final Map<String, String> result = new LinkedHashMap<>();
        chunks.stream().filter(c -> c.key() != null).forEach(c -> result.put(c.key(), c.value()));
        return result;
    }

    public void set(final String key, final String value) {
        final int i = lastIndexOf(key);
        if (i >= 0) {
            final Chunk old = chunks.get(i);
            chunks.set(i, new Chunk(line(old.key(), value) + ending(old.text()), old.key(), value));
            return;
        }
        final int at = insertAt(key);
        if (at > 0 && ending(chunks.get(at - 1).text()).isEmpty()) {
            // The file's last line has no line ending; without one the two would run together
            final Chunk last = chunks.get(at - 1);
            chunks.set(at - 1, new Chunk(last.text() + "\n", last.key(), last.value()));
        }
        chunks.add(at, new Chunk(line(key, value) + "\n", key, value));
    }

    private static String line(final String key, final String value) {
        return escapeKey(key) + "=" + escapeValue(value);
    }

    public void remove(final String key) {
        chunks.removeIf(c -> same(c.key(), key));
    }

    /** After the last entry sharing the longest dotted prefix, so a printer's lines stay together; else the end. */
    private int insertAt(final String key) {
        int best = chunks.size();
        int bestLength = "bambu.".length();
        for (int i = 0; i < chunks.size(); i++) {
            final String other = chunks.get(i).key();
            if (other == null) {
                continue;
            }
            final int length = commonPrefix(key, other);
            if (length > bestLength || length == bestLength && best < chunks.size()) {
                best = i + 1;
                bestLength = length;
            }
        }
        return best;
    }

    private static int commonPrefix(final String a, final String b) {
        int result = 0;
        for (int i = 0; i < Math.min(a.length(), b.length()) && a.charAt(i) == b.charAt(i); i++) {
            if (a.charAt(i) == '.') {
                result = i + 1;
            }
        }
        return result;
    }

    private static String escapeKey(final String key) {
        return key.replaceAll("([\\\\ :=#!])", "\\\\$1");
    }

    private static String escapeValue(final String value) {
        final String s = value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
        return s.startsWith(" ") ? "\\" + s : s;
    }

    public String render() {
        final StringBuilder sb = new StringBuilder();
        chunks.forEach(c -> sb.append(c.text()));
        return sb.toString();
    }
}
