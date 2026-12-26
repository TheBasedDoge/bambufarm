package com.tfyre.bambu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FarmTimeZoneTest {

    @TempDir
    Path dir;

    @Test
    void theFileCountsUnlessSomethingWinsOverIt() throws IOException {
        final Path env = Files.writeString(dir.resolve(".env"), "bambu.dark-mode=true\nbambu.time-zone = Europe/Berlin \n");
        final Properties properties = new Properties();
        assertEquals(Optional.of("Europe/Berlin"), FarmTimeZone.configured(properties, Map.of(), env));
        assertEquals(Optional.of("UTC"), FarmTimeZone.configured(properties, Map.of("BAMBU_TIME_ZONE", "UTC"), env));
        properties.setProperty("bambu.time-zone", "Asia/Tokyo");
        assertEquals(Optional.of("Asia/Tokyo"), FarmTimeZone.configured(properties, Map.of("BAMBU_TIME_ZONE", "UTC"), env));
    }

    @Test
    void withoutItNothingChanges() throws IOException {
        assertEquals(Optional.empty(), FarmTimeZone.configured(new Properties(), Map.of(), dir.resolve("none")));
        assertEquals(Optional.empty(), FarmTimeZone.configured(new Properties(), Map.of(), Files.writeString(dir.resolve(".env"), "bambu.time-zone=\n")));
    }

    @Test
    void knowsPlacesAndRefusesNonsense() {
        assertEquals(Optional.of(ZoneId.of("America/New_York")), FarmTimeZone.parse(" America/New_York "));
        assertEquals(Optional.empty(), FarmTimeZone.parse("New York"));
        assertEquals(Optional.empty(), FarmTimeZone.parse("${ZONE}"));
        assertTrue(FarmTimeZone.choices().contains("America/New_York"));
        assertEquals("UTC", FarmTimeZone.choices().getFirst());
    }
}
