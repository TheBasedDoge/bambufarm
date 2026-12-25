package com.tfyre.bambu.printer;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Saved history came back in UTC, which put evening prints on the next day. */
class PrintHistoryZoneTest {

    @Test
    void readsBackInTheZoneOfThisComputer() {
        final OffsetDateTime utc = OffsetDateTime.parse("2026-12-21T03:30:00Z");
        final OffsetDateTime local = PrintHistoryService.local(utc);
        assertEquals(utc.toInstant(), local.toInstant());
        assertEquals(utc.atZoneSameInstant(ZoneId.systemDefault()).toLocalDate(), local.toLocalDate());
        assertEquals(ZoneId.systemDefault().getRules().getOffset(utc.toInstant()), local.getOffset());
    }

    @Test
    void aJobWithNoEndStaysThatWay() {
        assertNull(PrintHistoryService.local((OffsetDateTime) null));
    }
}
