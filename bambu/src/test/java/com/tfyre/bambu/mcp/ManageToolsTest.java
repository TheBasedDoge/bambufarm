package com.tfyre.bambu.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.printer.Filament;
import com.tfyre.bambu.printer.FilamentType;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ManageToolsTest {

    @Test
    void traysParseInFilamentOrder() {
        assertEquals(Optional.of(List.of(1, 128)), ManageTools.parseTrays("A2,HT1"));
        assertEquals(Optional.of(List.of(1, 128)), ManageTools.parseTrays(" a2 + ht1 "));
        assertEquals(Optional.of(List.of(254)), ManageTools.parseTrays("Ext"));
        assertTrue(ManageTools.parseTrays("A2,Z9").isEmpty());
    }

    @Test
    void trayNumbersBecomeAmsAndTray() {
        assertArrayEquals(new int[] {0, 1}, ManageTools.amsAndTray(1));
        assertArrayEquals(new int[] {1, 2}, ManageTools.amsAndTray(6));
        assertArrayEquals(new int[] {128, 0}, ManageTools.amsAndTray(128));
        assertArrayEquals(new int[] {255, 254}, ManageTools.amsAndTray(254));
        assertEquals(Optional.of(128), ManageTools.amsId("HT1"));
        assertEquals(Optional.of(1), ManageTools.amsId("b"));
    }

    @Test
    void filamentsResolveByTypeNameOrCode() {
        assertEquals(Optional.of(Filament.GENERIC_ASA), ManageTools.resolveFilament("asa"));
        assertEquals(Optional.of(Filament.GENERIC_HIPS), ManageTools.resolveFilament("HIPS"));
        assertEquals(Optional.of(Filament.BAMBU_PETG_HF), ManageTools.resolveFilament("Bambu PETG HF"));
        assertEquals(Optional.of(Filament.POLYLITE_ASA), ManageTools.resolveFilament("GFB61"));
        assertEquals(Optional.of(Filament.GENERIC_PETC_CF), ManageTools.resolveFilament("petg cf"));
        assertTrue(ManageTools.resolveFilament("unobtainium").isEmpty());
    }

    @Test
    void coloursAndTemps() {
        assertEquals(Optional.of("161616FF"), ManageTools.trayColour("#161616"));
        assertEquals(Optional.of("1A1A1AFF"), ManageTools.trayColour("black"));
        assertTrue(ManageTools.trayColour("sparkly").isEmpty());
        assertArrayEquals(new int[] {240, 270}, ManageTools.temps(FilamentType.ASA, 0, 0));
        assertArrayEquals(new int[] {250, 270}, ManageTools.temps(FilamentType.ASA, 250, 0));
    }

    @Test
    void aQueuedJobIsFoundByNameNotJustPlace() {
        final java.util.List<String> q = List.of("_Desk/Desk_V2_Organizer.gcode.3mf", "Mini_Organizer_Insert.gcode.3mf", "Mini_Organizer_Insert.gcode.3mf");
        assertEquals(List.of(0), ManageTools.matching(q, "desk v2", 0));
        assertEquals(List.of(1, 2), ManageTools.matching(q, "mini", 0));
        assertEquals(List.of(2), ManageTools.matching(q, "mini", 3));
        assertEquals(List.of(), ManageTools.matching(q, "mini", 1), "the queue moved: place 1 is another job now");
        assertEquals(List.of(), ManageTools.matching(q, " ", 1), "a place alone is not enough");
    }

    @Test
    void trayListFollowsTheSlicersFilamentNumbers() {
        assertEquals(List.of(1, 128), PrintTools.byFilamentNumber(List.of(1, 2), List.of(1, 128)));
        assertEquals(List.of(1, 1, 128), PrintTools.byFilamentNumber(List.of(1, 3), List.of(1, 128)));
        assertEquals(List.of(1, 3, 128), PrintTools.byFilamentNumber(List.of(1, 2, 3), List.of(1, 3, 128)));
    }

    private static com.tfyre.bambu.printer.MappingPart part(final Integer tray, final String colour, final Integer... extra) {
        return new com.tfyre.bambu.printer.MappingPart(com.tfyre.bambu.printer.GcodeSource.LIBRARY, "x.3mf", 1, 1, tray, "ASA", colour,
                null, null, List.of(extra));
    }

    @Test
    void mappingsCountOnlyWhereTheyAgree() {
        final PrintTools.Mapped same = PrintTools.mapped(List.of(part(1, "Black", 128), part(1, "Black", 128)));
        assertEquals(List.of(1, 128), same.trays());
        assertEquals("Black", same.colour().label());
        final PrintTools.Mapped differ = PrintTools.mapped(List.of(part(1, "Black"), part(1, "Red")));
        assertEquals(1, differ.trays().get(0));
        assertEquals(null, differ.colour());
        assertEquals(List.of(), PrintTools.mapped(List.of()).trays());
        assertEquals(null, PrintTools.mapped(List.of(part(null, "Black", 128))).trays().get(0), "no first tray named");
    }

    @Test
    void theMappedColourPicksTheTray() {
        final java.util.Map<Integer, String> types = java.util.Map.of(1, "ASA", 3, "ASA", 512, "HIPS");
        assertArrayEquals(new int[] {3, 3}, PrintTools.pickTray(types, "ASA", 1, key -> key == 3).orElseThrow(), "not the active grey one");
        assertArrayEquals(new int[] {128, 512}, PrintTools.pickTray(types, "HIPS", -1, key -> true).orElseThrow());
        assertTrue(PrintTools.pickTray(types, "ASA", 1, key -> false).isEmpty());
    }
}
