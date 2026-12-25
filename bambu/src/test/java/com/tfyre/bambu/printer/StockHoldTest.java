package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Finding 4 of the 18 Dec 2026 review: two marketplaces planning the last piece on the shelf. */
class StockHoldTest {

    private static final MappingPart ORGANIZER = new MappingPart(GcodeSource.LIBRARY, "Shelf/Organizer.3mf", 1, 1,
            null, "PETG", "Black");

    /** An Etsy and an eBay order plan against one piece: one gets it, the other prints. */
    @Test
    void twoOrdersCantBothPlanTheLastPiece() throws Exception {
        final StockService stock = withStock(1);
        final List<StockService.PlannedCoverage> etsy = new ArrayList<>();
        final List<StockService.PlannedCoverage> ebay = new ArrayList<>();
        assertEquals(List.of(1), stock.planCoverage(List.of(ORGANIZER), 1, "Organizer", new HashMap<>(), etsy));
        assertEquals(List.of(0), stock.planCoverage(List.of(ORGANIZER), 1, "Organizer", new HashMap<>(), ebay));
        assertEquals(0, ebay.size());
    }

    /** A declined order gives its piece back, and the next order can have it. */
    @Test
    void aDeclinedOrderReleasesWhatItPlanned() throws Exception {
        final StockService stock = withStock(1);
        final List<StockService.PlannedCoverage> declined = new ArrayList<>();
        stock.planCoverage(List.of(ORGANIZER), 1, "Organizer", new HashMap<>(), declined);
        stock.release(declined);
        assertEquals(List.of(1), stock.planCoverage(List.of(ORGANIZER), 1, "Organizer", new HashMap<>(), new ArrayList<>()));
    }

    /** Two lines of one order, and a second order, against three pieces. */
    @Test
    void linesOfOneOrderAndAnotherOrderShareTheShelfOnce() throws Exception {
        final StockService stock = withStock(3);
        final Map<String, Integer> sameOrder = new HashMap<>();
        final List<StockService.PlannedCoverage> first = new ArrayList<>();
        assertEquals(List.of(2), stock.planCoverage(List.of(ORGANIZER), 2, "Organizer", sameOrder, first));
        assertEquals(List.of(1), stock.planCoverage(List.of(ORGANIZER), 2, "Organizer again", sameOrder, first));
        assertEquals(List.of(0), stock.planCoverage(List.of(ORGANIZER), 1, "Organizer", new HashMap<>(), new ArrayList<>()));
        stock.release(first);
        assertEquals(List.of(1), stock.planCoverage(List.of(ORGANIZER), 1, "Organizer", new HashMap<>(), new ArrayList<>()));
    }

    @SuppressWarnings("unchecked")
    private static StockService withStock(final int pieces) throws Exception {
        final StockService s = new StockService();
        final Field f = StockService.class.getDeclaredField("stock");
        f.setAccessible(true);
        ((Map<String, Integer>) f.get(s)).put(StockService.partKey(ORGANIZER), pieces);
        return s;
    }
}
