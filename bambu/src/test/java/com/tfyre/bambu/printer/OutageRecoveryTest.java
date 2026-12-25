package com.tfyre.bambu.printer;

import static com.tfyre.bambu.printer.BambuConst.GCodeState.FAILED;
import static com.tfyre.bambu.printer.BambuConst.GCodeState.FINISH;
import static com.tfyre.bambu.printer.BambuConst.GCodeState.IDLE;
import static com.tfyre.bambu.printer.BambuConst.GCodeState.OFFLINE;
import static com.tfyre.bambu.printer.BambuConst.GCodeState.PAUSE;
import static com.tfyre.bambu.printer.BambuConst.GCodeState.RUNNING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tfyre.bambu.BambuConfig;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Prints that end while the app is down. On 2026-12-24 the app was stopped at 00:20 and started at 11:54; the H2D's
 * clips finished in between, and the restart dropped them: not in the history, not in the hours, not on the order.
 */
class OutageRecoveryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final OrderRef ORDER = new OrderRef("etsy", "4100000013", "Etsy order #4100000013 (test)");
    private static final String FILE = "Shelf_Clip_H2D.gcode.3mf";
    private static final String NAME = "Shelf_Clip_H2D.gcode";

    @TempDir
    Path dir;

    private BambuConst.GCodeState state = OFFLINE;
    private boolean reported = true;
    private boolean fullStatus = true;
    private String job = NAME;
    private int remaining = 180;
    private final List<String> notified = new ArrayList<>();
    private final List<String> credited = new ArrayList<>();
    private final List<String> released = new ArrayList<>();
    private final List<Boolean> mayRequeue = new ArrayList<>();
    private final Map<String, Double> hours = new HashMap<>();
    private final List<Integer> trays = new ArrayList<>();
    private PrintHistoryService app;

    @BeforeEach
    void start() {
        app = newApp();
    }

    // --- ended while the app was down ---------------------------------------------------------------------------

    @Test
    void aFinishedPrintIsRecordedAndCountsForItsOrder() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(11), OffsetDateTime.now().minusHours(8));
        state = FINISH;
        app.tick();

        final PrintHistoryService.PrintJob j = only();
        assertEquals("Finished", j.result());
        assertEquals(FILE, j.file());
        assertEquals(ORDER, j.orderRef());
        assertEquals(3 * 3600, j.durationSeconds(), 120, "ended when the printer expected to, not when the app came back");
        assertEquals(List.of("4100000013"), credited);
        assertTrue(released.isEmpty());
        assertEquals(3.0, hours.get("H2D"), 0.05);
        assertEquals(List.of(1), trays, "the tray it was printed from, whatever is loaded now");
        assertTrue(notified.get(0).startsWith("finish|Print finished: " + FILE), notified.toString());
        assertTrue(notified.get(0).contains("it ended while the app was down"), notified.toString());
    }

    @Test
    void itIsRecordedOnce() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(4), OffsetDateTime.now().minusHours(1));
        state = FINISH;
        app.tick();
        app.tick();
        app = newApp();
        app.tick();
        assertEquals(1, app.getJobs().size());
        assertEquals(1, credited.size());
    }

    @Test
    void aFailedPrintIsNotRetriedBehindAnyonesBack() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(4), OffsetDateTime.now().minusHours(1));
        state = FAILED;
        app.tick();
        assertEquals("Failed", only().result());
        assertTrue(credited.isEmpty());
        assertEquals(List.of("4100000013"), released);
        assertEquals(List.of(false), mayRequeue);
        assertTrue(hours.isEmpty());
    }

    @Test
    void aPrinterThatNoLongerSaysLeavesItToAPerson() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(4), OffsetDateTime.now().minusHours(1));
        state = IDLE;
        app.tick();
        assertEquals("Unknown", only().result());
        assertTrue(credited.isEmpty());
        assertEquals(List.of("4100000013"), released);
        assertTrue(notified.stream().anyMatch(n -> n.startsWith("order_needs_requeue|") && n.contains("If the part is good, ship it")),
                notified.toString());
    }

    @Test
    void anotherJobsFinishIsNotThisOnes() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(4), OffsetDateTime.now().minusHours(1));
        state = FINISH;
        job = "something else";
        app.tick();
        assertEquals("Unknown", only().result());
        assertTrue(credited.isEmpty());
    }

    @Test
    void anotherPrintUnderWayIsNotCreditedToTheOldOrder() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(4), OffsetDateTime.now().minusHours(1));
        state = RUNNING;
        job = "something else";
        app.tick();
        assertEquals("Unknown", only().result());
        assertTrue(app.running("H2D").isPresent());
        assertTrue(app.runningOrder("H2D").isEmpty());
    }

    // --- still printing after the restart -----------------------------------------------------------------------

    @Test
    void aSlowPrinterDoesNotLoseItsRunningJob() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(1), OffsetDateTime.now().plusHours(2));
        state = OFFLINE;
        app.tick();
        app.tick();
        state = IDLE; // the default, before its first real report
        reported = false;
        app.tick();
        assertTrue(app.getJobs().isEmpty());
        reported = true;
        state = RUNNING;
        app.tick();
        assertEquals(Optional.of(ORDER), app.runningOrder("H2D"));
        state = FINISH;
        app.tick();
        assertEquals("Finished", only().result());
        assertEquals(1, credited.size());
    }

    @Test
    void theHoursOfTheOutageAreAddedWhileItStillPrints() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(2), OffsetDateTime.now().plusHours(3));
        state = RUNNING;
        remaining = 180;
        app.tick();
        assertEquals(2.0, hours.get("H2D"), 0.05);
        app.tick();
        assertEquals(2.0, hours.get("H2D"), 0.05);
    }

    @Test
    void timeSpentPausedIsNotPrinting() throws IOException {
        // Last seen 2 h ago with 3 h to go; still 4 h to go now, so it stood still for the whole time but printed none.
        printThenStop(OffsetDateTime.now().minusHours(2), OffsetDateTime.now().plusHours(1));
        state = RUNNING;
        remaining = 240;
        app.tick();
        assertEquals(0.0, hours.getOrDefault("H2D", 0d), 0.05);
    }

    @Test
    void waitsForTheFullStatusBeforeDecidingHowItEnded() throws IOException {
        printThenStop(OffsetDateTime.now().minusHours(4), OffsetDateTime.now().minusHours(1));
        state = FINISH;
        fullStatus = false;
        app.tick();
        assertTrue(app.getJobs().isEmpty());
        fullStatus = true;
        app.tick();
        assertEquals("Finished", only().result());
    }

    // --- stopped between the finish and the plate check ---------------------------------------------------------

    @Test
    void aPrintWaitingOnItsPlateCheckSurvivesARestart() throws IOException {
        final OffsetDateTime t = OffsetDateTime.now();
        final PrintHistoryService.PrintJob done = new PrintHistoryService.PrintJob("H2D", FILE, t.minusHours(3),
                t.minusMinutes(1), 10_740, "Finished", 80, "auto-start", ORDER);
        write(new PrintHistoryService.InFlight(Map.of(), Map.of(), List.of(new PrintHistoryService.EndedJob(done, 1))));
        app = newApp();
        state = FINISH;
        app.tick();
        app.tick();
        assertEquals("Finished", only().result());
        assertEquals(1, credited.size());
        assertTrue(inFlight().ended().isEmpty());
    }

    @Test
    void oneAlreadyInTheHistoryIsNotCountedAgain() throws IOException {
        final OffsetDateTime t = OffsetDateTime.now();
        final PrintHistoryService.PrintJob done = new PrintHistoryService.PrintJob("H2D", FILE, t.minusHours(3),
                t.minusMinutes(1), 10_740, "Finished", 80, "auto-start", ORDER);
        JsonStore.write(MAPPER, dir.resolve("bambu-history.json"), List.of(done));
        write(new PrintHistoryService.InFlight(Map.of(), Map.of(), List.of(new PrintHistoryService.EndedJob(done, 1))));
        app = newApp();
        state = FINISH;
        app.tick();
        assertEquals(1, app.getJobs().size());
        assertTrue(credited.isEmpty());
    }

    // --- the file ------------------------------------------------------------------------------------------------

    @Test
    void theFileFromBeforeThisExistedStillLoads() throws IOException {
        Files.writeString(dir.resolve("bambu-history-inflight.json"), """
                {"running": {"H2D": {"file": "%s", "started": "2026-12-24T05:17:21Z", "grams": 80.0, "trigger": "auto-start",
                 "orderRef": {"market": "etsy", "orderId": "4100000013", "label": "x"}}}, "pending": {}}""".formatted(FILE));
        app = newApp();
        state = FINISH;
        app.tick();
        assertEquals("Finished", only().result());
        assertEquals(1, credited.size());
    }

    @Test
    void anUnchangedPrintIsNotSavedEveryTick() {
        final OffsetDateTime t = OffsetDateTime.now();
        final PrintHistoryService.LastLook a = new PrintHistoryService.LastLook(t, true, NAME, t.plusHours(3), 1);
        assertFalse(PrintHistoryService.worthSaving(a, new PrintHistoryService.LastLook(t.plusSeconds(10), true, NAME, t.plusHours(3).plusMinutes(1), 1)));
        assertTrue(PrintHistoryService.worthSaving(a, new PrintHistoryService.LastLook(t.plusMinutes(5), true, NAME, t.plusHours(3), 1)));
        assertTrue(PrintHistoryService.worthSaving(a, new PrintHistoryService.LastLook(t.plusSeconds(10), false, NAME, t.plusHours(3), 1)));
        assertTrue(PrintHistoryService.worthSaving(null, a));
    }

    @Test
    void aRunningPrintIsWrittenDownWithWhatThePrinterSays() throws IOException {
        state = FINISH;
        app.tick();
        app.registerExpectedWeight("H2D", FILE, 80, "auto-start", ORDER);
        state = RUNNING;
        app.tick();
        final PrintHistoryService.LastLook look = inFlight().running().get("H2D").look();
        assertEquals(NAME, look.jobName());
        assertTrue(look.printing());
        assertEquals(1, look.tray());
        assertEquals(180, java.time.Duration.between(look.at(), look.expectedEnd()).toMinutes());
        state = PAUSE;
        app.tick();
        assertFalse(inFlight().running().get("H2D").look().printing());
    }

    // -------------------------------------------------------------------------------------------------------------

    /** A print the app last saw at {@code seen}, due at {@code due}, then a restart. */
    private void printThenStop(final OffsetDateTime seen, final OffsetDateTime due) throws IOException {
        write(new PrintHistoryService.InFlight(Map.of("H2D", new PrintHistoryService.RunningJob(FILE, seen, 80, "auto-start",
                ORDER, new PrintHistoryService.LastLook(seen, true, NAME, due, 1))), Map.of(), List.of()));
        app = newApp();
    }

    private void write(final PrintHistoryService.InFlight f) throws IOException {
        JsonStore.write(MAPPER, dir.resolve("bambu-history-inflight.json"), f);
    }

    private PrintHistoryService.InFlight inFlight() throws IOException {
        return MAPPER.readValue(dir.resolve("bambu-history-inflight.json").toFile(), PrintHistoryService.InFlight.class);
    }

    private PrintHistoryService.PrintJob only() {
        assertEquals(1, app.getJobs().size(), app.getJobs().toString());
        return app.getJobs().get(0);
    }

    private PrintHistoryService newApp() {
        final PrintHistoryService s = new PrintHistoryService();
        s.mapper = MAPPER;
        final BambuConfig.Ollama ollama = proxy(BambuConfig.Ollama.class, Map.of("emptyPlateCheck", false));
        s.config = proxy(BambuConfig.class, Map.of("historyFile", dir.resolve("bambu-history.json").toString(), "ollama", ollama));
        final BambuPrinter printer = (BambuPrinter) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { BambuPrinter.class },
                (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "H2D";
                    case "getGCodeState" -> state;
                    case "hasReportedState" -> reported;
                    case "getSubtaskName" -> state.isIdle() ? Optional.empty() : Optional.of(job);
                    case "getReportedJob" -> Optional.of(job);
                    case "getRemainingMinutes" -> state.isIdle() ? -1 : remaining;
                    case "getActiveTrayId" -> state.isPrinting() ? 1 : 254;
                    case "getLastPrintFile" -> Optional.of(FILE);
                    case "getFullStatus" -> fullStatus ? Optional.of(new BambuPrinter.Message(OffsetDateTime.now(), null, "")) : Optional.empty();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        s.printers = proxy(BambuPrinters.class, Map.of("getPrinters", List.of(printer), "getPrinterDetail", Optional.empty()));
        s.notificationService = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String printer, final String message) {
                notified.add(event + "|" + message);
            }

            @Override
            public void notifyEvent(final String event, final String printer, final String message, final byte[] imageJpeg) {
                notified.add(event + "|" + message);
            }
        };
        s.orderTracking = new OrderTrackingService() {
            @Override
            public synchronized boolean recordJobPrinted(final String market, final String orderId) {
                credited.add(orderId);
                return true;
            }

            @Override
            public synchronized boolean removeExpectedJobs(final String market, final String orderId, final int jobs, final boolean abandoned) {
                assertTrue(abandoned);
                released.add(orderId);
                return false;
            }
        };
        s.aiService = new PrintAiService() {
            @Override
            public Optional<byte[]> getSnapshot(final String printer) {
                return Optional.empty();
            }
        };
        s.spoolService = new SpoolService() {
            @Override
            public synchronized void recordUsage(final String printer, final int tray, final double grams) {
                trays.add(tray);
            }
        };
        s.maintenance = new MaintenanceService() {
            @Override
            public synchronized void addPrintHours(final String name, final double h) {
                if (h > 0) {
                    hours.merge(name, h, Double::sum);
                }
            }
        };
        s.events = new OrderEventService() {
            @Override
            public void record(final OrderRef ref, final String kind, final String printer, final String text) {
            }
        };
        s.plateYield = new PlateYieldService();
        s.queueServiceInstance = instance(new PrintQueueService() {
            @Override
            public boolean onJobEnded(final PrintHistoryService.PrintJob j, final boolean allowRequeue) {
                mayRequeue.add(allowRequeue);
                return false;
            }
        });
        s.cancellationInstance = instance(new OrderCancellationService() {
            @Override
            public boolean isCancelled(final String market, final String orderId) {
                return false;
            }
        });
        s.load();
        return s;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(final Class<T> type, final Map<String, Object> answers) {
        return (T) Proxy.newProxyInstance(OutageRecoveryTest.class.getClassLoader(), new Class<?>[] { type }, (p, m, a) -> {
            if (!answers.containsKey(m.getName())) {
                throw new UnsupportedOperationException(m.getName());
            }
            return answers.get(m.getName());
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> jakarta.enterprise.inject.Instance<T> instance(final T value) {
        return (jakarta.enterprise.inject.Instance<T>) Proxy.newProxyInstance(OutageRecoveryTest.class.getClassLoader(),
                new Class<?>[] { jakarta.enterprise.inject.Instance.class }, (p, m, a) -> value);
    }
}
