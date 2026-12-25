package com.tfyre.bambu.view;

import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.EbayOrderPollingService;
import com.tfyre.bambu.printer.EtsyOrderPollingService;
import com.tfyre.bambu.printer.OrderBoardService;
import com.tfyre.bambu.printer.OrderBoardService.Stage;
import com.tfyre.bambu.printer.ShipmentWatchService;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Ship - the orders that are ready to pack, and where to book the carrier. Nothing else: this is the page for the
 * packing table, read off a phone. Pickups are booked on the carrier's side: USPS would not give this app access to
 * its Carrier Pickup API (given up 2026-12-22).
 */
@Route(value = "ship", layout = com.tfyre.bambu.MainLayout.class)
@PageTitle("Ship")
@RolesAllowed(SystemRoles.ROLE_ADMIN)
public class ShipView extends VerticalLayout {

    private static final String USPS_PICKUP = "https://tools.usps.com/schedule-pickup-steps.htm";
    private static final String PIRATE_SHIP = "https://ship.pirateship.com/ship";

    @Inject
    BambuConfig config;
    @Inject
    EtsyOrderPollingService etsyPolling;
    @Inject
    EbayOrderPollingService ebayPolling;
    @Inject
    OrderBoardService board;
    @Inject
    ShipmentWatchService shipments;

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        build();
    }

    private void build() {
        removeAll();
        setMaxWidth("1100px");
        int count = 0;
        final Div cards = new Div();
        cards.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "var(--lumo-space-s)").set("width", "100%");
        for (final var r : etsyPolling.getReceipts()) {
            final String id = String.valueOf(r.receiptId());
            final OrderBoardService.Entry e = board.entry("etsy", id, OrderBoardService.label(r));
            if (e.stage() == Stage.READY) {
                count++;
                cards.add(card("Etsy", r.buyerName(), r.buyerNote(),
                        r.transactions().stream().map(t -> "%d× %s".formatted(t.quantity(), t.title())).collect(Collectors.toList()),
                        e, config.etsy().orderUrl().replace("{id}", id)));
            }
        }
        for (final var o : ebayPolling.getOrders()) {
            final OrderBoardService.Entry e = board.entry("ebay", o.orderId(), OrderBoardService.label(o));
            if (e.stage() == Stage.READY) {
                count++;
                cards.add(card("eBay", o.buyerUsername(), o.buyerNote(),
                        o.lineItems().stream().map(li -> "%d× %s".formatted(li.quantity(), li.title())).collect(Collectors.toList()),
                        e, config.ebay().orderUrl().replace("{id}", o.orderId())));
            }
        }
        final H3 title = new H3(count == 0 ? "Nothing ready to ship" : "Ready to ship · %d order%s".formatted(count, count == 1 ? "" : "s"));
        final Div head = new Div(title, pickup());
        head.addClassName("ship-head");
        final Div page = new Div(head, cards, onTheWay());
        page.addClassName("ship-orders");
        add(page);
    }

    private static Div pickup() {
        final Div row = new Div(new Span("Schedule a pickup"),
                link("USPS", USPS_PICKUP, "The free pickup form on usps.com"),
                link("Pirate Ship", PIRATE_SHIP, "Opens the Ship page - press Schedule a Pickup there"));
        row.addClassName("ship-pickup");
        return row;
    }

    private static Anchor link(final String text, final String url, final String tip) {
        final Button button = new Button(text, new Icon(VaadinIcon.EXTERNAL_LINK));
        button.setTooltipText(tip);
        // The link is what gets focus and the click; the button is only its looks
        button.setTabIndex(-1);
        final Anchor a = new Anchor(url, button);
        a.setTarget("_blank");
        a.getElement().setAttribute("rel", "noopener");
        return a;
    }

    /** eBay packages still moving, late ones first, from eBay's own tracking (Etsy has no delivery status). */
    private Div onTheWay() {
        if (shipments.lastCheck().isEmpty()) {
            shipments.refresh(false);
        }
        final Div box = new Div();
        box.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "var(--lumo-space-s)")
                .set("width", "100%");
        final List<ShipmentWatchService.Watched> late = shipments.late();
        final List<ShipmentWatchService.Watched> moving = shipments.onTheWay();
        final H3 head = new H3(late.isEmpty()
                ? "On the way · eBay · %d".formatted(moving.size())
                : "On the way · eBay · %d late of %d".formatted(late.size(), late.size() + moving.size()));
        head.getStyle().set("margin-bottom", "0");
        if (!late.isEmpty()) {
            head.getStyle().setColor("var(--lumo-error-text-color)");
        }
        box.add(head);
        if (!shipments.lastError().isBlank()) {
            final Span err = new Span("Could not check eBay: " + shipments.lastError());
            err.getStyle().setColor("var(--lumo-error-text-color)");
            box.add(err);
        }
        late.forEach(w -> box.add(shipment(w)));
        moving.forEach(w -> box.add(shipment(w)));
        if (late.isEmpty() && moving.isEmpty() && shipments.lastError().isBlank()) {
            box.add(new Span("Nothing on the way."));
        }
        final List<ShipmentWatchService.Watched> done = shipments.deliveredWithin(7);
        final String took = done.isEmpty() ? "" : " (took %d–%d days)".formatted(
                done.stream().mapToLong(ShipmentWatchService.Watched::days).min().orElse(0),
                done.stream().mapToLong(ShipmentWatchService.Watched::days).max().orElse(0));
        final Span foot = new Span("Delivered in the last 7 days: %d%s · checked %s · Etsy packages are not tracked here".formatted(
                done.size(), took, shipments.lastCheck()
                        .map(t -> java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US)
                                .format(t.atZone(java.time.ZoneId.systemDefault())))
                        .orElse("never")));
        foot.getStyle().setColor("var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-s)");
        final Button check = new Button("Check now", e -> {
            shipments.refresh(false);
            build();
        });
        check.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        final Div row = new Div(foot, check);
        row.getStyle().set("display", "flex").set("align-items", "center").set("gap", "var(--lumo-space-s)")
                .set("flex-wrap", "wrap");
        box.add(row);
        return box;
    }

    private Div shipment(final ShipmentWatchService.Watched w) {
        final var s = w.shipment();
        final Div card = new Div();
        card.getStyle().set("background", w.late() ? "var(--lumo-error-color-10pct)" : "var(--lumo-contrast-5pct)")
                .set("border-radius", "12px").set("padding", "var(--lumo-space-s) var(--lumo-space-m)")
                .set("display", "flex").set("flex-direction", "column").set("gap", "2px")
                .set("box-shadow", "inset 3px 0 0 " + (w.late() ? "var(--lumo-error-color)" : "var(--lumo-contrast-30pct)"));
        final Span who = new Span(s.buyer() + (s.items().isBlank() ? "" : " · " + s.items()));
        who.getStyle().set("font-weight", "600").set("overflow-wrap", "anywhere");
        final Span when = new Span("%sShipped %s · %s · %d day%s".formatted(w.late() ? "LATE · " : "",
                java.time.format.DateTimeFormatter.ofPattern("EEE MMM d", java.util.Locale.US)
                        .format(s.shippedAt().atZone(java.time.ZoneId.systemDefault())),
                w.note(), w.days(), w.days() == 1 ? "" : "s"));
        when.getStyle().set("font-size", "var(--lumo-font-size-s)")
                .setColor(w.late() ? "var(--lumo-error-text-color)" : "var(--lumo-secondary-text-color)");
        final Div links = new Div();
        links.getStyle().set("display", "flex").set("gap", "var(--lumo-space-m)").set("flex-wrap", "wrap");
        if (!s.tracking().isBlank()) {
            final Anchor track = new Anchor(s.trackingUrl(), "Track " + (s.carrier().isBlank() ? "" : s.carrier() + " ") + s.tracking());
            track.setTarget("_blank");
            links.add(track);
        }
        final Anchor order = new Anchor(config.ebay().orderUrl().replace("{id}", s.orderId()), "Open on eBay");
        order.setTarget("_blank");
        links.add(order);
        card.add(who, when, links);
        return card;
    }

    private static Div card(final String market, final String buyer, final String note, final List<String> lines,
            final OrderBoardService.Entry e, final String url) {
        final Div card = new Div();
        card.getStyle().set("background", "var(--lumo-contrast-5pct)").set("border-radius", "12px")
                .set("padding", "var(--lumo-space-m)").set("display", "flex").set("flex-direction", "column")
                .set("gap", "var(--lumo-space-xs)").set("box-shadow", "inset 3px 0 0 var(--lumo-success-color)");
        final Span head = new Span("%s · %s".formatted(market, buyer));
        head.getStyle().set("font-weight", "600").set("overflow-wrap", "anywhere");
        card.add(head);
        lines.forEach(l -> card.add(new Div(new Span(l))));
        if (note != null && !note.isBlank()) {
            final Div noteBox = new Div(new Span("Buyer note: " + note));
            noteBox.getStyle().set("background", "var(--lumo-warning-color-10pct, rgba(232,163,61,0.12))")
                    .set("border-radius", "6px").set("padding", "var(--lumo-space-xs) var(--lumo-space-s)")
                    .set("white-space", "pre-wrap");
            card.add(noteBox);
        }
        final Span how = new Span((e.printed() > 0 ? "%d printed".formatted(e.printed()) : "")
                + (e.printed() > 0 && e.fromStock() > 0 ? " · " : "")
                + (e.fromStock() > 0 ? "%d from stock".formatted(e.fromStock()) : ""));
        how.getStyle().setColor("var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-s)");
        card.add(how);
        final Anchor open = new Anchor(url, "Open on " + market);
        open.setTarget("_blank");
        open.getStyle().set("padding", "var(--lumo-space-s) 0").set("font-weight", "600");
        card.add(open);
        return card;
    }
}
