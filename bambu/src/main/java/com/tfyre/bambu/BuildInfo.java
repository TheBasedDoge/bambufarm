package com.tfyre.bambu;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Which build of the app is running. The production build writes the git commit and the time into the jar
 * ({@code bambufarm-build.properties}, see pom.xml), so it is right however the jar got to where it runs. The Windows
 * launcher adds its own version ({@code -Dbambufarm.version}).
 *
 * @param version the Windows installer's version, or empty
 * @param commit  short git commit, with a {@code +} when files were changed after it; empty when not known
 * @param built   when the jar was built, or null
 */
public record BuildInfo(String version, String commit, Instant built) {

    private static final DateTimeFormatter SHOWN = DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.ENGLISH);
    private static final BuildInfo CURRENT = load();

    public static BuildInfo current() {
        return CURRENT;
    }

    private static BuildInfo load() {
        final Properties p = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream("/bambufarm-build.properties")) {
            if (in != null) {
                p.load(in);
            }
        } catch (IOException | IllegalArgumentException ex) {
            p.clear(); // only a label: never a reason not to start
        }
        return of(p, System.getProperty("bambufarm.version", ""));
    }

    static BuildInfo of(final Properties p, final String version) {
        final String commit = p.getProperty("commit", "").strip();
        Instant built = null;
        try {
            built = Instant.parse(p.getProperty("built", "").strip());
        } catch (DateTimeParseException ex) {
            // not known
        }
        // Without git the build leaves the placeholder in
        return new BuildInfo(version.strip(), commit.matches("[0-9a-f]{7,40}\\+?") ? commit : "", built);
    }

    /** The lines under Logout: "Version 2026.12.25.2" (Windows only), "Build 0bc4ef4", "Dec 25, 1:58 PM". */
    public List<String> lines(final ZoneId zone) {
        final java.util.ArrayList<String> out = new java.util.ArrayList<>();
        if (!version.isEmpty()) {
            out.add("Version " + version);
        }
        if (!commit.isEmpty()) {
            out.add("Build " + commit);
        }
        if (built != null) {
            out.add((commit.isEmpty() ? "Built " : "") + SHOWN.format(built.atZone(zone)));
        }
        return out.isEmpty() ? List.of("Development build") : List.copyOf(out);
    }
}
