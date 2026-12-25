package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShelfPlanTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);

    private static MappingPart part(final String path, final int copies) {
        return new MappingPart(GcodeSource.LIBRARY, path, 1, copies, 0, "PETG", "Black");
    }

    private static SalesService.Sale sale(final String date, final String mappingKey, final int qty, final boolean cancelled) {
        return new SalesService.Sale("etsy", "o", "l", date + "T12:00:00Z", "k", "t", mappingKey, qty, 10, 0, 1, 0, cancelled);
    }

    @Test
    void demandIsCountedPerPartAcrossListingsKitsAndQuantities() {
        final Map<String, List<MappingPart>> mappings = Map.of(
                "organizer", List.of(part("Desk/V2.gcode.3mf", 1)),
                "organizer-b", List.of(part("Desk/V2.gcode.3mf", 1)),
                "kit", List.of(part("Shelf/Panel.gcode.3mf", 1), part("Shelf/Clip.gcode.3mf", 2)));
        final List<SalesService.Sale> sales = List.of(
                sale("2026-12-01", "organizer", 1, false),
                sale("2026-11-20", "organizer-b", 2, false),
                sale("2026-11-01", "organizer", 1, false),        // 39 days ago: in the 60-day window, not in 30
                sale("2026-09-01", "organizer", 5, false),        // outside the window
                sale("2026-12-02", "organizer", 3, true),         // cancelled
                sale("2026-12-03", "", 1, false),                 // unmapped
                sale("2026-12-04", "kit", 1, false));
        final List<ShelfPlanService.Demand> d = ShelfPlanService.demand(sales,
                s -> mappings.getOrDefault(s.mappingKey(), List.of()), TODAY, 60);
        final Map<String, ShelfPlanService.Demand> by = new java.util.HashMap<>();
        d.forEach(x -> by.put(StockService.describe(x.partKey()).file(), x));
        assertEquals(4, by.get("Desk/V2.gcode.3mf").sold());
        assertEquals(3, by.get("Desk/V2.gcode.3mf").sold30());
        assertEquals(1, by.get("Shelf/Panel.gcode.3mf").sold());
        assertEquals(2, by.get("Shelf/Clip.gcode.3mf").sold(), "pieces per unit count");
    }

    @Test
    void targetFollowsTheRateAndHonoursOverrides() {
        final ShelfPlanService.Settings s = ShelfPlanService.Settings.defaults(); // 60 days, cover 5, min 3, max 3
        assertEquals(0, ShelfPlanService.target(s, null, 2, 2), "below the qualifying sales");
        assertEquals(1, ShelfPlanService.target(s, null, 3, 0), "3 in 60 days -> 0.25 for 5 days -> 1");
        assertEquals(2, ShelfPlanService.target(s, null, 20, 10), "20 in 60 days x 5 = 1.67 -> 2");
        assertEquals(2, ShelfPlanService.target(s, null, 10, 8), "rising: 8 in the last 30 days x 5/30 = 1.33 -> 2");
        assertEquals(3, ShelfPlanService.target(s, null, 60, 30), "capped");
        assertEquals(0, ShelfPlanService.target(s, new ShelfPlanService.Override(ShelfPlanService.Mode.NEVER, 0), 60, 30));
        assertEquals(5, ShelfPlanService.target(s, new ShelfPlanService.Override(ShelfPlanService.Mode.PIN, 5), 0, 0));
    }

    private static ShelfPlanService.Settings window(final String start, final String end, final boolean finish,
            final EnumSet<DayOfWeek> days) {
        final ShelfPlanService.Settings d = ShelfPlanService.Settings.defaults();
        return new ShelfPlanService.Settings(true, false, d.lookbackDays(), d.coverDays(), d.minSales(), d.maxPerPart(),
                d.reservePrinters(), d.maxConcurrent(), start, end, finish, days);
    }

    @Test
    void theWindowAllowsOnlyPrintsThatStartAndFinishInsideIt() {
        final ShelfPlanService.Settings s = window("08:00", "22:00", true, EnumSet.allOf(DayOfWeek.class));
        final LocalDateTime thu = LocalDateTime.of(2026, 12, 10, 10, 0);
        assertTrue(ShelfPlanService.outsideWindow(s, thu, Duration.ofHours(3)).isEmpty());
        assertTrue(ShelfPlanService.outsideWindow(s, thu.withHour(7), Duration.ofHours(1)).isPresent(), "before the start");
        assertTrue(ShelfPlanService.outsideWindow(s, thu.withHour(20), Duration.ofHours(3)).orElseThrow()
                .contains("would not finish before 22:00"));
        assertTrue(ShelfPlanService.outsideWindow(window("08:00", "22:00", false, EnumSet.allOf(DayOfWeek.class)),
                thu.withHour(20), Duration.ofHours(3)).isEmpty(), "finishing late allowed when switched off");
        assertTrue(ShelfPlanService.outsideWindow(window("08:00", "22:00", true, EnumSet.of(DayOfWeek.MONDAY)),
                thu, Duration.ofHours(1)).orElseThrow().contains("Thursday"));
    }

    @Test
    void anOvernightWindowBelongsToTheDayItOpened() {
        final ShelfPlanService.Settings s = window("22:00", "06:00", true, EnumSet.of(DayOfWeek.WEDNESDAY));
        // Thursday 02:00 is inside Wednesday night's window
        final LocalDateTime thu2am = LocalDateTime.of(2026, 12, 10, 2, 0);
        assertTrue(ShelfPlanService.outsideWindow(s, thu2am, Duration.ofHours(3)).isEmpty());
        assertTrue(ShelfPlanService.outsideWindow(s, thu2am, Duration.ofHours(5)).isPresent(), "would run past 06:00");
        assertTrue(ShelfPlanService.outsideWindow(s, LocalDateTime.of(2026, 12, 10, 23, 0), Duration.ofHours(1))
                .isPresent(), "Thursday night is not a stock-print night");
    }
}
