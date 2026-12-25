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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What happens to an order when a waiting job is removed, started or can't be started. */
class DispatchEndsTest {

    private static final String PRINTER = "P1S-3";
    private static final MappingPart PART = new MappingPart(GcodeSource.LIBRARY, "Shelf/Panel.3mf", 1, 1);
    private static final OrderRef ORDER = new OrderRef("etsy", "4100000021", "Etsy order #4100000021 (test)");

    private record Alert(String event, String message, byte[] picture) {
    }

    @TempDir
    Path dir;

    private final List<Alert> alerts = new ArrayList<>();
    private boolean cancelled;
    private boolean autoStart = true;
    /** Null: the start works. */
    private String startError;
    private DispatchQueueService pool;
    private PrintQueueService queue;
    private OrderTrackingService tracking;

    @BeforeEach
    void start() {
        final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        final BambuConfig config = proxy(BambuConfig.class, (name, args) -> switch (name) {
            case "maintenanceFile" -> dir.resolve("bambu-maintenance.json").toString();
            case "queueFile" -> dir.resolve("bambu-queue.json").toString();
            default -> throw new UnsupportedOperationException(name);
        });
        final BambuPrinter printer = proxy(BambuPrinter.class, (method, args) -> switch (method) {
            case "getName" -> PRINTER;
            case "getModel" -> BambuConst.PrinterModel.P1S;
            case "getGCodeState" -> GCodeState.FINISH;
            case "isBlocked" -> false;
            default -> throw new UnsupportedOperationException(method);
        });
        final BambuPrinters.PrinterDetail detail = new BambuPrinters.PrinterDetail(PRINTER, PRINTER, new AtomicBoolean(true), null,
                printer, null, null);
        final NotificationService notifications = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String name, final String message) {
                alerts.add(new Alert(event, message, null));
            }

