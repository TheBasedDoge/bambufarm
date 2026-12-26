package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A printer that keeps jamming is held until a person releases it. */
class JamRestTest {

    private static final int CLOGGED = 0x07008007;
    private static final int STUCK = 0x07008003;

    @TempDir
    Path dir;

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> notified = new ArrayList<>();
    private BambuConst.GCodeState state = BambuConst.GCodeState.RUNNING;
    private int error;
    private Instant now = Instant.parse("2026-12-21T18:40:00Z");
    private BambuConfig config;
    private BambuPrinters printers;
    private NotificationService notifications;
    private FaultHoldService holds;
    private JamRestService rest;

    @BeforeEach
    void start() {
        config = proxy(BambuConfig.class, (name, args) -> switch (name) {
            case "maintenanceFile" -> dir.resolve("bambu-maintenance.json").toString();
            default -> throw new UnsupportedOperationException(name);
        });
        final BambuPrinter printer = proxy(BambuPrinter.class, (name, args) -> switch (name) {
            case "hasReportedState" -> true;
            case "getPrintError" -> error;
            case "getModel" -> BambuConst.PrinterModel.P1S;
            case "getGCodeState" -> state;
            default -> throw new UnsupportedOperationException(name);
        });
        final BambuPrinters.PrinterDetail detail = new BambuPrinters.PrinterDetail("P1S", "P1S", new AtomicBoolean(true), null,
                printer, null, null);
        printers = proxy(BambuPrinters.class, (name, args) -> switch (name) {
            case "getPrintersDetail" -> List.of(detail);
            case "getPrinter" -> Optional.of(printer);
            default -> throw new UnsupportedOperationException(name);
        });
        notifications = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String printerName, final String message) {
                notified.add(event + "|" + message);
            }
        };
        restart();
    }

    private void restart() {
        holds = new FaultHoldService();
        holds.config = config;
        holds.mapper = mapper;
        holds.printers = printers;
        holds.notifications = proxy(jakarta.enterprise.inject.Instance.class, (name, args) -> notifications);
        holds.load();
        rest = new JamRestService();
        rest.config = config;
        rest.mapper = mapper;
        rest.printers = printers;
        rest.holds = holds;
        rest.notifications = notifications;
        rest.load();
        rest.check(now);
    }

    /** The error shows for a minute, then the printer is quiet until {@code quiet} later. */
    private void jam(final int code, final Duration quiet) {
        error = code;
        rest.check(now);
        rest.check(now.plusSeconds(60));
        error = 0;
        rest.check(now.plusSeconds(70));
        now = now.plus(quiet);
    }

    @Test
    void offUnlessSwitchedOn() {
        for (int i = 0; i < 5; i++) {
            jam(CLOGGED, Duration.ofHours(2));
        }
        assertFalse(rest.isEnabled());
        assertFalse(holds.isHeld("P1S"));
        assertFalse(Files.exists(dir.resolve("bambu-jam-rest.json")));
    }

    @Test
    void restsAfterTheThirdJamAndSaysWhy() {
        rest.set(true, 3, 3);
        jam(CLOGGED, Duration.ofHours(21));
        jam(CLOGGED, Duration.ofHours(23));
        assertFalse(holds.isHeld("P1S"));
        restart();
        jam(CLOGGED, Duration.ofHours(1));
        final FaultHoldService.Hold hold = holds.get("P1S").orElseThrow();
        assertEquals("jammed 3 times in 3 days", hold.reason());
        assertEquals("keeps jamming", hold.shortReason());
        assertFalse(hold.manual());
        assertEquals(1, notified.size());
        assertTrue(notified.getFirst().startsWith("jam_rest|P1S is resting: it jammed 3 times in 3 days. The latest: "), notified.getFirst());
    }

    @Test
    void oldJamsDoNotCount() {
        rest.set(true, 2, 1);
        jam(CLOGGED, Duration.ofHours(25));
        jam(CLOGGED, Duration.ofHours(25));
        assertFalse(holds.isHeld("P1S"));
    }

    @Test
    void oneJamReportedOverAndOverCountsOnce() {
        rest.set(true, 2, 3);
        jam(CLOGGED, Duration.ofMinutes(4));
        jam(STUCK, Duration.ofMinutes(20));
        jam(CLOGGED, Duration.ofHours(3));
        // Left standing overnight, and still there right after a retry
        rest.set(true, 3, 3);
        error = CLOGGED;
        for (int minute = 0; minute < 600; minute++) {
            rest.check(now.plus(Duration.ofMinutes(minute)));
        }
        now = now.plus(Duration.ofMinutes(601));
        error = 0;
        rest.check(now);
        jam(CLOGGED, Duration.ofHours(1));
        assertFalse(holds.isHeld("P1S"));
        jam(CLOGGED, Duration.ofHours(1));
        assertTrue(holds.isHeld("P1S"));
    }

    @Test
    void aPrinterThatJamsEveryTwentyMinutesStillRests() {
        rest.set(true, 3, 1);
        for (int i = 0; i < 6; i++) {
            jam(CLOGGED, Duration.ofMinutes(20));
        }
        assertTrue(holds.isHeld("P1S"));
    }

    @Test
    void aReleasedPrinterStartsFromNone() {
        rest.set(true, 2, 3);
        jam(CLOGGED, Duration.ofHours(2));
        jam(CLOGGED, Duration.ofHours(2));
        assertTrue(holds.release("P1S", "test"));
        jam(CLOGGED, Duration.ofHours(2));
        assertFalse(holds.isHeld("P1S"));
        jam(CLOGGED, Duration.ofHours(2));
        assertTrue(holds.isHeld("P1S"));
    }

    @Test
    void aHoldByHandIsLeftAlone() {
        rest.set(true, 2, 3);
        jam(CLOGGED, Duration.ofHours(2));
        holds.holdManual("P1S", "nozzle swap", "test");
        jam(CLOGGED, Duration.ofHours(2));
        assertEquals("nozzle swap", holds.get("P1S").orElseThrow().reason());
        assertTrue(notified.isEmpty());
    }

    @Test
    void finishingTheJammedPrintRaisesNoSecondAlert() {
        rest.set(true, 2, 3);
        jam(CLOGGED, Duration.ofHours(2));
        state = BambuConst.GCodeState.PAUSE;
        jam(CLOGGED, Duration.ofMinutes(5));
        holds.watchPrintingWhileHeld();
        state = BambuConst.GCodeState.RUNNING;
        holds.watchPrintingWhileHeld();
        assertEquals(1, notified.size());
        state = BambuConst.GCodeState.FINISH;
        holds.watchPrintingWhileHeld();
        state = BambuConst.GCodeState.RUNNING;
        holds.watchPrintingWhileHeld();
        assertEquals(2, notified.size());
        assertTrue(notified.getLast().startsWith("fault_hold|P1S is printing but still held (keeps jamming"), notified.getLast());
    }

    @Test
    void theLimitsAreKeptWithinReason() {
        rest.set(true, 0, 500);
        restart();
        assertEquals("2 jams in 30 days", rest.describe());
        rest.set(false, 4, 1);
        assertEquals("off", rest.describe());
        assertEquals(4, rest.getJams());
    }

    @Test
    void whatCountsAsAJam() {
        for (final int code : List.of(CLOGGED, STUCK, 0x07018004, 0x07FF8004, 0x07008013, 0x18008007, 0x0300801E)) {
            assertTrue(HmsCodes.isJam(code), Integer.toHexString(code));
        }
        // None, out of filament, a badly feeding spool, "is filament coming out?", spaghetti, cancelled, bed levelling
        for (final int code : List.of(0, 0x07008011, 0x07008010, 0x07008005, 0x07008006, 0x07FF8007, 0x07FF8003, 0x03008003,
                0x0300400C, 0x03004002)) {
            assertFalse(HmsCodes.isJam(code), Integer.toHexString(code));
        }
    }

    private interface Answer {
        Object to(String method, Object[] args);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(final Class<?> type, final Answer answer) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type }, (p, m, a) -> answer.to(m.getName(), a));
    }
}
