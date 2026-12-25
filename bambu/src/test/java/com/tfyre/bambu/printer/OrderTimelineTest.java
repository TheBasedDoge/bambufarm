package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OrderTimelineTest {

    private static final Instant T0 = Instant.parse("2026-12-18T14:00:00Z");
    private static final OrderRef REF = new OrderRef("etsy", "4100000010", "Etsy order #4100000010 (test)");

    @TempDir
    Path dir;

    @Test
    void repeatedBedRefusalsOnOnePrinterAreOneLineWithACount() {
        final OrderEventService s = service(List.of(), List.of(), null);
        s.record("etsy", "1", OrderEventService.BED, "P1S", "Bed not clear: Objects: a round object", T0);
        s.record("etsy", "1", OrderEventService.BED, "P1S", "Bed not clear: pixel 6.4 over 6.0", T0.plusSeconds(180));
        s.record("etsy", "1", OrderEventService.BED, "P1S-2", "Bed not clear: Objects: a part", T0.plusSeconds(200));
        s.record("etsy", "1", OrderEventService.BED, "P1S-2", "Bed not clear: Objects: a part", T0.plusSeconds(3 * 3600)); // > 2h later
        final List<OrderEventService.Event> e = s.recorded("etsy", "1").orElseThrow();
        assertEquals(3, e.size());
        assertEquals(2, e.get(0).count());
        assertEquals("Bed not clear: pixel 6.4 over 6.0", e.get(0).text(), "the latest wording is kept");
        assertEquals(T0.plusSeconds(180), e.get(0).until());
    }

    @Test
    void theSameLineTwiceIsCountedButDifferentLinesAreKept() {
        final OrderEventService s = service(List.of(), List.of(), null);
        s.record("etsy", "1", OrderEventService.SHIPPED, null, "Marked shipped on Etsy", T0);
        s.record("etsy", "1", OrderEventService.SHIPPED, null, "Marked shipped on Etsy", T0.plusSeconds(600));
        s.record("etsy", "1", OrderEventService.NOTE, "P1S", "one", T0.plusSeconds(700));
        s.record("etsy", "1", OrderEventService.NOTE, "P1S", "two", T0.plusSeconds(800));
        assertEquals(3, s.recorded("etsy", "1").orElseThrow().size());
    }

    @Test
    void aShelfPrintOrAJobWithNoOrderRecordsNothing() {
        final OrderEventService s = service(List.of(), List.of(), null);
        s.record((OrderRef) null, OrderEventService.SENT, "P1S", "x");
        s.record(new OrderRef(ShelfPlanService.MARKET, "shelf", "Shelf"), OrderEventService.SENT, "P1S", "x");
        assertTrue(s.knownOrders().isEmpty());
    }

    @Test
    void anOrderIdMatchesOnlyAsAWholeWord() {
        assertTrue(OrderEventService.mentions("Etsy order #4100000010 (Jane) auto-queued", "4100000010"));
        assertTrue(OrderEventService.mentions("eBay order 12-34567-89012 (x)", "12-34567-89012"));
        assertFalse(OrderEventService.mentions("Etsy order #41000000102 (Jane)", "4100000010"));
        assertFalse(OrderEventService.mentions("order 14100000010", "4100000010"));
    }

    /** An order placed before recording began gets lines rebuilt from history and notifications - up to the first recorded line. */
    @Test
    void reconstructedLinesFillInOnlyBeforeRecordingBegan() {
        final OffsetDateTime started = OffsetDateTime.ofInstant(T0.plusSeconds(120), ZoneOffset.UTC);
        final List<PrintHistoryService.PrintJob> jobs = List.of(
                new PrintHistoryService.PrintJob("H2D", "Desk_CableHook_H2D.gcode.3mf", started, started.plusHours(2), 7200,
                        "Finished", 30, "auto-start", REF),
                new PrintHistoryService.PrintJob("P1S", "Other.3mf", started, started.plusHours(1), 3600, "Finished", 10, "auto-start",
                        new OrderRef("etsy", "999", "other order")));
        final List<NotificationService.LogEntry> log = List.of(
                new NotificationService.LogEntry(1, T0.atOffset(ZoneOffset.UTC).toString(), "new_order", "Etsy",
                        "New order #4100000010 from test: 1x Cable hook", false, null),
                new NotificationService.LogEntry(2, T0.plusSeconds(60).atOffset(ZoneOffset.UTC).toString(), "auto_start", "H2D",
                        "Dispatched order job to H2D: Desk_CableHook_H2D.gcode.3mf (Etsy order #4100000010 (test))", true, null),
                new NotificationService.LogEntry(3, started.plusHours(2).toString(), "finish", "H2D",
                        "Print finished: Desk_CableHook_H2D (Etsy order #4100000010 (test))", true, null));
        final OrderEventService s = service(jobs, log, T0.plusSeconds(30));

        // Nothing recorded: the whole story comes from the old sources, in order, the history finish not doubled.
        final List<OrderEventService.Line> all = s.timeline("etsy", "4100000010");
        assertEquals(List.of(OrderEventService.RECEIVED, OrderEventService.QUEUED, OrderEventService.SENT,
                OrderEventService.STARTED, OrderEventService.PRINTED), all.stream().map(OrderEventService.Line::kind).toList());
        assertTrue(all.stream().allMatch(OrderEventService.Line::reconstructed));
        assertEquals("H2D", all.get(4).printer());
        assertEquals("Printed: Desk_CableHook_H2D.gcode.3mf (2h 00m)", all.get(4).text());

        // Recording began during the print: only what came before it is rebuilt.
        s.record("etsy", "4100000010", OrderEventService.READY, null, "Every part printed - ready to ship", T0.plusSeconds(1000));
        final List<OrderEventService.Line> mixed = s.timeline("etsy", "4100000010");
        assertEquals(List.of(OrderEventService.RECEIVED, OrderEventService.QUEUED, OrderEventService.SENT,
                OrderEventService.STARTED, OrderEventService.READY), mixed.stream().map(OrderEventService.Line::kind).toList());
        assertFalse(mixed.get(4).reconstructed());
    }

    @Test
    void theQueueTimeIsNotRepeatedWhenTheAutoQueueNotificationSaysIt() {
        final List<NotificationService.LogEntry> log = List.of(new NotificationService.LogEntry(1,
                T0.atOffset(ZoneOffset.UTC).toString(), "auto_queue", "Etsy",
                "Etsy order #4100000010 (test) auto-queued: 1 job(s) added to the dispatch pool", false, null));
        assertEquals(1, service(List.of(), log, T0).timeline("etsy", "4100000010").size());
    }

    @Test
    void searchFindsRecordedAndOlderOrdersByNumberBuyerOrItem() {
        final List<NotificationService.LogEntry> log = List.of(new NotificationService.LogEntry(1,
                T0.atOffset(ZoneOffset.UTC).toString(), "auto_queue", "Etsy",
                "Etsy order #4100000001 (Jane Roe) auto-queued: 1 job(s) added to the dispatch pool", false, null));
        final OrderEventService s = service(List.of(), log, null);
        s.record("ebay", "12-34567-89012", OrderEventService.RECEIVED, null, "Received from example_buyer: 1x Picture Frame", T0.plusSeconds(60));
        s.record("etsy", "4100000010", OrderEventService.RECEIVED, null, "Received from Sam Doe: 1x Desk Cable Tray", T0.plusSeconds(120));

        assertEquals(List.of("12-34567-89012"), s.search("picture", 10).stream().map(OrderEventService.Found::orderId).toList());
        assertEquals(List.of("4100000010"), s.search("#4100000010", 10).stream().map(OrderEventService.Found::orderId).toList());
        assertEquals(List.of("4100000010"), s.search("sam doe", 10).stream().map(OrderEventService.Found::orderId).toList());
        // Placed before recording: found through the notification history's order label.
        final List<OrderEventService.Found> jane = s.search("jane", 10);
        assertEquals(1, jane.size());
        assertEquals("etsy", jane.get(0).market());
        assertEquals("4100000001", jane.get(0).orderId());
        assertTrue(s.search("", 10).isEmpty());
    }

    @Test
    void timelinesSurviveARestart() throws Exception {
        final OrderEventService a = service(List.of(), List.of(), null);
        a.record("ebay", "12-1", OrderEventService.RECEIVED, null, "Received: 1x panel", T0);
        a.save();
        final OrderEventService b = service(List.of(), List.of(), null);
        b.load();
        assertEquals("Received: 1x panel", b.recorded("ebay", "12-1").orElseThrow().get(0).text());
    }

    private OrderEventService service(final List<PrintHistoryService.PrintJob> jobs, final List<NotificationService.LogEntry> log,
            final Instant queued) {
        final OrderEventService s = new OrderEventService() {
            @Override
            Optional<Instant> queuedAt(final String market, final String orderId) {
                return Optional.ofNullable(queued);
            }

            @Override
            List<PrintHistoryService.PrintJob> historyJobs() {
                return jobs;
            }

            @Override
            List<NotificationService.LogEntry> notificationLog() {
                return log;
            }
        };
        s.mapper = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        final String maintenance = dir.resolve("bambu-maintenance.json").toString();
        s.config = (BambuConfig) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(), new Class<?>[] { BambuConfig.class },
                (p, m, a) -> switch (m.getName()) {
                    case "maintenanceFile" -> maintenance;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        return s;
    }
}