            @Override
            public void notifyEvent(final String event, final String name, final String message, final byte[] jpeg) {
                alerts.add(new Alert(event, message, jpeg));
            }
        };
        final OrderEventService events = new OrderEventService() {
            @Override
            public void record(final OrderRef ref, final String kind, final String name, final String text) {
            }
        };
        tracking = new OrderTrackingService();
        tracking.mapper = mapper;
        tracking.config = config;
        queue = new PrintQueueService() {
            @Override
            public synchronized void startNext(final String name, final String trigger, final Runnable onSuccess,
                    final Consumer<String> onError) {
                if (startError == null) {
                    onSuccess.run();
                } else {
                    onError.accept(startError);
                }
            }
        };
        queue.mapper = mapper;
        queue.config = config;
        pool = new DispatchQueueService();
        pool.mapper = mapper;
        pool.config = config;
        pool.queueService = queue;
        pool.tracking = tracking;
        pool.events = events;
        pool.notificationService = notifications;
        pool.printers = proxy(BambuPrinters.class, (name, args) -> switch (name) {
            case "getPrintersDetail" -> List.of(detail);
            case "getPrinterDetail" -> Optional.of(detail);
            default -> throw new UnsupportedOperationException(name);
        });
        pool.cancellations = instance(new OrderCancellationService() {
            @Override
            public boolean isCancelled(final String market, final String orderId) {
                return cancelled;
            }
        });
        pool.faultHold = new FaultHoldService() {
            @Override
            public boolean isHeld(final String name) {
                return false;
            }
        };
        pool.autoQueueService = new AutoQueueService() {
            @Override
            public boolean isPrinterEnabled(final String name) {
                return true;
            }

            @Override
            public Optional<Candidate> resolveSlot(final BambuPrinters.PrinterDetail d, final MappingPart part) {
                return Optional.of(new Candidate(d, true, 1));
            }

            @Override
            public Optional<Candidate> resolveForStart(final BambuPrinters.PrinterDetail d, final MappingPart part) {
                return resolveSlot(d, part);
            }
        };
        pool.autoStartService = new AutoStartService() {
            @Override
            public boolean isGloballyEnabled() {
                return true;
            }

            @Override
            public boolean isEnabled(final String name) {
                return autoStart;
            }
        };
        pool.simulation = new SimulationService() {
            @Override
            public boolean isEnabled() {
                return true;
            }
        };
        pool.bedClear = new BedClearService() {
            @Override
            public boolean hasPass(final String name) {
                return true;
            }

            @Override
            public boolean usePass(final String name) {
                return true;
            }
        };
        pool.aiService = new PrintAiService() {
            @Override
            public boolean isConfigured() {
                return true;
            }

            @Override
            public boolean isEnabled() {
                return true;
            }

            @Override
            public Optional<CheckRecord> getLastCheck(final String name) {
                return Optional.of(new CheckRecord(Instant.now().minusSeconds(7200), name, "bed-clear", "auto-start", "",
                        false, OllamaService.Severity.OK, "Objects: a part from two hours ago", new byte[] { 1 }));
            }
        };
        pool.queuer = new GcodeMappingQueuer() {
            @Override
            public Optional<String> queuePart(final MappingPart part, final String name, final Integer slot, final OrderRef ref,
                    final String jobId, final DispatchQueueService.Retry retry) {
                queue.add(name, new PrintQueueService.QueueEntry(new BambuPrinter.CommandPPF("Panel.3mf", 1, false, false,
                        false, false, false, List.of()), 10, GcodeSource.LIBRARY, ref, part, jobId, retry));
                return Optional.empty();
            }
        };
    }

    private long count(final String event) {
        return alerts.stream().filter(a -> event.equals(a.event())).count();
    }

    private void waiting(final int jobs, final int printed) {
        tracking.addExpectedJobs(ORDER.market(), ORDER.orderId(), jobs + printed);
        for (int i = 0; i < printed; i++) {
            tracking.recordJobPrinted(ORDER.market(), ORDER.orderId());
        }
        for (int i = 0; i < jobs; i++) {
            pool.enqueue(PART, ORDER);
        }
    }

    private void removeOne() {
        assertTrue(pool.remove(pool.getPool().get(0).id()));
    }

    @Test
    void takingAwayTheLastWaitingJobMakesTheOrderReady() {
        waiting(2, 1);
        removeOne();
        assertEquals(0, count("order_printed"), "one is still to be printed");
        removeOne();
        assertEquals(1, count("order_printed"));
    }

    @Test
    void anOrderOfWhichNothingWasPrintedIsNotReady() {
        waiting(1, 0);
        removeOne();
        assertEquals(0, count("order_printed"));
    }

    @Test
    void anOrderShortAFailedPartIsNotReady() {
        waiting(2, 1);
        assertFalse(tracking.removeExpectedJobs(ORDER.market(), ORDER.orderId(), 1, true));
        removeOne();
        assertEquals(0, count("order_printed"));
    }

    @Test
    void aCancelledOrderIsNotReady() {
        waiting(1, 1);
        cancelled = true;
        removeOne();
        assertEquals(0, count("order_printed"));
    }

    @Test
    void aStartWithoutACheckDoesNotQuoteAnOldOne() {
        waiting(1, 0);
        pool.dispatchNow();
        final Alert a = alerts.stream().filter(x -> "auto_start".equals(x.event())).findFirst().orElseThrow();
        assertTrue(a.message().contains("Bed marked clear by hand"), a.message());
        assertFalse(a.message().contains("two hours ago"), a.message());
        assertNull(a.picture());
    }

    @Test
    void aJobThatCouldNotStartIsNotLeftInAQueueNothingStarts() {
        autoStart = false;
        startError = PRINTER + ": FTP login failed";
        waiting(1, 0);
        final String id = pool.getPool().get(0).id();
        pool.dispatchNow();
        assertEquals(0, queue.size(PRINTER));
        assertEquals(List.of(id), pool.getPool().stream().map(DispatchQueueService.PendingJob::id).toList());
    }

    @Test
    void withAutoStartOnThePrinterTriesAgainItself() {
        startError = PRINTER + ": FTP login failed";
        waiting(1, 0);
        pool.dispatchNow();
        assertEquals(1, queue.size(PRINTER));
        assertTrue(pool.getPool().isEmpty());
    }

    // -------------------------------------------------------------------------------------------------------------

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
