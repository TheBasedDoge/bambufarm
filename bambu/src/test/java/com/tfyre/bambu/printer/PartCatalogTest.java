package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import jakarta.enterprise.inject.Instance;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 2026-11-30: parts first-class - one slice per printer family, kept once instead of per listing. */
@DisplayName("Part catalog")
class PartCatalogTest {

    @TempDir
    Path dir;

    /** File → plates it holds, and file → family it was sliced for. */
    private final Map<String, List<Integer>> plates = new HashMap<>();
    private final Map<String, String> families = new HashMap<>();
    private PartCatalog catalog;

    @SuppressWarnings("unchecked")
    private static <T> T stub(final Class<T> type, final java.util.function.Function<String, Object> answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> answer.apply(m.getName()));
    }

    @BeforeEach
    void setUp() throws Exception {
        Files.writeString(dir.resolve("maintenance.json"), "{}");
        catalog = new PartCatalog();
        catalog.config = stub(BambuConfig.class, n -> "maintenanceFile".equals(n) ? dir.resolve("maintenance.json").toString() : null);
        catalog.mapper = new ObjectMapper();
        catalog.fileInfo = new LibraryFileInfo() {
            @Override
            public List<Integer> plateIds(final String libraryPath) {
                return plates.getOrDefault(libraryPath, List.of(1));
            }

            @Override
            public String family(final String libraryPath) {
                return families.getOrDefault(libraryPath, "p1");
            }
        };
        final Instance<?> none = stub(Instance.class, n -> "isResolvable".equals(n) ? Boolean.FALSE : null);
        catalog.queuer = (Instance<GcodeMappingQueuer>) none;
        catalog.etsy = (Instance<EtsyMappingService>) none;
        catalog.ebay = (Instance<EbayMappingService>) none;
        catalog.stock = (Instance<StockService>) none;
    }

    private static MappingPart part(final String path, final int plate) {
        return new MappingPart(GcodeSource.LIBRARY, path, plate, 1, 1, "ASA", null);
    }

    @Test
    void aSliceAddedOnceReachesEveryListingThatUsesThePart() {
        families.put("Tray_H2D.3mf", "h2d");
        catalog.syncFrom(part("Tray.3mf", 1).withVariant("h2d", "Tray_H2D.3mf"));
        // A second listing still saved with only the P1 file.
        final MappingPart other = catalog.resolve(new MappingPart(GcodeSource.LIBRARY, "Tray.3mf", 1, 2, 3, "PETG", "Black"));
        assertEquals("Tray_H2D.3mf", other.variants().get("h2d"));
        assertEquals(2, other.copiesPerUnit(), "pieces per order stay the listing's own");
        assertEquals(3, other.amsSlot(), "trays stay the listing's own");

        // A family the farm does not have yet - an A1 slice, plate 3 of its file, two per print.
        plates.put("Tray_A1.3mf", List.of(3));
        families.put("Tray_A1.3mf", "a1");
        catalog.setSlice(PartCatalog.keyOf("Tray.3mf", 1), "a1", "Tray_A1.3mf", null, 2);
        final MappingPart resolved = catalog.resolve(part("Tray.3mf", 1));
        assertEquals(Map.of("h2d", "Tray_H2D.3mf", "a1", "Tray_A1.3mf"), resolved.variants());
        assertEquals(3, catalog.plateFor(resolved, "Tray_A1.3mf"), "each slice prints its own plate");
        assertEquals(2, resolved.variantYields().get("a1"));
    }

    @Test
    void aStaleMappedPlateResolvesToTheFilesOnlyPlate() {
        plates.put("Cover.3mf", List.of(2));
        catalog.syncFrom(part("Cover.3mf", 1));
        assertEquals(2, catalog.resolve(part("Cover.3mf", 1)).plateId());
        assertEquals(2, catalog.plateFor(part("Cover.3mf", 1), "Cover.3mf"));
    }

    @Test
    void reslicedOntoAnotherPlateTheCatalogFollowsAndReportsTheMove() {
        catalog.syncFrom(part("Box.3mf", 1));
        plates.put("Box.3mf", List.of(2));
        final List<PartCatalog.Rekey> moved = catalog.refreshPlates("Box.3mf");
        assertEquals(List.of(new PartCatalog.Rekey("Box.3mf", 1, 2)), moved);
        assertTrue(catalog.get(PartCatalog.keyOf("Box.3mf", 2)).isPresent());
    }

    @Test
    void movedAndDeletedFilesFollowThroughEverySlice() {
        families.put("Cover_H2D.3mf", "h2d");
        catalog.syncFrom(part("Cover.3mf", 1).withVariant("h2d", "Cover_H2D.3mf"));
        catalog.repoint("Cover_H2D.3mf", "Shelf Brace/Cover_H2D.3mf");
        assertEquals("Shelf Brace/Cover_H2D.3mf", catalog.resolve(part("Cover.3mf", 1)).variants().get("h2d"));
        catalog.removeFile("Shelf Brace/Cover_H2D.3mf");
        assertTrue(catalog.resolve(part("Cover.3mf", 1)).variants().isEmpty());
    }

    @Test
    void theCatalogSurvivesARestart() {
        families.put("Tray_H2D.3mf", "h2d");
        catalog.syncFrom(part("Tray.3mf", 1).withVariant("h2d", "Tray_H2D.3mf").withVariantYield("h2d", 2));
        catalog.reset();
        final MappingPart again = catalog.resolve(part("Tray.3mf", 1));
        assertEquals("Tray_H2D.3mf", again.variants().get("h2d"));
        assertEquals(2, again.variantYields().get("h2d"));
    }
}
