package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Made-up listing titles against made-up library file names. */
class MappingSuggesterTest {

    private static final List<String> LIBRARY = List.of(
            "Garden_Hose_Hook.gcode.3mf",
            "Garden_Plant_Label_Small.gcode.3mf",
            "Garden_Plant_Label_Large.gcode.3mf",
            "Garden_Tool_Rack.3mf",
            "Kitchen_Spice_Rack.gcode.3mf",
            "Desk_Pen_Tray.gcode.3mf",
            "Kitchen_Jar_Lid_Ribbed.gcode.3mf",
            "Balcony_Plant_Label.gcode.3mf",
            "Kitchen_Stacking_Bookend_Stand.gcode.3mf",
            "Bird House/BirdHouse_RoofLeft.gcode.3mf");

    @Test
    void picksTheSpecificFileOverItsNeighbours() {
        assertEquals(Optional.of("Balcony_Plant_Label.gcode.3mf"), MappingSuggester.suggest(
                "Waterproof Plant Label for Balcony, Terrace, Patio (Set of 2)", LIBRARY));
        assertEquals(Optional.of("Garden_Plant_Label_Large.gcode.3mf"), MappingSuggester.suggest(
                "Large Plant Label for Your Garden (Set of 2)", LIBRARY));
        assertEquals(Optional.of("Garden_Tool_Rack.3mf"), MappingSuggester.suggest(
                "Wall Rack, Garden Tool Storage | Green Grey Black", LIBRARY));
    }

    @Test
    void pluralsAndWordOrderDoNotMatter() {
        assertEquals(Optional.of("Kitchen_Jar_Lid_Ribbed.gcode.3mf"), MappingSuggester.suggest(
                "Ribbed Lids - Kitchen Storage Jars", LIBRARY));
        assertEquals(Optional.of("Kitchen_Stacking_Bookend_Stand.gcode.3mf"), MappingSuggester.suggest(
                "Stand for Cookbooks - Stacking Kitchen Book End", LIBRARY));
        assertEquals(Optional.of("Desk_Pen_Tray.gcode.3mf"), MappingSuggester.suggest(
                "Wide Tray for Pens, Pencils and Markers on Your Desk", LIBRARY));
    }

    @Test
    void aModelNameWithKForThousandMatches() {
        assertEquals(List.of("x2000", "hook"), MappingSuggester.words("X2K hooks"));
    }

    @Test
    void nothingIsBetterThanAWildGuess() {
        assertTrue(MappingSuggester.suggest("Handmade ceramic mug", LIBRARY).isEmpty());
        assertTrue(MappingSuggester.suggest("", LIBRARY).isEmpty());
        assertTrue(MappingSuggester.suggest("Plant Label", List.of()).isEmpty());
    }

    @Test
    void setsOfTwoTakeTwoPrints() {
        assertEquals(2, MappingSuggester.copiesFor("Large Plant Label for Your Garden (Set of 2)"));
        assertEquals(2, MappingSuggester.copiesFor("Hooks, pair"));
        assertEquals(1, MappingSuggester.copiesFor("Desk Pen Tray"));
    }
}
