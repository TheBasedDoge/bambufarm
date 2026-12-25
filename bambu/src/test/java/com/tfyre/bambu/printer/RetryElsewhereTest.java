package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.printer.BambuConst.GCodeState;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A job that failed on one printer is retried on another. */
class RetryElsewhereTest {

    private static final MappingPart PART = new MappingPart(GcodeSource.LIBRARY, "Shelf/Panel.3mf", 1, 1);
    /** The H2D's file for this one makes two. */
    private static final MappingPart PAIR = new MappingPart(GcodeSource.LIBRARY, "Cover.3mf", 1, 1, null, null, null,
            Map.of("h2d", "Cover_H2D.3mf"), Map.of("h2d", 2));
    private static final OrderRef ORDER = new OrderRef("etsy", "4100000014", "Etsy order #4100000014 (test)");

    @TempDir
    Path dir;

    private static final class Fake {
        GCodeState state = GCodeState.FINISH;
        BambuConst.PrinterModel model = BambuConst.PrinterModel.P1S;
        int error;
        HmsCodes.SeenFault last;
        boolean filament = true;
    }

    private final Map<String, Fake> farm = new LinkedHashMap<>();
    private final Set<String> held = new HashSet<>();
    private final List<String> notified = new ArrayList<>();
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private BambuPrinters printers;
    private RetrySettingsService settings;
    private DispatchQueueService pool;
    private PrintQueueService queue;

