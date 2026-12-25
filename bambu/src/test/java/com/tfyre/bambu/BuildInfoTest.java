package com.tfyre.bambu;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.ZoneId;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class BuildInfoTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private static List<String> lines(final String commit, final String built, final String version) {
        final Properties p = new Properties();
        if (commit != null) {
            p.setProperty("commit", commit);
        }
        if (built != null) {
            p.setProperty("built", built);
        }
        return BuildInfo.of(p, version).lines(NEW_YORK);
    }

    @Test
    void theFarmShowsItsCommitAndTheTimeInItsOwnZone() {
        assertEquals(List.of("Build 0bc4ef4", "Dec 25, 1:58 PM"), lines("0bc4ef4", "2026-12-25T18:58:00Z", ""));
        assertEquals("Build 0bc4ef4+", lines("0bc4ef4+", "2026-12-25T18:58:00Z", "").get(0));
    }

    @Test
    void theWindowsInstallShowsItsVersionFirst() {
        assertEquals(List.of("Version 2026.12.25.2", "Build 0bc4ef4", "Dec 25, 1:58 PM"),
                lines("0bc4ef4", "2026-12-25T18:58:00Z", "2026.12.25.2"));
    }

    @Test
    void whatIsNotKnownIsLeftOut() {
        assertEquals(List.of("Built Dec 25, 1:58 PM"), lines("${build.commit}", "2026-12-25T18:58:00Z", ""));
        assertEquals(List.of("Development build"), lines(null, null, ""));
    }
}
