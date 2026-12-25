package com.tfyre.bambu.printer;

import io.quarkus.logging.Log;

/** Says that an order is complete, whether its last print finished or its last waiting job was taken away. */
final class ReadyToShip {

    private ReadyToShip() {
    }

    static void announce(final OrderRef order, final OrderTrackingService tracking, final OrderEventService events,
            final NotificationService notifications) {
        Log.infof("ReadyToShip: %s fully printed", order.label());
        final boolean early = tracking.isShippedEarly(order.market(), order.orderId());
        events.record(order, OrderEventService.READY, null, "Every part printed - ready to ship");
        notifications.notifyEvent("order_printed", order.market(), (early
                ? "%s is now fully printed. It was marked shipped before that, so check that it really goes out."
                : "%s is fully printed - ready to ship").formatted(order.label()));
    }
}