    @BeforeEach
    void start() {
        farm.put("P1S-3", new Fake());
        farm.put("P1S-2", new Fake());
        printers = proxy(BambuPrinters.class, (name, args) -> switch (name) {
            case "getPrintersDetail" -> farm.keySet().stream().map(this::detail).toList();
            case "getPrinterDetail" -> Optional.of(detail((String) args[0]));
            case "getPrinter" -> Optional.of(detail((String) args[0]).printer());
            default -> throw new UnsupportedOperationException(name);
        });
        final BambuConfig config = proxy(BambuConfig.class, (name, args) -> switch (name) {
            case "maintenanceFile" -> dir.resolve("bambu-maintenance.json").toString();
            case "queueFile" -> dir.resolve("bambu-queue.json").toString();
            default -> throw new UnsupportedOperationException(name);
        });
        final AutoQueueService auto = new AutoQueueService() {
            @Override
            public boolean isAutoRequeueEnabled() {
                return true;
            }

            @Override
            public boolean isPrinterEnabled(final String printerName) {
                return true;
            }

            @Override
            public Optional<Candidate> resolveSlot(final BambuPrinters.PrinterDetail d, final MappingPart part) {
                return farm.get(d.name()).filament ? Optional.of(new Candidate(d, true, 1)) : Optional.empty();
            }

            @Override
            public Optional<Candidate> resolveForStart(final BambuPrinters.PrinterDetail d, final MappingPart part) {
                return resolveSlot(d, part);
            }
        };
        final FaultHoldService holds = new FaultHoldService() {
            @Override
            public boolean isHeld(final String printer) {
                return held.contains(printer);
            }

            @Override
            public void hold(final String printer, final String reason) {
                held.add(printer);
            }
        };
        final NotificationService notifications = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String printer, final String message) {
                notified.add(event + "|" + message);
            }
        };
        final OrderEventService events = new OrderEventService() {
            @Override
            public void record(final OrderRef ref, final String kind, final String printer, final String text) {
            }
        };
        settings = new RetrySettingsService();
        settings.mapper = mapper;
        settings.config = config;
        settings.load();
        pool = new DispatchQueueService();
        pool.retrySettings = settings;
        pool.mapper = mapper;
        pool.config = config;
        pool.printers = printers;
        pool.autoQueueService = auto;
        pool.faultHold = holds;
        pool.events = events;
        pool.notificationService = notifications;
        pool.tracking = new OrderTrackingService() {
            @Override
            public synchronized boolean removeExpectedJobs(final String market, final String orderId, final int jobs) {
                return false;
            }
        };
        pool.cancellations = instance(new OrderCancellationService() {
            @Override
            public boolean isCancelled(final String market, final String orderId) {
                return false;
            }
        });
        queue = new PrintQueueService();
        pool.queueService = queue;
        queue.mapper = mapper;
        queue.retrySettings = settings;
        queue.config = config;
        queue.printers = printers;
        queue.faultHold = holds;
        queue.events = events;
        queue.notificationService = notifications;
        queue.dispatchInstance = instance(pool);
        queue.autoQueueInstance = instance(auto);
        queue.aiInstance = instance(new PrintAiService() {
            @Override
            public boolean pausedForFailureSince(final String printerName, final Instant since) {
                return false;
            }
        });
    }

    @Test
    void theRetryGoesToAnotherPrinter() {
        assertTrue(fail("P1S-3", PART, ORDER, null), "the order still expects the part");
        assertEquals(0, queue.size("P1S-3"));
        final DispatchQueueService.PendingJob job = pool.getPool().get(0);
        assertEquals("P1S-3", job.retry().failedOn());
        final Instant now = Instant.now();
        assertTrue(pool.leftToOthers(job, "P1S-3", now));
        assertFalse(pool.leftToOthers(job, "P1S-2", now));
        assertTrue(notified.get(0).contains("one automatic retry on another printer. If none has taken it within 1h 00m, P1S-3"),
                notified.toString());
    }

    @Test
    void itGoesFirstInThePool() {
        pool.enqueue(PART, new OrderRef("etsy", "1", "Etsy order #1"));
        fail("P1S-3", PART, ORDER, null);
        assertEquals(ORDER, pool.getPool().get(0).orderRef());
    }

    @Test
    void afterAnHourThePrinterItFailedOnMayHaveIt() {
        farm.get("P1S-2").state = GCodeState.RUNNING; // busy, but it could take it later
        fail("P1S-3", PART, ORDER, null);
        final DispatchQueueService.PendingJob job = pool.getPool().get(0);
        assertTrue(pool.leftToOthers(job, "P1S-3", Instant.now().plus(Duration.ofMinutes(55))));
        assertFalse(pool.leftToOthers(job, "P1S-3", Instant.now().plus(Duration.ofMinutes(61))));
    }

    @Test
    void theWaitIsASettingAndCountsForJobsAlreadyWaiting() {
        fail("P1S-3", PART, ORDER, null);
        final DispatchQueueService.PendingJob job = pool.getPool().get(0);
        settings.set(true, Duration.ofHours(4));
        assertTrue(pool.leftToOthers(job, "P1S-3", Instant.now().plus(Duration.ofHours(3))));
        settings.set(true, Duration.ofMinutes(15));
        assertFalse(pool.leftToOthers(job, "P1S-3", Instant.now().plus(Duration.ofMinutes(16))));
        settings.set(false, Duration.ofHours(4));
        assertFalse(pool.leftToOthers(job, "P1S-3", Instant.now()));
    }

    @Test
    void switchedOffItIsRetriedWhereItFailed() {
        settings.set(false, Duration.ofHours(1));
        assertTrue(fail("P1S-3", PART, ORDER, null));
        assertEquals(1, queue.size("P1S-3"));
        assertTrue(pool.getPool().isEmpty());
    }

    @Test
    void theSettingSurvivesARestart() {
        assertTrue(settings.isElsewhere());
        assertEquals("another printer (1h 00m)", settings.describe());
        settings.set(false, Duration.ofMinutes(30));
        final RetrySettingsService after = new RetrySettingsService();
        after.mapper = mapper;
        after.config = settings.config;
        after.load();
        assertFalse(after.isElsewhere());
        assertEquals(Duration.ofMinutes(30), after.getWait());
    }

    @Test
    void itDoesNotWaitForPrintersThatHaveSinceDroppedOut() {
        fail("P1S-3", PART, ORDER, null);
        final DispatchQueueService.PendingJob job = pool.getPool().get(0);
        held.add("P1S-2");
        assertFalse(pool.leftToOthers(job, "P1S-3", Instant.now()));
    }

    @Test
    void withNoOtherPrinterItIsRetriedWhereItFailed() {
        farm.get("P1S-2").filament = false;
        assertTrue(fail("P1S-3", PART, ORDER, null));
        assertEquals(1, queue.size("P1S-3"));
        assertTrue(pool.getPool().isEmpty());
        farm.get("P1S-2").filament = true;
        farm.get("P1S-2").state = GCodeState.OFFLINE;
        assertFalse(pool.anotherCanPrint(PART, "P1S-3", 1));
    }

    @Test
    void aPrintThatIsNotForAnOrderStaysOnItsPrinter() {
        assertTrue(fail("P1S-3", null, null, null));
        assertEquals(1, queue.size("P1S-3"));
    }

    @Test
    void thereIsOnlyOneRetryWhereverItRuns() {
        fail("P1S-3", PART, ORDER, null);
        final DispatchQueueService.Retry retry = pool.getPool().get(0).retry();
        pool.remove(pool.getPool().get(0).id());
        assertFalse(fail("P1S-2", PART, ORDER, retry));
        assertTrue(pool.getPool().isEmpty());
        assertEquals(0, queue.size("P1S-2"));
        assertTrue(notified.get(notified.size() - 1).contains("failed AGAIN"), notified.toString());
    }

    @Test
    void theMarkSurvivesARestart() {
        fail("P1S-3", PART, ORDER, null);
        final DispatchQueueService after = new DispatchQueueService();
        after.mapper = mapper;
        after.config = pool.config;
        after.queueService = queue;
        after.load();
        assertEquals("P1S-3", after.getPool().get(0).retry().failedOn());
        assertNull(new DispatchQueueService.PendingJob("x", PART, ORDER).retry());
    }

    @Test
    void aPlateOfTwoIsRetriedAsTwoPieces() {
        farm.get("P1S-3").model = BambuConst.PrinterModel.H2D;
        assertTrue(fail("P1S-3", PAIR, ORDER, null));
        assertEquals(2, pool.getPool().size());
    }

    @Test
    void onePieceIsNotLeftToAPrinterThatOnlyMakesTwo() {
        farm.get("P1S-2").model = BambuConst.PrinterModel.H2D;
        assertFalse(pool.anotherCanPrint(PAIR, "P1S-3", 1));
        assertTrue(pool.anotherCanPrint(PAIR, "P1S-3", 2));
    }

    /** The cutter error was reported 14 minutes before the print was stopped, and may have been cleared by then. */
    @Test
    void aFaultThatClearedJustBeforeTheEndStillHoldsThePrinter() {
        farm.get("P1S-3").last = new HmsCodes.SeenFault(0x0300800B, Instant.now().minus(Duration.ofMinutes(14)));
        assertTrue(fail("P1S-3", PART, ORDER, null));
        assertEquals(Set.of("P1S-3"), held);
        assertEquals(1, pool.getPool().size());
        assertEquals(0, queue.size("P1S-3"));
    }

    @Test
    void anOldFaultOrOneFromBeforeThePrintDoesNot() {
        final Fake p = farm.get("P1S-3");
        p.last = new HmsCodes.SeenFault(0x0300800B, Instant.now().minus(Duration.ofMinutes(31)));
        fail("P1S-3", PART, ORDER, null);
        assertTrue(held.isEmpty());
        final Instant now = Instant.now();
        p.last = new HmsCodes.SeenFault(0x0300800B, now.minus(Duration.ofMinutes(5)));
        assertTrue(HmsCodes.hardwareFault(detail("P1S-3").printer(), now.minus(Duration.ofMinutes(2)), now).isEmpty());
    }

    // -------------------------------------------------------------------------------------------------------------

    private boolean fail(final String printer, final MappingPart part, final OrderRef order, final DispatchQueueService.Retry retry) {
        final OffsetDateTime now = OffsetDateTime.now();
        queue.lastStarted.put(printer, new PrintQueueService.StartedJob(new PrintQueueService.QueueEntry(
                new BambuPrinter.CommandPPF("Panel.3mf", 1, false, false, false, false, false, List.of()), 10,
                GcodeSource.LIBRARY, order, part, null, retry), "Panel.3mf"));
        return queue.onJobEnded(new PrintHistoryService.PrintJob(printer, "Panel.3mf", now.minusMinutes(40), now, 2400, "Failed",
                10, "auto-start", order));
    }

    private BambuPrinters.PrinterDetail detail(final String name) {
        final Fake f = farm.get(name);
        final BambuPrinter p = proxy(BambuPrinter.class, (method, args) -> switch (method) {
            case "getName" -> name;
            case "getModel" -> f.model;
            case "getGCodeState" -> f.state;
            case "getPrintError" -> f.error;
            case "getLastHardwareError" -> Optional.ofNullable(f.last);
            case "getLastStopCommand" -> Optional.empty();
            case "getActiveHms" -> List.of();
            case "isBlocked" -> false;
            default -> throw new UnsupportedOperationException(method);
        });
        return new BambuPrinters.PrinterDetail(name, name, new AtomicBoolean(true), null, p, null, null);
    }

    private interface Answer {
        Object to(String method, Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(final Class<T> type, final Answer answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (p, m, a) -> answer.to(m.getName(), a));
    }

    @SuppressWarnings("unchecked")
    private static <T> jakarta.enterprise.inject.Instance<T> instance(final T value) {
        return proxy(jakarta.enterprise.inject.Instance.class, (method, args) -> value);
    }
}
