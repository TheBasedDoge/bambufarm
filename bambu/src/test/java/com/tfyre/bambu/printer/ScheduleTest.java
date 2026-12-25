package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The production schedule's plan: the dispatcher played forward. */
class ScheduleTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final Instant NOW = Instant.parse("2026-12-19T14:00:00Z"); // 09:00 in New York
    private static final Duration HOUR = Duration.ofHours(1);

    private static DispatchQueueService.PendingJob job(final String id, final String order, final String file) {
        return new DispatchQueueService.PendingJob(id, new MappingPart(GcodeSource.LIBRARY, file, 1, 1),
                order == null ? null : new OrderRef(order.startsWith("shelf") ? ShelfPlanService.MARKET : "etsy", order, "Etsy order #" + order));
    }

    private static List<DispatchQueueService.PendingJob> plan(final List<ScheduleService.Lane> lanes,
            final List<DispatchQueueService.PendingJob> jobs, final Set<String> h2dOnly, final int h2dYield) {
        return ScheduleService.plan(lanes, jobs,
                (printer, j) -> !h2dOnly.contains(j.id()) || printer.equals("H2D"),
                (printer, j) -> printer.equals("H2D") ? h2dYield : 1,
                (printer, j) -> HOUR,
                (printer, j) -> j.part().path(),
                t -> t);
    }

    @Test
    void eachJobGoesToThePrinterThatIsFreeFirst() {
        final ScheduleService.Lane free = new ScheduleService.Lane("P1S", true, NOW);
        final ScheduleService.Lane busy = new ScheduleService.Lane("P1S-2", true, NOW.plus(Duration.ofMinutes(30)));
        plan(List.of(free, busy), List.of(job("1", "a", "A"), job("2", "b", "B"), job("3", "c", "C")), Set.of(), 1);
        // A on P1S now; B on P1S-2 at +30m (P1S is next free at +1h15m); C back on P1S at +1h15m.
        assertEquals(List.of("A", "C"), free.bars.stream().map(ScheduleService.Bar::label).toList());
        assertEquals(List.of("B"), busy.bars.stream().map(ScheduleService.Bar::label).toList());
        assertEquals(NOW.plus(HOUR).plus(ScheduleService.CLEAR_WAIT), free.bars.get(1).start());
        assertTrue(free.bars.stream().allMatch(ScheduleService.Bar::estimated));
    }

    @Test
    void aJobGoesOnlyWhereItCanBeMadeAndHeldPrintersTakeNothing() {
        final ScheduleService.Lane p1s = new ScheduleService.Lane("P1S", true, NOW);
        final ScheduleService.Lane h2d = new ScheduleService.Lane("H2D", true, NOW.plus(Duration.ofHours(3)));
        final ScheduleService.Lane held = new ScheduleService.Lane("P1P", false, NOW);
        plan(List.of(p1s, h2d, held), List.of(job("1", "a", "Big")), Set.of("1"), 1);
        assertEquals(1, h2d.bars.size());
        assertEquals(NOW.plus(Duration.ofHours(3)), h2d.bars.get(0).start());
        assertTrue(p1s.bars.isEmpty() && held.bars.isEmpty());
    }

    @Test
    void anH2dPlateOfTwoTakesBothPiecesOrNone() {
        final ScheduleService.Lane h2d = new ScheduleService.Lane("H2D", true, NOW);
        final ScheduleService.Lane p1s = new ScheduleService.Lane("P1S", true, NOW.plus(HOUR));
        plan(List.of(h2d, p1s), List.of(job("1", "a", "Cup"), job("2", "a", "Cup"), job("3", "b", "Cup")), Set.of(), 2);
        assertEquals(List.of("Cup × 2"), h2d.bars.stream().map(ScheduleService.Bar::label).toList());
        // Order b has one piece: a plate of two would print one nobody ordered, so it waits for the P1S.
        assertEquals(1, p1s.bars.size());
        assertEquals("Etsy order #b", p1s.bars.get(0).detail());
    }

    @Test
    void ordersGoBeforeShelfStockAndWhatNoPrinterCanMakeIsListed() {
        final ScheduleService.Lane p1s = new ScheduleService.Lane("P1S", true, NOW);
        final List<DispatchQueueService.PendingJob> unplaced = plan(List.of(p1s),
                List.of(job("s", "shelf-1", "Spare"), job("1", "a", "Order"), job("x", "c", "H2DThing")), Set.of("x"), 1);
        assertEquals(List.of("Order", "Spare"), p1s.bars.stream().map(ScheduleService.Bar::label).toList());
        assertEquals(List.of("x"), unplaced.stream().map(DispatchQueueService.PendingJob::id).toList());
    }

    @Test
    void nobodyClearsABedDuringQuietHours() {
        final LocalTime from = LocalTime.of(23, 0);
        final LocalTime until = LocalTime.of(7, 0);
        final Instant at2330 = Instant.parse("2026-12-20T04:30:00Z"); // 23:30 New York
        assertEquals(Instant.parse("2026-12-20T12:00:00Z"), ScheduleService.outsideQuiet(at2330, from, until, NY)); // 07:00
        final Instant at0600 = Instant.parse("2026-12-20T11:00:00Z");
        assertEquals(Instant.parse("2026-12-20T12:00:00Z"), ScheduleService.outsideQuiet(at0600, from, until, NY));
        assertEquals(NOW, ScheduleService.outsideQuiet(NOW, from, until, NY));
        assertEquals(at2330, ScheduleService.outsideQuiet(at2330, null, null, NY));
    }

    @Test
    void fileNamesReadAsPartNames() {
        assertEquals("Balcony Planter SideWalls", ScheduleService.pretty("Balcony/Balcony_Planter_SideWalls_H2D.gcode.3mf"));
        assertEquals("Wall CableHook", ScheduleService.pretty("Wall_CableHook.gcode.3mf"));
        assertEquals("Print", ScheduleService.pretty(""));
    }
}
