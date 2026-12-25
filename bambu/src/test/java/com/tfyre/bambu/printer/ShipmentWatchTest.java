package com.tfyre.bambu.printer;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 2026-11-24: USPS closed its tracking API to marketplace labels, but eBay's GetOrders carries delivery itself. */
@DisplayName("eBay shipment watch")
class ShipmentWatchTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");

    /** Shaped like a real GetOrders reply (paths checked against the shop's own, 2026-11-24); values invented. */
    private static final String XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <GetOrdersResponse xmlns="urn:ebay:apis:eBLBaseComponents"><Ack>Success</Ack><OrderArray>
             <Order><OrderID>01-11111-22222</OrderID><OrderStatus>Completed</OrderStatus><BuyerUserID>buyer_a</BuyerUserID>
              <ShippedTime>2026-11-19T04:21:03.000Z</ShippedTime>
              <ShippingServiceSelected><ShippingService>USPSGroundAdvantage</ShippingService>
               <ShippingPackageInfo><ActualDeliveryTime>2026-11-23T15:55:00.000Z</ActualDeliveryTime></ShippingPackageInfo></ShippingServiceSelected>
              <TransactionArray><Transaction><Item><Title>Shelf Organizer</Title></Item><QuantityPurchased>1</QuantityPurchased>
               <ShippingDetails><ShipmentTrackingDetails><ShippingCarrierUsed>USPS</ShippingCarrierUsed>
                <ShipmentTrackingNumber>9434600000000000000001</ShipmentTrackingNumber></ShipmentTrackingDetails></ShippingDetails>
               <ShippingServiceSelected><ShippingPackageInfo><EstimatedDeliveryTimeMax>2026-11-25T08:00:00.000Z</EstimatedDeliveryTimeMax>
                <ActualDeliveryTime>2026-11-23T15:55:00.000Z</ActualDeliveryTime></ShippingPackageInfo></ShippingServiceSelected>
              </Transaction></TransactionArray></Order>
             <Order><OrderID>24-33333-44444</OrderID><OrderStatus>Completed</OrderStatus><BuyerUserID>buyer_b</BuyerUserID>
              <ShippedTime>2026-11-22T05:23:58.000Z</ShippedTime>
              <TransactionArray><Transaction><Item><Title>Photo Frame</Title></Item><QuantityPurchased>2</QuantityPurchased>
               <ShippingDetails><ShipmentTrackingDetails><ShippingCarrierUsed>USPS</ShippingCarrierUsed>
                <ShipmentTrackingNumber>9434600000000000000002</ShipmentTrackingNumber></ShipmentTrackingDetails></ShippingDetails>
               <ShippingServiceSelected><ShippingPackageInfo><EstimatedDeliveryTimeMax>2026-11-28T08:00:00.000Z</EstimatedDeliveryTimeMax>
               </ShippingPackageInfo></ShippingServiceSelected>
              </Transaction></TransactionArray></Order>
             <Order><OrderID>10-55555-66666</OrderID><OrderStatus>Active</OrderStatus><BuyerUserID>buyer_c</BuyerUserID>
              <TransactionArray><Transaction><Item><Title>Not shipped yet</Title></Item></Transaction></TransactionArray></Order>
            </OrderArray><HasMoreOrders>false</HasMoreOrders></GetOrdersResponse>""";

    @Test
    void readsTrackingEstimateAndDeliveryAndSkipsUnshipped() throws Exception {
        final List<EbayApiClient.Shipment> list = EbayApiClient.parseShipments(XML);
        assertEquals(2, list.size());
        final EbayApiClient.Shipment a = list.get(0);
        assertEquals("01-11111-22222", a.orderId());
        assertEquals("Shelf Organizer", a.items());
        assertEquals(Instant.parse("2026-11-23T15:55:00Z"), a.deliveredAt());
        assertTrue(a.trackingUrl().startsWith("https://tools.usps.com/go/TrackConfirmAction?tLabels=9434"), a.trackingUrl());
        final EbayApiClient.Shipment b = list.get(1);
        assertEquals("2× Photo Frame", b.items());
        assertNull(b.deliveredAt());
        assertEquals(Instant.parse("2026-11-28T08:00:00Z"), b.estimatedMax());
    }

    @Test
    void lateTheDayAfterEbaysLatestEstimate() throws Exception {
        final EbayApiClient.Shipment b = EbayApiClient.parseShipments(XML).get(1);
        assertEquals(ShipmentWatchService.State.ON_THE_WAY, ShipmentWatchService.judge(b, LocalDate.of(2026, 11, 28), NY).state());
        final ShipmentWatchService.Watched late = ShipmentWatchService.judge(b, LocalDate.of(2026, 11, 29), NY);
        assertEquals(ShipmentWatchService.State.LATE, late.state());
        assertEquals("eBay expected it by Sat Nov 28, not delivered", late.note());
        assertEquals(ShipmentWatchService.State.DELIVERED,
                ShipmentWatchService.judge(EbayApiClient.parseShipments(XML).get(0), LocalDate.of(2026, 12, 20), NY).state());
    }

    @Test
    void aPaddedEstimateDoesNotDelayTheWarning() {
        // Shipped Nov 19, eBay said "by Nov 30" - but 7 days in transit is already unusual for this shop.
        final EbayApiClient.Shipment s = new EbayApiClient.Shipment("x", "buyer", "", Instant.parse("2026-11-19T04:21:03Z"),
                "USPS", "9434", Instant.parse("2026-11-30T08:00:00Z"), null);
        assertEquals(ShipmentWatchService.State.ON_THE_WAY, ShipmentWatchService.judge(s, LocalDate.of(2026, 11, 25), NY).state());
        final ShipmentWatchService.Watched w = ShipmentWatchService.judge(s, LocalDate.of(2026, 11, 26), NY);
        assertEquals(ShipmentWatchService.State.LATE, w.state());
        assertEquals("7+ days in transit, not delivered (eBay's latest estimate Mon Nov 30)", w.note());
    }

    @Test
    void withoutAnEstimateSevenDaysAfterShipping() {
        final EbayApiClient.Shipment s = new EbayApiClient.Shipment("x", "buyer", "", Instant.parse("2026-11-20T15:00:00Z"),
                "UPS", "1Z999", null, null);
        assertEquals(ShipmentWatchService.State.ON_THE_WAY, ShipmentWatchService.judge(s, LocalDate.of(2026, 11, 27), NY).state());
        assertEquals(ShipmentWatchService.State.LATE, ShipmentWatchService.judge(s, LocalDate.of(2026, 11, 28), NY).state());
        assertTrue(s.trackingUrl().startsWith("https://www.ups.com/"));
    }
}
