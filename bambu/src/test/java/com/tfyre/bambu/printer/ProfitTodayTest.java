package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** "Est. profit today" on the Overview: orders received today, less fees, label and filament. */
class ProfitTodayTest {

    private static final MappingPart ORGANIZER = new MappingPart(GcodeSource.LIBRARY, "Shelf/Organizer.gcode.3mf", 1, 1);
    private static final SalesService.Settings SETTINGS = new SalesService.Settings(10, 0.50, 4.00);

    @Test
    void anEtsyOrderReceivedToday() {
        // $30 items + $5 shipping. Fees 10% of 35 + 0.50 = 4.00. Label: no Etsy labels on record, so the $4.00
        // setting. Filament: 50 g at $20/kg = 1.00. Profit 35 - 4 - 4 - 1 = 26.
        final ProfitCalculator.Today t = calculator(List.of(
                sale("etsy", "1", todayAt(10), 30, 5, 0, "m1", false),
                sale("etsy", "2", Instant.now().minusSeconds(3 * 86400), 99, 0, 0, "m1", false), // another day
                sale("etsy", "3", todayAt(11), 50, 0, 0, "m1", true))) // cancelled
                .today();
        assertEquals(1, t.orders());
        assertEquals(35.0, t.income(), 1e-9);
        assertEquals(26.0, t.profit(), 1e-9);
        assertTrue(t.estimated());
        assertFalse(t.incomplete());
    }

    /** eBay hasn't assessed its fee on a fresh order: the recent rate stands in for it. */
    @Test
    void aFreshEbayOrderUsesTheRecentFeeRate() {
        final List<SalesService.Sale> sales = List.of(
                sale("ebay", "old", Instant.now().minusSeconds(10 * 86400), 90, 10, 13, "", false), // 13% of 100
                sale("ebay", "new", todayAt(9), 20, 0, 0, "m1", false));
        assertEquals(0.13, ProfitCalculator.ebayFeeRate(sales, Instant.now().minusSeconds(90 * 86400)), 1e-9);
        // 20 - 2.60 fee - 4.00 label - 1.00 filament
        assertEquals(12.40, calculator(sales).today().profit(), 1e-9);
    }

    @Test
    void anUnmappedLineIsFlaggedIncomplete() {
        final ProfitCalculator.Today t = calculator(List.of(sale("etsy", "1", todayAt(10), 30, 0, 0, "", false))).today();
        assertTrue(t.incomplete());
    }

    @Test
    void noOrdersIsZero() {
        final ProfitCalculator.Today t = calculator(List.of()).today();
        assertEquals(0, t.orders());
        assertEquals(0.0, t.profit(), 1e-9);
    }

    // -------------------------------------------------------------------------------------------------------------

    private static Instant todayAt(final int hour) {
        // Clamp to now: an order "at 11:00" can't be in the future if the test runs at 08:00.
        final Instant at = LocalDate.now(ZoneId.systemDefault()).atTime(hour, 0).atZone(ZoneId.systemDefault()).toInstant();
        return at.isAfter(Instant.now()) ? LocalDate.now(ZoneId.systemDefault()).atStartOfDay(ZoneId.systemDefault()).toInstant().plusSeconds(hour) : at;
    }

    private static SalesService.Sale sale(final String market, final String orderId, final Instant at, final double revenue,
            final double shipping, final double fee, final String mapping, final boolean cancelled) {
        return new SalesService.Sale(market, orderId, orderId + "-1", at.toString(), "L" + orderId, "Organizer", mapping, 1,
                revenue, shipping, 1.0, fee, cancelled);
    }

    private static ProfitCalculator calculator(final List<SalesService.Sale> sales) {
        final ProfitCalculator c = new ProfitCalculator();
        c.salesService = new SalesService() {
            @Override
            public synchronized List<Sale> getSales() {
                return sales;
            }

            @Override
            public synchronized Settings getSettings() {
                return SETTINGS;
            }

            @Override
            public synchronized LabelCosts labelCosts(final Instant from) {
                return new LabelCosts(Map.of(), 0, false, 0, 0, 0, false, SETTINGS.labelCost());
            }
        };
        c.history = new PrintHistoryService() {
            @Override
            public synchronized List<PrintJob> getJobs() {
                final OffsetDateTime s = OffsetDateTime.now(ZoneOffset.UTC).minusDays(5);
                return List.of(new PrintJob("P1S", "Organizer.gcode.3mf", s, s.plusHours(2), 7200, "Finished", 50, "auto-start", null));
            }
        };
        c.etsyMappings = new EtsyMappingService() {
            @Override
            public java.util.Optional<MappingEntry> entry(final String key) {
                return "m1".equals(key) ? java.util.Optional.of(new MappingEntry(List.of(ORGANIZER))) : java.util.Optional.empty();
            }
        };
        c.ebayMappings = new EbayMappingService() {
            @Override
            public java.util.Optional<MappingEntry> entry(final String key) {
                return "m1".equals(key) ? java.util.Optional.of(new MappingEntry(List.of(ORGANIZER))) : java.util.Optional.empty();
            }
        };
        c.config = (BambuConfig) Proxy.newProxyInstance(BambuConfig.class.getClassLoader(), new Class<?>[] { BambuConfig.class },
                (p, m, a) -> switch (m.getName()) {
                    case "costPerKg" -> 20.0;
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        return c;
    }
}
