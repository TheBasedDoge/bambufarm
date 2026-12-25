package com.tfyre.bambu.printer;

import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Orders marked shipped while a part of them is still to be printed. Marking one shipped takes it off the open orders,
 * and with that the app forgot it: when the part finished hours later, nothing said that it still had to go
 * out.
 * <p>
 * Nothing is taken off a queue here. A label bought before the part exists looks exactly the same as a part that is no
 * longer needed, and a part printed for nothing is the cheaper mistake of the two.
 */
@ApplicationScoped
public class ShippedEarlyService {

    @Inject
    OrderTrackingService tracking;
    @Inject
    PrintHistoryService history;
    @Inject
    DispatchQueueService dispatch;
    @Inject
    PrintQueueService printQueue;
    @Inject
    BambuPrinters printers;
    @Inject
    NotificationService notifications;
    @Inject
    OrderEventService events;

    /** What an order still has coming. */
    record Outstanding(String label, Map<String, String> printing, int waiting) {

        boolean none() {
            return printing.isEmpty() && waiting == 0;
        }
    }

    private static boolean isFor(final OrderRef ref, final String market, final String orderId) {
        return ref != null && market.equals(ref.market()) && orderId.equals(ref.orderId());
    }

    private Outstanding outstanding(final String market, final String orderId) {
        // Waiting before printing: a job moves from the first to the second, so one on its way is seen twice, not never.
        final List<OrderRef> waiting = new ArrayList<>();
        Stream.concat(dispatch.getPool().stream(), dispatch.getClaimed().stream())
                .filter(j -> isFor(j.orderRef(), market, orderId)).forEach(j -> waiting.add(j.orderRef()));
        printers.getPrintersDetail().forEach(pd -> printQueue.getQueue(pd.name()).stream()
                .filter(e -> isFor(e.orderRef(), market, orderId)).forEach(e -> waiting.add(e.orderRef())));
        final Map<String, String> printing = history.printingFor(market, orderId);
        final Optional<String> label = waiting.stream().map(OrderRef::label).findFirst()
                .or(() -> history.labelOf(market, orderId));
        return new Outstanding(label.orElse("Order " + orderId), printing, waiting.size());
    }

    /** An order has just turned out to be shipped: says so when part of it is still to come. */
    public void onShipped(final String market, final String orderId) {
        if (tracking.isShippedEarly(market, orderId)) {
            return;
        }
        final Outstanding o = outstanding(market, orderId);
        if (o.none()) {
            return;
        }
        tracking.markShippedEarly(market, orderId);
        final String text = message(o);
        Log.infof("ShippedEarlyService: %s", text);
        events.record(market, orderId, OrderEventService.PROBLEM, null, "Marked shipped before it was printed: " + what(o));
        notifications.notifyEvent("shipped_early", "ebay".equals(market) ? "eBay" : "Etsy", text);
    }

    /**
     * Shipped orders that are still being printed, to be kept as if they were open. The rest of those known here are
     * done and are forgotten by {@link OrderTrackingService#pruneClosed}.
     */
    public Set<String> stillPrinting(final String market) {
        final Set<String> out = new LinkedHashSet<>();
        for (final String id : tracking.shippedEarly(market)) {
            if (!outstanding(market, id).none()) {
                out.add(id);
            }
        }
        return out;
    }

    static String what(final Outstanding o) {
        final List<String> parts = new ArrayList<>();
        o.printing().forEach((printer, file) -> parts.add("%s is on %s".formatted(
                file == null || file.isBlank() ? "a part" : OrderEventService.baseName(file), printer)));
        if (o.waiting() > 0) {
            parts.add("%d job%s still waiting to print".formatted(o.waiting(), o.waiting() == 1 ? " is" : "s are"));
        }
        return String.join(", ", parts);
    }

    static String message(final Outstanding o) {
        return "%s was marked shipped, but it isn't fully printed: %s. You'll get another alert when it's done, so it can still go out.%s"
                .formatted(o.label(), what(o), o.waiting() > 0
                        ? " If the waiting ones aren't needed, remove them on the Automation page - they print otherwise." : "");
    }
}
