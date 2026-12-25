package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The day an order has to ship, and the reminder before it. */
class ShipByTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    private static final LocalDate DAY = LocalDate.of(2026, 3, 12);
    private static final LocalTime TEN = LocalTime.of(10, 0);

    @TempDir
    Path dir;
    private final List<String> sent = new ArrayList<>();
    private final List<EtsyApiClient.Receipt> open = new ArrayList<>();
    private OrderBoardService.Stage stage = OrderBoardService.Stage.WAITING;
    private ShipByService service;

    @BeforeEach
    void start() {
        open.add(receipt(1, DAY));
        service = service();
    }

    private static EtsyApiClient.Receipt receipt(final long id, final LocalDate day) {
        return new EtsyApiClient.Receipt(id, "Buyer", false, true, "Paid", Instant.EPOCH, List.of(), "", 0, 20,
                Optional.of(day.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant()));
    }

    private ShipByService service() {
        final ShipByService s = new ShipByService();
        s.mapper = new ObjectMapper();
        s.config = (BambuConfig) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { BambuConfig.class },
                (p, m, a) -> dir.resolve("bambu-maintenance.json").toString());
        s.etsyPolling = new EtsyOrderPollingService() {
            @Override
            public List<EtsyApiClient.Receipt> getReceipts() {
                return open;
            }
        };
        s.ebayPolling = new EbayOrderPollingService() {
            @Override
            public List<EbayApiClient.Order> getOrders() {
                return List.of();
            }
        };
        s.board = new OrderBoardService() {
            @Override
            public Entry entry(final String market, final String orderId, final String label) {
                return new Entry(stage, 1, 3, 0, 0, 0, 2);
            }
        };
        s.quietHours = new BedWaitingService() {
            @Override
            boolean quiet(final LocalTime t) {
                return t.isBefore(LocalTime.of(9, 0));
            }
        };
        s.notifications = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String printer, final String message) {
                sent.add(event + "|" + message);
            }
        };
        s.load();
        return s;
    }

    @Test
    void offUntilADayIsPicked() {
        service.remind(DAY, TEN);
        assertTrue(sent.isEmpty());
    }

    @Test
    void remindsOnceFromTheChosenDayOn() {
        service.setDaysBefore(Optional.of(1));
        service.remind(DAY.minusDays(2), TEN);
        assertTrue(sent.isEmpty());
        service.remind(DAY.minusDays(1), LocalTime.of(8, 30));
        assertTrue(sent.isEmpty(), "quiet hours");
        service.remind(DAY.minusDays(1), TEN);
        assertEquals(List.of("ship_by|1 order to ship soon:\n- Etsy order #1 (Buyer), ship by tomorrow: waiting for a printer (1 of 3 done)"), sent);
        service.remind(DAY, TEN);
        service = service();
        assertEquals(Optional.of(1), service.getDaysBefore());
        service.remind(DAY, TEN);
        assertEquals(1, sent.size(), "a restart doesn't repeat it");
        open.add(receipt(2, DAY));
        service.remind(DAY, TEN);
        assertEquals(2, sent.size());
        assertTrue(sent.get(1).contains("#2 (Buyer), ship by today"), sent.get(1));
    }

    @Test
    void aLateOrderIsCalledLate() {
        stage = OrderBoardService.Stage.READY;
        service.setDaysBefore(Optional.of(0));
        service.remind(DAY.plusDays(2), TEN);
        assertTrue(sent.get(0).endsWith("ship by Thu, Mar 12 (late): ready to ship (1 of 3 done)")
                || sent.get(0).endsWith("ship by Thu, Mar 12 (late): ready to ship"), sent.get(0));
    }

    @Test
    void theEndOfEbaysDayIsStillThatDayFurtherEast() {
        final EbayApiClient.Order o = new EbayApiClient.Order("77", "buyer", Instant.EPOCH, "NOT_STARTED", List.of(), "", false, 0, 0,
                Optional.of(Instant.parse("2026-03-13T06:59:59Z")));
        assertEquals(Optional.of(DAY), ShipByService.day(o, NEW_YORK));
        assertEquals(Optional.of(DAY), ShipByService.day(o, ZoneId.of("America/Los_Angeles")));
    }

    @Test
    void theFirstDateOfAnOrderCounts() throws Exception {
        final ObjectMapper m = new ObjectMapper();
        assertEquals(Optional.of(Instant.ofEpochSecond(1773300000)), EtsyApiClient.shipBy(m.readTree("""
                {"transactions": [{"expected_ship_date": 1773400000}, {"expected_ship_date": 1773300000}, {"expected_ship_date": null}]}""")));
        assertEquals(Optional.empty(), EtsyApiClient.shipBy(m.readTree("{\"transactions\": [{}]}")));
        assertEquals(Optional.of(Instant.parse("2026-03-12T07:59:59Z")), EbayApiClient.shipBy(m.readTree("""
                {"lineItems": [{"lineItemFulfillmentInstructions": {"shipByDate": "2026-03-14T07:59:59.000Z"}},
                {"lineItemFulfillmentInstructions": {"shipByDate": "2026-03-12T07:59:59.000Z"}}, {}]}""")));
    }
}
