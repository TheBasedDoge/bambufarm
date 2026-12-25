package com.tfyre.bambu.mcp;

import com.tfyre.bambu.printer.LibraryService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** start_print's file search and tray choice - the parts that decide what gets printed where. */
@DisplayName("start_print helpers")
class PrintToolsTest {

    private static LibraryService.Part part(final String title, final String p1, final String h2d) {
        final Map<String, com.tfyre.bambu.printer.PartCatalog.Slice> slices = new java.util.LinkedHashMap<>();
        if (p1 != null) {
            slices.put("p1", new com.tfyre.bambu.printer.PartCatalog.Slice(p1, 1, 1));
        }
        if (h2d != null) {
            slices.put("h2d", new com.tfyre.bambu.printer.PartCatalog.Slice(h2d, 1, 1));
        }
        final String primary = p1 != null ? "p1" : "h2d";
        return new LibraryService.Part(slices.get(primary).path() + "|1", title, "", primary, slices, null, List.of(), 0, 0, null, null);
    }

    private static final List<LibraryService.Part> LIB = List.of(
            part("Mini Organizer Insert", "Mini_Organizer_Insert.gcode.3mf", null),
            part("Bird House Mini Roof", "Bird House Mini Roof.gcode.3mf", null),
            part("Garden Hose Hook", "Garden_Hose_Hook.gcode.3mf", null),
            part("Garden Tall Hose Hook", "Garden_Tall_Hose_Hook.3mf", null),
            part("Balcony Planter Base", null, "Balcony_Planter_Base_H2D.gcode.3mf"));

    @Test
    void everyWordMustMatch() {
        assertEquals(List.of("Mini Organizer Insert"), titles(PrintTools.findParts(LIB, "mini organizer")));
        assertEquals(List.of("Mini Organizer Insert"), titles(PrintTools.findParts(LIB, "Mini_Organizer")));
        assertEquals(2, PrintTools.findParts(LIB, "mini").size());
        assertEquals(List.of("Balcony Planter Base"), titles(PrintTools.findParts(LIB, "planter")));
        assertTrue(PrintTools.findParts(LIB, "garage").isEmpty());
        assertTrue(PrintTools.findParts(LIB, " ").isEmpty());
    }

    @Test
    void exactTitleWinsOverLongerMatches() {
        // "Garden Hose Hook" is also contained in "Garden Tall Hose Hook" word-wise
        assertEquals(List.of("Garden Hose Hook"), titles(PrintTools.findParts(LIB, "garden hose hook")));
    }

    @Test
    void trayFollowsTheMaterial() {
        final Map<Integer, String> trays = Map.of(0, "PETG", 1, "ASA", 2, "PETG", 254, "TPU");
        assertArrayEquals(new int[] {0, 0}, PrintTools.pickTray(trays, "PETG", 1).orElseThrow()); // active is ASA
        assertArrayEquals(new int[] {2, 2}, PrintTools.pickTray(trays, "PETG", 2).orElseThrow()); // active is PETG
        assertArrayEquals(new int[] {1, 1}, PrintTools.pickTray(trays, "asa", -1).orElseThrow());
        assertEquals(Optional.empty(), PrintTools.pickTray(trays, "PLA", 0));
        // AMS HT: telemetry key 512 is tray number 128
        assertArrayEquals(new int[] {128, 512}, PrintTools.pickTray(Map.of(512, "HIPS"), "HIPS", -1).orElseThrow());
    }

    @Test
    void trayNames() {
        assertEquals(Optional.of(0), PrintTools.parseTray("a1"));
        assertEquals(Optional.of(15), PrintTools.parseTray("D4"));
        assertEquals(Optional.of(128), PrintTools.parseTray("HT1"));
        assertEquals(Optional.of(254), PrintTools.parseTray("ext"));
        assertEquals(Optional.empty(), PrintTools.parseTray("E1"));
        assertEquals(512, PrintTools.telemetryKey(128));
        assertEquals(3, PrintTools.telemetryKey(3));
    }

    @Test
    void firstMaterialOfAMix() {
        assertEquals("PETG", PrintTools.firstMaterial("PETG + PLA"));
        assertEquals("ASA", PrintTools.firstMaterial("asa"));
        assertEquals("", PrintTools.firstMaterial(null));
    }

    private static List<String> titles(final List<LibraryService.Part> parts) {
        return parts.stream().map(LibraryService.Part::title).toList();
    }
}
