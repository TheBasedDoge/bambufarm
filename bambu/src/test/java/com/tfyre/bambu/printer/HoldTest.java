package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 2026-11-22: the H2D sat held for nine days unnoticed; P1P clogged and needed a hold by hand. */
@DisplayName("Printer holds")
class HoldTest {

    @Test
    void holdsWrittenBeforeKindsExistedReadAsHardwareFaults() throws Exception {
        final String old = """
                {"H2D":{"reason":"0300-4002: Auto Bed Leveling failed","since":"2026-11-13T13:40:11.241667134Z"}}""";
        final Map<String, FaultHoldService.Hold> m = new ObjectMapper().readValue(old, new TypeReference<>() {
        });
        final FaultHoldService.Hold h = m.get("H2D");
        assertFalse(h.manual());
        assertEquals("hardware fault", h.shortReason());
        assertTrue(h.age().startsWith("since "), h.age());
    }

    @Test
    void manualHoldShowsItsReasonAndAge() {
        final FaultHoldService.Hold h = new FaultHoldService.Hold("clogged",
                Instant.now().minus(Duration.ofMinutes(90)).toString(), FaultHoldService.MANUAL, "Dashboard");
        assertTrue(h.manual());
        assertEquals("clogged", h.shortReason());
        assertEquals("for 1h 30m", h.age());
        assertEquals("on hold", new FaultHoldService.Hold(" ", Instant.now().toString(), FaultHoldService.MANUAL, "").shortReason());
    }

    @Test
    void writtenHoldsDoNotCarryDerivedFields() throws Exception {
        final String json = new ObjectMapper().writeValueAsString(new FaultHoldService.Hold("clogged", "2026-11-22T06:30:00Z",
                FaultHoldService.MANUAL, "MCP agent"));
        assertFalse(json.contains("shortReason") || json.contains("\"manual\":") || json.contains("\"age\""), json);
        assertTrue(json.contains("\"kind\":\"manual\""), json);
    }
}
