package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.printer.BambuConst.GCodeState;
import com.tfyre.bambu.printer.PausedPrintService.Pause;
import com.tfyre.bambu.printer.PausedPrintService.Step;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Test;

/** P1P, 2026-12-23: paused 26 hours on one missed alert. */
class PausedPrintTest {

    private static final Instant T0 = Instant.parse("2026-12-23T19:58:00Z");

    /** Looks once a minute and returns the minutes at which a reminder went out. */
    private static List<Integer> reminders(final int minutes, final IntFunction<GCodeState> state, final IntPredicate quiet) {
        final List<Integer> out = new ArrayList<>();
        Pause p = null;
        for (int m = 0; m <= minutes; m++) {
            final Step s = PausedPrintService.step(p, state.apply(m), T0.plusSeconds(m * 60L), quiet.test(m));
            p = s.pause();
            if (s.remind()) {
                out.add(m);
            }
        }
        return out;
    }

    @Test
    void remindsAfterHalfAnHourThenEveryHour() {
        assertEquals(List.of(30, 90, 150, 210), reminders(230, m -> GCodeState.PAUSE, m -> false));
    }

    @Test
    void waitsForQuietHoursToEnd() {
        assertEquals(List.of(30, 500, 560), reminders(600, m -> GCodeState.PAUSE, m -> m >= 60 && m < 500));
    }

    @Test
    void aShortPauseOrAResumeSaysNothingMore() {
        assertTrue(reminders(300, m -> m < 29 ? GCodeState.PAUSE : GCodeState.RUNNING, m -> false).isEmpty());
        assertEquals(List.of(30), reminders(300, m -> m < 60 ? GCodeState.PAUSE : GCodeState.RUNNING, m -> false));
    }

    @Test
    void aSecondPauseStartsItsOwnWait() {
        assertEquals(List.of(30, 80), reminders(100, m -> m >= 40 && m < 50 ? GCodeState.RUNNING : GCodeState.PAUSE, m -> false));
    }

    /** A restart and a dropped connection both read OFFLINE for a while. */
    @Test
    void losingSightOfThePrinterKeepsTheWait() {
        assertEquals(List.of(30, 90), reminders(100, m -> m >= 10 && m < 20 ? GCodeState.OFFLINE : GCodeState.PAUSE, m -> false));
    }

    @Test
    void aPauseRememberedFromBeforeARestartIsDueAtOnce() {
        final Step s = PausedPrintService.step(new Pause(T0.getEpochSecond(), 0), GCodeState.PAUSE, T0.plusSeconds(7200), false);
        assertTrue(s.remind());
        assertEquals(T0.getEpochSecond(), s.pause().since());
    }

    @Test
    void anEndedPrintForgetsThePause() {
        assertNull(PausedPrintService.step(new Pause(1, 1), GCodeState.FAILED, T0, false).pause());
    }
}
