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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** An order marked shipped while its part is still printing. */
class ShippedEarlyTest {

    private static final String ID = "4100000012";
    private static final OrderRef ORDER = new OrderRef("etsy", ID, "Etsy order #4100000012 (test)");

    @TempDir
    Path dir;

    private final Map<String, String> printing = new TreeMap<>();
    private final List<DispatchQueueService.PendingJob> pool = new ArrayList<>();
    private final List<PrintQueueService.QueueEntry> queue = new ArrayList<>();
    private final List<String> notified = new ArrayList<>();
    private OrderTrackingService tracking;
    private ShippedEarlyService s;

    @BeforeEach
    void start() {
        tracking = newTracking();
        tracking.addExpectedJobs("etsy", ID, 1, "Organizer");
        s = new ShippedEarlyService();
        s.tracking = tracking;
        s.history = new PrintHistoryService() {
            @Override
            public synchronized Map<String, String> printingFor(final String market, final String orderId) {
                return ID.equals(orderId) ? Map.copyOf(printing) : Map.of();
            }

            @Override
            public synchronized Optional<String> labelOf(final String market, final String orderId) {
                return printing.isEmpty() ? Optional.empty() : Optional.of(ORDER.label());
            }
        };
        s.dispatch = new DispatchQueueService() {
            @Override
            public List<PendingJob> getPool() {
                return pool;
            }

            @Override
            public List<PendingJob> getClaimed() {
                return List.of();
            }
        };
        s.printQueue = new PrintQueueService() {
            @Override
            public synchronized List<QueueEntry> getQueue(final String printer) {
                return queue;
            }
        };
        s.printers = (BambuPrinters) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { BambuPrinters.class },
                (p, m, a) -> List.of(new BambuPrinters.PrinterDetail("1", "P1P", new java.util.concurrent.atomic.AtomicBoolean(), null, null, null, null)));
        s.notifications = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String printer, final String message) {
                notified.add(event + "|" + printer + "|" + message);
            }
        };
        s.events = new OrderEventService() {
            @Override
            public void record(final String market, final String orderId, final String kind, final String printer, final String text) {
            }
        };
    }

    /** What a poll does about an order that has left the open list. */
    private void poll() {
        s.onShipped("etsy", ID);
        final Set<String> open = new HashSet<>(s.stillPrinting("etsy"));
        tracking.pruneClosed("etsy", open);
    }

    @Test
    void saysWhatIsStillPrintingAndOnlyOnce() {
        printing.put("P1P", "_Kitchen/Kitchen_Spice_Rack.3mf");
        poll();
        poll();
        assertEquals(1, notified.size(), notified.toString());
        assertTrue(notified.get(0).startsWith("shipped_early|Etsy|Etsy order #4100000012 (test) was marked shipped, but it isn't fully printed: "
                + "Kitchen_Spice_Rack.3mf is on P1P."), notified.get(0));
        assertFalse(notified.get(0).contains("Automation page"), notified.get(0));
    }

    @Test
    void theOrderIsKeptUntilItsPrintIsDone() {
        printing.put("P1P", "a.3mf");
        poll();
        poll();
        assertEquals(1, tracking.progress("etsy").size());
        assertTrue(tracking.recordJobPrinted("etsy", ID), "the last print still completes the order");
        assertTrue(tracking.isShippedEarly("etsy", ID), "and the alert can say that it was marked shipped");
        printing.clear();
        poll();
        assertFalse(tracking.isShippedEarly("etsy", ID));
    }

    @Test
    void aWaitingJobIsReportedAndLeftWhereItIs() {
        pool.add(new DispatchQueueService.PendingJob("1", new MappingPart(GcodeSource.LIBRARY, "a.3mf", 1, 1), ORDER));
        queue.add(new PrintQueueService.QueueEntry(null, 0, GcodeSource.LIBRARY, ORDER, null, null, null));
        poll();
        assertTrue(notified.get(0).contains("2 jobs are still waiting to print"), notified.get(0));
        assertTrue(notified.get(0).contains("remove them on the Automation page"), notified.get(0));
        assertEquals(1, pool.size());
        assertEquals(1, queue.size());
    }

    /** Removed by hand instead of printed: nothing more is coming, so it must not be kept for ever. */
    @Test
    void aRemovedJobEndsItToo() {
        pool.add(new DispatchQueueService.PendingJob("1", new MappingPart(GcodeSource.LIBRARY, "a.3mf", 1, 1), ORDER));
        poll();
        assertEquals(1, tracking.progress("etsy").size());
        pool.clear();
        poll();
        assertTrue(tracking.progress("etsy").isEmpty());
        assertFalse(tracking.isShippedEarly("etsy", ID));
    }

    @Test
    void anOrdinaryShipmentSaysNothing() {
        poll();
        assertTrue(notified.isEmpty());
        assertTrue(tracking.progress("etsy").isEmpty());
    }

    @Test
    void itIsRememberedAcrossARestart() {
        printing.put("P1P", "a.3mf");
        poll();
        tracking = newTracking();
        s.tracking = tracking;
        poll();
        assertEquals(1, notified.size());
        assertEquals(1, tracking.progress("etsy").size());
    }

    private OrderTrackingService newTracking() {
        final OrderTrackingService t = new OrderTrackingService();
        t.mapper = new ObjectMapper().registerModule(new JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        final String file = dir.resolve("bambu-maintenance.json").toString();
        t.config = (BambuConfig) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { BambuConfig.class }, (p, m, a) -> file);
        t.load();
        return t;
    }
}
