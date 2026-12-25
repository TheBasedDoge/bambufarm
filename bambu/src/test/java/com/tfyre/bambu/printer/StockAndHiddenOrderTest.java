package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** An order whose printed part is on the shelf and whose other line is a hidden listing that is never printed. */
class StockAndHiddenOrderTest {

    private static final MappingPart ORGANIZER = new MappingPart(GcodeSource.LIBRARY, "Shelf/Organizer.3mf", 1, 1,
            null, "PETG", "Black");
    private static final long MAPPED = 1;
    private static final long DIGITAL = 2;

    @TempDir
    Path dir;

    private final List<String> alerts = new ArrayList<>();
    private final List<Integer> taken = new ArrayList<>();
    private boolean simulating;
    private OrderTrackingService tracking;
    private AutoQueueService autoQueue;
    private StockService stock;

    @BeforeEach
    void setUp() throws Exception {
        final BambuConfig config = (BambuConfig) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{BambuConfig.class}, (p, m, a) -> switch (m.getName()) {
                    case "maintenanceFile" -> dir.resolve("bambu-maintenance.json").toString();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        tracking = new OrderTrackingService();
        tracking.mapper = mapper;
        tracking.config = config;
        autoQueue = new AutoQueueService();
        autoQueue.mapper = mapper;
        autoQueue.config = config;
        autoQueue.tracking = tracking;
        autoQueue.events = new QuietEvents();
        autoQueue.simulation = new SimulationService() {
            @Override
            public boolean isEnabled() {
                return simulating;
            }
        };
        autoQueue.notificationService = new NotificationService() {
            @Override
            public void notifyEvent(final String event, final String printer, final String message) {
                alerts.add(event);
            }
        };
        autoQueue.setEnabled(true);
        stock = new StockService() {
            @Override
            public synchronized void commitCoverage(final String market, final String orderId,
                    final PlannedCoverage planned, final String orderLabel) {
                taken.add(planned.pieces());
            }
        };
    }

    @Test
    void etsyOrderIsAcceptedFromStock() throws Exception {
        shelve(1);
        tracking.hideListing("etsy", String.valueOf(DIGITAL));
        assertTrue(etsy().autoQueueOrder(receipt()));
        assertEquals(List.of(1), taken);
        assertTrue(tracking.queuedAt("etsy", "77").isPresent());
    }

    @Test
    void ebayOrderIsAcceptedFromStock() throws Exception {
        shelve(1);
        tracking.hideListing("ebay", String.valueOf(DIGITAL));
        assertTrue(ebay().autoQueueOrder(ebayOrder()));
        assertEquals(List.of(1), taken);
        assertTrue(tracking.queuedAt("ebay", "77").isPresent());
    }

    /** Unmapped but not hidden: somebody has to look at it, and the stock stays put. */
    @Test
    void anUnmappedLineThatIsNotHiddenStillAlerts() throws Exception {
        shelve(1);
        assertFalse(etsy().autoQueueOrder(receipt()));
        assertEquals(List.of("auto_queue_skipped"), alerts);
        assertNothingTaken();
    }

    @Test
    void simulateModeLeavesTheOrderAloneAndSaysSo() throws Exception {
        shelve(1);
        tracking.hideListing("etsy", String.valueOf(DIGITAL));
        simulating = true;
        assertFalse(etsy().autoQueueOrder(receipt()));
        assertEquals(List.of("simulate_mode"), alerts);
        assertNothingTaken();
    }

    @Test
    void autoQueueOffLeavesTheOrderAlone() throws Exception {
        shelve(1);
        tracking.hideListing("etsy", String.valueOf(DIGITAL));
        autoQueue.setEnabled(false);
        assertFalse(etsy().autoQueueOrder(receipt()));
        assertNothingTaken();
    }

    /** Nothing on the shelf and nothing to print: still ignored without marking anything. */
    @Test
    void onlyHiddenListingsAreStillIgnored() throws Exception {
        tracking.hideListing("etsy", String.valueOf(DIGITAL));
        final EtsyApiClient.Receipt digitalOnly = receipt(List.of(line(DIGITAL)));
        assertFalse(etsy().autoQueueOrder(digitalOnly));
        assertEquals(List.of(), alerts);
        assertNothingTaken();
    }

    private void assertNothingTaken() {
        assertEquals(List.of(), taken);
        assertTrue(tracking.queuedAt("etsy", "77").isEmpty());
    }

    @SuppressWarnings("unchecked")
    private void shelve(final int pieces) throws Exception {
        final Field f = StockService.class.getDeclaredField("stock");
        f.setAccessible(true);
        ((Map<String, Integer>) f.get(stock)).put(StockService.partKey(ORGANIZER), pieces);
    }

    private EtsyOrderPollingService etsy() {
        final EtsyOrderPollingService s = new EtsyOrderPollingService();
        s.events = new QuietEvents();
        s.tracking = tracking;
        s.autoQueue = autoQueue;
        s.stockService = stock;
        s.mappingService = new EtsyMappingService() {
            @Override
            public Optional<MappingEntry> find(final long listingId, final List<EtsyApiClient.Variation> variations) {
                return listingId == MAPPED ? Optional.of(new MappingEntry(List.of(ORGANIZER))) : Optional.empty();
            }
        };
        return s;
    }

    private EbayOrderPollingService ebay() {
        final EbayOrderPollingService s = new EbayOrderPollingService();
        s.events = new QuietEvents();
        s.tracking = tracking;
        s.autoQueue = autoQueue;
        s.stockService = stock;
        s.mappingService = new EbayMappingService() {
            @Override
            public Optional<MappingEntry> find(final String key, final List<EbayApiClient.Variation> variations) {
                return key.equals(String.valueOf(MAPPED)) ? Optional.of(new MappingEntry(List.of(ORGANIZER))) : Optional.empty();
            }
        };
        return s;
    }

    private static EtsyApiClient.Transaction line(final long listing) {
        return new EtsyApiClient.Transaction(listing, listing, "Item " + listing, 1, List.of(), Optional.empty(), Optional.empty(), 10);
    }

    private static EtsyApiClient.Receipt receipt() {
        return receipt(List.of(line(MAPPED), line(DIGITAL)));
    }

    private static EtsyApiClient.Receipt receipt(final List<EtsyApiClient.Transaction> lines) {
        return new EtsyApiClient.Receipt(77, "Buyer", false, true, "Paid", Instant.EPOCH, lines, "", 0, 20, Optional.empty());
    }

    private static EbayApiClient.Order ebayOrder() {
        return new EbayApiClient.Order("77", "buyer", Instant.EPOCH, "NOT_STARTED", List.of(
                new EbayApiClient.LineItem("a", null, String.valueOf(MAPPED), "Organizer", 1, List.of(), Optional.empty(), 10),
                new EbayApiClient.LineItem("b", null, String.valueOf(DIGITAL), "Digital", 1, List.of(), Optional.empty(), 5)),
                "", false, 0, 0, Optional.empty());
    }

    private static final class QuietEvents extends OrderEventService {

        @Override
        public void record(final String market, final String orderId, final String kind, final String printer, final String text) {
        }
    }
}
