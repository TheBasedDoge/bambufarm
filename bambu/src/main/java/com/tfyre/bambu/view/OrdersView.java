package com.tfyre.bambu.view;

import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.AutoQueueService;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.printer.EbayApiClient;
import com.tfyre.bambu.printer.EbayMappingService;
import com.tfyre.bambu.printer.EbayOAuthService;
import com.tfyre.bambu.printer.EbayOrderPollingService;
import com.tfyre.bambu.printer.EtsyApiClient;
import com.tfyre.bambu.printer.EtsyMappingService;
import com.tfyre.bambu.printer.EtsyOAuthService;
import com.tfyre.bambu.printer.EtsyOrderPollingService;
import com.tfyre.bambu.printer.GcodeMappingQueuer;
import com.tfyre.bambu.printer.MappingPart;
import com.tfyre.bambu.printer.OrderBoardService;
import com.tfyre.bambu.printer.OrderBoardService.Stage;
import com.tfyre.bambu.printer.ShipByService;
import com.tfyre.bambu.printer.OrderRef;
import com.tfyre.bambu.view.batchprint.Plate;
import com.tfyre.bambu.view.batchprint.ProjectFile;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import io.quarkus.logging.Log;
import jakarta.annotation.security.RolesAllowed;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Orders - every open Etsy and eBay order in one list, in the order they need dealing with: a failed part or
 * nothing queued first, then ready to ship, then the ones still printing.
 * <p>
 * Replaces the two Sales Orders pages as the place to work from. Those pages still exist (linked from here as
 * "connection") because connecting, disconnecting and the Etsy shop-id lookup live there. Everything else -
 * the buyer note, progress, the mapping editor and manual queueing for each line - is here.
 */
@Route(value = "orders", layout = com.tfyre.bambu.MainLayout.class)
@PageTitle("Orders")
@RolesAllowed(SystemRoles.ROLE_ADMIN)
public class OrdersView extends VerticalLayout implements NotificationHelper {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("MMM d, h:mm a");
    private static final String OK = "var(--lumo-success-color)";
    private static final String BAD = "var(--lumo-error-color)";
    private static final String WARN = "var(--lumo-warning-color, #e8a33d)";
    private static final String INFO = "var(--lumo-primary-color)";
    private static final String DIM = "var(--lumo-secondary-text-color)";

    @Inject
    BambuConfig config;
    @Inject
    EtsyOAuthService etsyOauth;
    @Inject
    EbayOAuthService ebayOauth;
    @Inject
    EtsyOrderPollingService etsyPolling;
    @Inject
    EbayOrderPollingService ebayPolling;
    @Inject
    EtsyMappingService etsyMappings;
    @Inject
    EbayMappingService ebayMappings;
    @Inject
    BambuPrinters printers;
    @Inject
    GcodeMappingQueuer queuer;
    @Inject
    Instance<ProjectFile> projectFileInstance;
    @Inject
    AutoQueueService autoQueue;
    @Inject
    OrderBoardService board;
    @Inject
    com.tfyre.bambu.printer.OrderEventService events;
    @Inject
    com.tfyre.bambu.printer.SalesService sales;
    @Inject
    com.tfyre.bambu.printer.OrderTrackingService tracking;
    @Inject
    com.tfyre.bambu.printer.DispatchQueueService dispatch;

    /** How far back the Completed tab reaches when nothing is being searched. */
    private static final Duration COMPLETED_WINDOW = Duration.ofDays(30);

    /**
     * A closed order, from the sales history (which keeps every paid order for 90-120 days, shipped or not).
     *
     * @param status Shipped, Cancelled or Dismissed
     */
    private record Done(String market, String orderId, Instant date, List<String> items, double income, String status,
            String text) {
    }

    /** Which of the filter chips is on. */
    private enum Filter {
        ALL("All"), NEEDS_YOU("Needs you"), READY("Ready to ship"), PRINTING("Printing"), NOT_QUEUED("Not queued"), COMPLETED("Completed");

        private final String label;

        Filter(final String label) {
            this.label = label;
        }

        boolean accepts(final Stage stage) {
            return switch (this) {
                case ALL -> true;
                case NEEDS_YOU -> stage.needsYou();
                case READY -> stage == Stage.READY;
                case PRINTING -> stage == Stage.PRINTING || stage == Stage.WAITING;
                case NOT_QUEUED -> stage == Stage.NOT_QUEUED;
                case COMPLETED -> false; // closed orders aren't in the open list - see renderCompleted
            };
        }
    }

    /** One order, reduced to what the list needs to sort, filter and draw it. */
    private record Row(String market, String orderId, Instant created, OrderBoardService.Entry entry, Component card, String text) {

        /** True when the search box's text is in its number, buyer, items or note. */
        boolean matches(final String q) {
            return q.isEmpty() || text.contains(q);
        }


        /** Needs you, ready to ship, in progress - the three headings, in that order. */
        int group() {
            return entry.stage().needsYou() ? 0 : entry.stage() == Stage.READY ? 1 : 2;
        }
    }

    private final HorizontalLayout chips = new HorizontalLayout();
    private final Div status = new Div();
    private final Div list = new Div();
    private final com.vaadin.flow.component.textfield.TextField search = new com.vaadin.flow.component.textfield.TextField();
    private Filter filter = Filter.ALL;
    private boolean showEtsy = true;
    private boolean showEbay = true;
    private boolean built;

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        if (!built) {
            built = true;
            build();
        }
        render();
        // The scheduled polls run every ten minutes; without this the first page load after a restart shows
        // nothing until one happens to fire.
        final boolean etsyStale = etsyOauth.isConnected() && etsyPolling.getLastPolled().isEmpty();
        final boolean ebayStale = ebayOauth.isConnected() && ebayPolling.getLastPolled().isEmpty();
        if (etsyStale || ebayStale) {
            refreshInBackground(null);
        }
    }

    private void build() {
        setPadding(true);
        setSpacing(true);
        setMaxWidth("1400px");
        addClassName("orders-view");

        final Button refresh = new Button("Refresh", new Icon(VaadinIcon.REFRESH));
        refresh.addClickListener(e -> {
            refresh.setEnabled(false);
            refreshInBackground(refresh);
        });
        final Checkbox auto = new Checkbox("Auto-queue new orders");
        auto.setValue(autoQueue.isEnabled());
        auto.setTooltipText("Queue new, fully mapped orders by themselves on a printer with the right filament");
        auto.addValueChangeListener(e -> {
            autoQueue.setEnabled(Boolean.TRUE.equals(e.getValue()));
            showNotification("Auto-queue " + (autoQueue.isEnabled() ? "on" : "off"));
        });
        final HorizontalLayout top = new HorizontalLayout(new H3("Orders"), search, refresh, auto, status);
        top.setAlignItems(FlexComponent.Alignment.CENTER);
        top.getStyle().set("flex-wrap", "wrap");

        chips.getStyle().set("flex-wrap", "wrap");
        chips.setAlignItems(FlexComponent.Alignment.CENTER);
        status.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        list.setWidthFull();
        list.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "6px");
        // Finds open orders here and, through their timelines, shipped and older ones too.
        search.setPlaceholder("Find an order - number, buyer or item");
        search.setPrefixComponent(new Icon(VaadinIcon.SEARCH));
        search.setClearButtonVisible(true);
        search.setWidth("min(100%, 420px)");
        search.setValueChangeMode(com.vaadin.flow.data.value.ValueChangeMode.LAZY);
        search.setValueChangeTimeout(350);
        search.addValueChangeListener(e -> render());
        add(top, chips, list);
    }

    private void refreshInBackground(final Button toReEnable) {
        final Optional<UI> ui = Optional.ofNullable(UI.getCurrent());
        new Thread(() -> {
            if (etsyOauth.isConnected()) {
                etsyPolling.refresh();
            }
            if (ebayOauth.isConnected()) {
                ebayPolling.refresh();
            }
            ui.ifPresent(u -> u.access(() -> {
                if (toReEnable != null) {
                    toReEnable.setEnabled(true);
                    showNotification("Orders refreshed");
                }
                render();
            }));
        }).start();
    }

    // -------------------------------------------------------------------------
    // the list
    // -------------------------------------------------------------------------
    private void render() {
        final List<Row> rows = new ArrayList<>();
        if (etsyOauth.isConnected()) {
            etsyPolling.getReceipts().forEach(r -> rows.add(etsyRow(r)));
        }
        if (ebayOauth.isConnected()) {
            ebayPolling.getOrders().forEach(o -> rows.add(ebayRow(o)));
        }

        final java.util.Set<String> openIds = new java.util.HashSet<>();
        rows.forEach(r -> openIds.add(r.market() + "|" + r.orderId()));
        final List<Done> completed = completed(openIds);
        renderChips(rows, completed);
        renderStatus();

        list.removeAll();
        if (filter == Filter.COMPLETED) {
            renderCompleted(completed, query());
            return;
        }
        final String q = query();
        final List<Row> shown = rows.stream()
                .filter(r -> "etsy".equals(r.market()) ? showEtsy : showEbay)
                // A search looks through every open order, whatever chip is on.
                .filter(r -> q.isEmpty() ? filter.accepts(r.entry().stage()) : r.matches(q))
                .sorted(Comparator.comparingInt(Row::group)
                        .thenComparingInt((Row r) -> r.entry().stage().ordinal())
                        .thenComparing(Row::created))
                .toList();
        if (shown.isEmpty()) {
            final Span none = new Span(!q.isEmpty() ? "No open order matches \"%s\".".formatted(search.getValue().strip())
                    : rows.isEmpty() ? "No open orders." : "No orders match this filter.");
            none.getStyle().setColor(DIM);
            list.add(none);
        }
        if (!q.isEmpty()) {
            final java.util.Set<String> open = new java.util.HashSet<>();
            rows.forEach(r -> open.add(r.market() + "|" + r.orderId()));
            renderOlder(q, open, shown.isEmpty());
            if (shown.isEmpty()) {
                return;
            }
        } else if (shown.isEmpty()) {
            return;
        }
        int group = -1;
        for (final Row row : shown) {
            if (row.group() != group) {
                group = row.group();
                final Span head = new Span(group == 0 ? "Needs you" : group == 1 ? "Ready to ship" : "Printing");
                head.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-xs)").set("text-transform", "uppercase")
                        .set("letter-spacing", "0.09em").set("font-weight", "600").set("margin-top", "var(--lumo-space-s)");
                list.add(head);
            }
            list.add(row.card());
        }
    }

    /** The search text, lower-cased, without a leading "#". */
    private String query() {
        final String v = search.getValue() == null ? "" : search.getValue().strip();
        return v.replaceFirst("^#", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static String searchText(final String number, final String buyer, final String note, final List<String> titles) {
        return String.join(" ", number, number.replaceFirst("^#", ""), buyer == null ? "" : buyer, note == null ? "" : note,
                String.join(" ", titles)).toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Orders the search matches that aren't open any more (shipped, cancelled, dismissed), from the order timelines
     * and the notification history: each one's timeline, folded - or opened when it is the only thing found.
     */
    private void renderOlder(final String q, final java.util.Set<String> open, final boolean nothingOpen) {
        final List<com.tfyre.bambu.printer.OrderEventService.Found> older = events.search(q, 25).stream()
                .filter(f -> !open.contains(f.market() + "|" + f.orderId()))
                .toList();
        if (older.isEmpty()) {
            return;
        }
        final Span head = new Span("Shipped and older orders");
        head.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-xs)").set("text-transform", "uppercase")
                .set("letter-spacing", "0.09em").set("font-weight", "600").set("margin-top", "var(--lumo-space-s)");
        list.add(head);
        for (final com.tfyre.bambu.printer.OrderEventService.Found f : older) {
            final Div card = new Div();
            card.getStyle().set("background", "var(--lumo-contrast-5pct)").set("border-radius", "10px")
                    .set("padding", "var(--lumo-space-s) var(--lumo-space-m)").set("display", "flex")
                    .set("flex-direction", "column").set("gap", "var(--lumo-space-xs)").set("min-width", "0");
            final boolean etsy = "etsy".equals(f.market());
            final Span badge = new Span(etsy ? "Etsy" : "eBay");
            badge.getStyle().setColor(etsy ? "#f1641e" : "var(--lumo-primary-text-color)").set("border", "1px solid currentColor")
                    .set("border-radius", "4px").set("padding", "0 7px").set("font-size", "var(--lumo-font-size-xs)")
                    .set("font-weight", "700");
            final Span number = new Span(etsy ? "#" + f.orderId() : f.orderId());
            number.getStyle().set("font-weight", "600");
            final Span when = new Span("last activity " + DATE_FMT.format(f.last().atZone(ZoneId.systemDefault())));
            when.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
            final Anchor link = new Anchor((etsy ? config.etsy().orderUrl() : config.ebay().orderUrl()).replace("{id}", f.orderId()),
                    "Open on " + (etsy ? "Etsy" : "eBay"));
            link.setTarget("_blank");
            link.getStyle().set("margin-left", "auto").set("font-size", "var(--lumo-font-size-s)");
            final Div top = new Div(badge, number, when, link);
            top.getStyle().set("display", "flex").set("flex-wrap", "wrap").set("align-items", "baseline").set("gap", "4px 12px");
            final Span summary = new Span(f.summary());
            summary.getStyle().set("font-size", "var(--lumo-font-size-s)").set("overflow-wrap", "anywhere");
            final com.vaadin.flow.component.details.Details timeline = OrderTimeline.folded(events, f.market(), f.orderId());
            if (older.size() == 1 && nothingOpen) {
                timeline.setOpened(true);
            }
            card.add(top, summary, timeline);
            list.add(card);
        }
    }

    /** Closed orders on record, newest first: every one the sales history has that isn't open now. */
    private List<Done> completed(final java.util.Set<String> openIds) {
        final java.util.Map<String, List<com.tfyre.bambu.printer.SalesService.Sale>> byOrder = new java.util.LinkedHashMap<>();
        for (final com.tfyre.bambu.printer.SalesService.Sale sale : sales.getSales()) {
            final String key = sale.market() + "|" + sale.orderId();
            if (!openIds.contains(key)) {
                byOrder.computeIfAbsent(key, k -> new ArrayList<>()).add(sale);
            }
        }
        final List<Done> out = new ArrayList<>();
        byOrder.forEach((key, lines) -> {
            final com.tfyre.bambu.printer.SalesService.Sale first = lines.get(0);
            final Instant date;
            try {
                date = Instant.parse(first.date());
            } catch (RuntimeException ex) {
                return;
            }
            final List<String> items = lines.stream()
                    .map(l -> (l.quantity() > 1 ? l.quantity() + "× " : "") + l.title()).toList();
            final String status = lines.stream().allMatch(com.tfyre.bambu.printer.SalesService.Sale::cancelled) ? "Cancelled"
                    : tracking.isDismissed(first.market(), first.orderId()) ? "Dismissed" : "Shipped";
            out.add(new Done(first.market(), first.orderId(), date, items,
                    lines.stream().mapToDouble(l -> l.revenue() + l.shippingShare()).sum(), status,
                    searchText(first.orderId(), "", "", items)));
        });
        out.sort(Comparator.comparing(Done::date).reversed());
        return out;
    }

    /**
     * The Completed tab: closed orders, newest first - the last 30 days, or everything on record that matches the
     * search box. Each with what was bought, what it brought in, and its timeline.
     */
    private void renderCompleted(final List<Done> all, final String q) {
        final Instant since = Instant.now().minus(COMPLETED_WINDOW);
        final List<String> found = q.isEmpty() ? List.of() : events.search(q, 200).stream()
                .map(f -> f.market() + "|" + f.orderId()).toList();
        final List<Done> shown = all.stream()
                .filter(d -> "etsy".equals(d.market()) ? showEtsy : showEbay)
                .filter(d -> q.isEmpty() ? d.date().isAfter(since)
                        : d.text().contains(q) || found.contains(d.market() + "|" + d.orderId()))
                .toList();
        if (shown.isEmpty()) {
            final Span none = new Span(q.isEmpty() ? "No orders completed in the last 30 days."
                    : "No completed order matches \"%s\".".formatted(search.getValue().strip()));
            none.getStyle().setColor(DIM);
            list.add(none);
            return;
        }
        final Span head = new Span(q.isEmpty() ? "Last 30 days" : "Matching");
        head.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-xs)").set("text-transform", "uppercase")
                .set("letter-spacing", "0.09em").set("font-weight", "600");
        list.add(head);
        for (final Done d : shown) {
            final boolean etsy = "etsy".equals(d.market());
            final Div card = new Div();
            card.getStyle().set("background", "var(--lumo-contrast-5pct)").set("border-radius", "10px")
                    .set("padding", "var(--lumo-space-s) var(--lumo-space-m)").set("display", "flex")
                    .set("flex-direction", "column").set("gap", "var(--lumo-space-xs)").set("min-width", "0");
            final Span badge = new Span(etsy ? "Etsy" : "eBay");
            badge.getStyle().setColor(etsy ? "#f1641e" : "var(--lumo-primary-text-color)").set("border", "1px solid currentColor")
                    .set("border-radius", "4px").set("padding", "0 7px").set("font-size", "var(--lumo-font-size-xs)")
                    .set("font-weight", "700");
            final Span number = new Span(etsy ? "#" + d.orderId() : d.orderId());
            number.getStyle().set("font-weight", "600");
            final Span when = new Span(DATE_FMT.format(d.date().atZone(ZoneId.systemDefault())));
            when.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
            final Span state = new Span(d.status());
            state.getStyle().set("margin-left", "auto").set("font-weight", "600").set("white-space", "nowrap")
                    .setColor("Shipped".equals(d.status()) ? "var(--lumo-success-text-color)"
                            : "Cancelled".equals(d.status()) ? "var(--lumo-error-text-color)" : DIM);
            final Div top = new Div(badge, number, when, state);
            top.getStyle().set("display", "flex").set("flex-wrap", "wrap").set("align-items", "baseline").set("gap", "4px 12px");
            final Span items = new Span(String.join(" · ", d.items()) + "  ·  "
                    + config.currencySymbol() + String.format(java.util.Locale.ENGLISH, "%,.2f", d.income()));
            items.getStyle().set("font-size", "var(--lumo-font-size-s)").set("overflow-wrap", "anywhere");
            final Anchor link = new Anchor((etsy ? config.etsy().orderUrl() : config.ebay().orderUrl()).replace("{id}", d.orderId()),
                    "Open on " + (etsy ? "Etsy" : "eBay"));
            link.setTarget("_blank");
            link.getStyle().set("font-size", "var(--lumo-font-size-s)");
            card.add(top, items, OrderTimeline.folded(events, d.market(), d.orderId()), link);
            list.add(card);
        }
    }

    private void renderChips(final List<Row> rows, final List<Done> completed) {
        chips.removeAll();
        final Instant since = Instant.now().minus(COMPLETED_WINDOW);
        for (final Filter f : Filter.values()) {
            final long n = f == Filter.COMPLETED ? completed.stream().filter(d -> d.date().isAfter(since)).count()
                    : rows.stream().filter(r -> f.accepts(r.entry().stage())).count();
            final Button chip = new Button("%s  %d".formatted(f.label, n));
            chip.addThemeVariants(ButtonVariant.LUMO_SMALL);
            if (f == filter) {
                chip.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            }
            chip.addClickListener(e -> {
                filter = f;
                render();
            });
            chips.add(chip);
        }
        final long etsy = rows.stream().filter(r -> "etsy".equals(r.market())).count();
        final Checkbox etsyBox = new Checkbox("Etsy  %d".formatted(etsy), showEtsy);
        etsyBox.addValueChangeListener(e -> {
            showEtsy = Boolean.TRUE.equals(e.getValue());
            render();
        });
        final Checkbox ebayBox = new Checkbox("eBay  %d".formatted(rows.size() - etsy), showEbay);
        ebayBox.addValueChangeListener(e -> {
            showEbay = Boolean.TRUE.equals(e.getValue());
            render();
        });
        chips.add(etsyBox, ebayBox);
    }

    private void renderStatus() {
        status.removeAll();
        marketStatus("Etsy", etsyOauth.isConfigured(), etsyOauth.isConnected(), etsyPolling.getLastPolled(), etsyPolling.getLastError());
        marketStatus("eBay", ebayOauth.isConfigured(), ebayOauth.isConnected(), ebayPolling.getLastPolled(), ebayPolling.getLastError());
    }

    private void marketStatus(final String name, final boolean configured, final boolean connected,
            final Optional<Instant> lastPolled, final Optional<String> lastError) {
        final Span line = new Span();
        if (!configured) {
            line.setText("%s is not set up.".formatted(name));
        } else if (!connected) {
            line.setText("%s is not connected - connect it under Settings.".formatted(name));
            line.getStyle().setColor("var(--lumo-error-text-color)");
        } else if (lastError.isPresent()) {
            line.setText("%s: last check failed - %s".formatted(name, lastError.get()));
            line.getStyle().setColor("var(--lumo-error-text-color)");
        } else {
            line.setText("%s checked %s".formatted(name, lastPolled
                    .map(t -> DATE_FMT.format(t.atZone(ZoneId.systemDefault()))).orElse("not yet")));
        }
        status.add(new Div(line));
    }

    // -------------------------------------------------------------------------
    // one order
    // -------------------------------------------------------------------------
    private Row etsyRow(final EtsyApiClient.Receipt r) {
        final String id = String.valueOf(r.receiptId());
        final OrderBoardService.Entry entry = board.entry("etsy", id, OrderBoardService.label(r));
        final List<List<MappingPart>> mapped = r.transactions().stream()
                .map(t -> etsyMappings.find(t.listingId(), t.variations()).map(EtsyMappingService.MappingEntry::parts).orElse(List.of()))
                .toList();
        int prints = 0;
        for (int i = 0; i < mapped.size(); i++) {
            prints += mapped.get(i).stream().mapToInt(MappingPart::copiesPerUnit).sum() * r.transactions().get(i).quantity();
        }
        final Shown o = new Shown("etsy", "Etsy", "#f1641e", id, "#" + id, r.buyerName(), r.createTimestamp(), r.buyerNote(), entry,
                r.transactions().stream().anyMatch(t -> t.personalization().isPresent()),
                config.etsy().orderUrl().replace("{id}", id),
                r.transactions().stream().map(t -> title(t.quantity(), t.title())).toList(),
                mapped.stream().flatMap(List::stream).distinct().toList(), mapped.stream().noneMatch(List::isEmpty), prints,
                OrderBoardService.label(r), ShipByService.day(r, ZoneId.systemDefault()));
        final Component card = card(o, () -> r.transactions().stream().map(t -> etsyLine(t, id, entry)).toList(),
                () -> etsyPolling.dismiss(r.receiptId()), () -> etsyPolling.retryAutoQueue(id));
        return new Row("etsy", id, r.createTimestamp(), entry, card, searchText("#" + id, r.buyerName(), r.buyerNote(),
                r.transactions().stream().map(EtsyApiClient.Transaction::title).toList()));
    }

    private Row ebayRow(final EbayApiClient.Order o) {
        final OrderBoardService.Entry entry = board.entry("ebay", o.orderId(), OrderBoardService.label(o));
        final List<List<MappingPart>> mapped = o.lineItems().stream()
                .map(li -> ebayMappings.find(li.listingKey(), li.variationAspects()).map(EbayMappingService.MappingEntry::parts).orElse(List.of()))
                .toList();
        int prints = 0;
        for (int i = 0; i < mapped.size(); i++) {
            prints += mapped.get(i).stream().mapToInt(MappingPart::copiesPerUnit).sum() * o.lineItems().get(i).quantity();
        }
        final Shown s = new Shown("ebay", "eBay", "var(--lumo-primary-text-color)", o.orderId(), o.orderId(), o.buyerUsername(),
                o.creationDate(), o.buyerNote(), entry, o.lineItems().stream().anyMatch(li -> li.personalization().isPresent()),
                config.ebay().orderUrl().replace("{id}", o.orderId()),
                o.lineItems().stream().map(li -> title(li.quantity(), li.title())).toList(),
                mapped.stream().flatMap(List::stream).distinct().toList(), mapped.stream().noneMatch(List::isEmpty), prints,
                OrderBoardService.label(o), ShipByService.day(o, ZoneId.systemDefault()));
        final Component card = card(s, () -> o.lineItems().stream().map(li -> ebayLine(li, o.orderId(), entry)).toList(),
                () -> ebayPolling.dismiss(o.orderId()), () -> ebayPolling.retryAutoQueue(o.orderId()));
        return new Row("ebay", o.orderId(), o.creationDate(), entry, card, searchText(o.orderId(), o.buyerUsername(), o.buyerNote(),
                o.lineItems().stream().map(EbayApiClient.LineItem::title).toList()));
    }

    private static String title(final int quantity, final String title) {
        return (quantity > 1 ? quantity + "× " : "") + title;
    }

    /**
     * One open order, as the list shows it.
     *
     * @param items  what was bought, one line each
     * @param parts  every part its lines are mapped to
     * @param mapped every line has a print file
     * @param prints how many prints the whole order takes
     */
    private record Shown(String key, String market, String marketColor, String id, String number, String buyer, Instant created,
            String note, OrderBoardService.Entry entry, boolean personalized, String url, List<String> items,
            List<MappingPart> parts, boolean mapped, int prints, String label, Optional<java.time.LocalDate> shipBy) {

        boolean hasNote() {
            return personalized || note != null && !note.isBlank();
        }
    }

    /** Orders whose details are open, kept while the page is redrawn around them. */
    private final java.util.Set<String> opened = new java.util.HashSet<>();

    /**
     * One order on one line: where it stands, what it is, and the one thing to do next. The mapping editor, note and
     * timeline are behind Details - open on every order that needed something, they made five orders six screens.
     */
    private Component card(final Shown o, final java.util.function.Supplier<List<Component>> lines, final Runnable dismiss,
            final java.util.function.Supplier<Optional<String>> retryAutoQueue) {
        final Stage stage = o.entry().stage();
        final boolean needsFile = stage == Stage.NOT_QUEUED && !o.mapped();
        final Div card = new Div();
        card.addClassName("order-card");
        final String key = o.key() + "|" + o.id();

        final Span pill = new Span(switch (stage) {
            case FAILED -> "%d part%s failed".formatted(o.entry().abandoned(), o.entry().abandoned() == 1 ? "" : "s");
            case NOT_QUEUED -> needsFile ? "Needs a file" : "Not queued";
            case READY -> "Ready to ship";
            case PRINTING -> o.entry().expected() > 1 ? "Printing · %d of %d done".formatted(o.entry().printed(), o.entry().expected()) : "Printing";
            case WAITING -> o.entry().printed() > 0 ? "Waiting · %d of %d done".formatted(o.entry().printed(), o.entry().expected()) : "Waiting";
        });
        pill.addClassNames("order-pill", stage == Stage.FAILED ? "bad" : stage == Stage.NOT_QUEUED ? "warn" : stage == Stage.READY ? "ok" : "quiet");

        final Span what = new Span(o.items().isEmpty() ? o.number() : o.items().get(0)
                + (o.items().size() > 1 ? "  + %d more".formatted(o.items().size() - 1) : ""));
        what.addClassName("order-what");
        what.getElement().setAttribute("title", String.join("\n", o.items()));
        final Span market = new Span(o.market());
        market.getStyle().setColor(o.marketColor()).set("font-weight", "600");
        final Div sub = new Div(market, new Span("%s · %s · %s".formatted(o.number(), o.buyer(),
                DATE_FMT.format(o.created().atZone(ZoneId.systemDefault())))));
        sub.addClassName("order-sub");
        o.shipBy().ifPresent(day -> {
            final java.time.LocalDate today = java.time.LocalDate.now();
            final Span by = new Span("Ship by " + ShipByService.describe(day, today));
            if (!day.isAfter(today)) {
                by.getStyle().setColor("var(--lumo-error-text-color)").set("font-weight", "600");
            }
            sub.add(by);
        });
        if (o.hasNote()) {
            final Span note = new Span(o.personalized() ? "✎ personalized" : "✎ buyer note");
            note.addClassName("order-note-flag");
            sub.add(note);
        }
        final Div text = new Div(what, sub);
        text.addClassName("order-text");

        final Div detail = new Div();
        detail.addClassName("order-detail");
        final Button more = new Button();
        more.addThemeVariants(ButtonVariant.LUMO_SMALL);
        // Built when opened: a mapping editor per line is most of the work of drawing this page.
        final Runnable show = () -> {
            final boolean open = opened.contains(key);
            more.setText(open ? "Close" : "Details");
            more.getElement().setAttribute("aria-expanded", String.valueOf(open));
            detail.removeAll();
            detail.setVisible(open);
            if (open) {
                fillDetail(detail, o, lines.get(), dismiss, retryAutoQueue);
            }
        };
        more.addClickListener(e -> {
            if (!opened.remove(key)) {
                opened.add(key);
            }
            show.run();
        });
        final Runnable openDetails = () -> {
            opened.add(key);
            show.run();
        };

        final Div actions = new Div();
        actions.addClassName("order-actions");
        next(o, needsFile, openDetails, retryAutoQueue).ifPresent(actions::add);
        actions.add(more);

        final Div head = new Div(pill, text, actions);
        head.addClassName("order-head");
        card.add(head, detail);
        show.run();
        return card;
    }

    /** The one thing to do next, if there is one. */
    private Optional<Component> next(final Shown o, final boolean needsFile, final Runnable openDetails,
            final java.util.function.Supplier<Optional<String>> retryAutoQueue) {
        final Button b = switch (o.entry().stage()) {
            case FAILED -> o.parts().isEmpty() ? new Button("Pick the file", e -> openDetails.run())
                    : new Button("Print it again", e -> askReprint(o));
            case NOT_QUEUED -> needsFile ? new Button("Pick the file", e -> openDetails.run())
                    // Read the personalization first; auto-queue refuses these for the same reason.
                    : o.personalized() ? new Button("Read and queue", e -> openDetails.run())
                    : new Button("Queue %d print%s".formatted(o.prints(), o.prints() == 1 ? "" : "s"), e -> retry(o, retryAutoQueue));
            default -> null;
        };
        if (b != null) {
            b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
            return Optional.of(b);
        }
        if (o.entry().stage() == Stage.READY) {
            final Anchor ship = new Anchor(o.url(), "Ship on " + o.market());
            ship.setTarget("_blank");
            ship.addClassName("order-ship");
            return Optional.of(ship);
        }
        return Optional.empty();
    }

    private void retry(final Shown o, final java.util.function.Supplier<Optional<String>> retryAutoQueue) {
        final Optional<String> why = retryAutoQueue.get();
        if (why.isEmpty()) {
            showNotification("%s %s queued".formatted(o.market(), o.number()));
        } else {
            showError("%s %s: %s".formatted(o.market(), o.number(), why.get()));
        }
        render();
    }

    /** Puts a failed part back in the dispatch pool for its order - the same thing the reprint_part agent tool does. */
    private void askReprint(final Shown o) {
        final com.vaadin.flow.component.combobox.ComboBox<MappingPart> part = new com.vaadin.flow.component.combobox.ComboBox<>("Part");
        part.setItems(o.parts());
        part.setItemLabelGenerator(OrdersView::partName);
        part.setAllowCustomValue(false);
        part.setWidthFull();
        if (o.parts().size() == 1) {
            part.setValue(o.parts().get(0));
        } else {
            part.setPlaceholder("Which part failed?");
        }
        final com.vaadin.flow.component.textfield.IntegerField copies = new com.vaadin.flow.component.textfield.IntegerField("Prints");
        copies.setMin(1);
        copies.setMax(4);
        copies.setStepButtonsVisible(true);
        copies.setValue(Math.max(1, Math.min(4, o.entry().abandoned())));
        com.tfyre.bambu.YesNoCancelDialog.show(List.of(part, copies),
                "Print it again for %s %s?\nIt starts on the first free printer with the right filament and a clear bed.".formatted(o.market(), o.number()),
                ync -> {
                    if (!ync.isConfirmed()) {
                        return;
                    }
                    final Integer n = copies.getValue();
                    if (part.getValue() == null || n == null || n < 1 || n > 4) {
                        showError("Nothing queued - pick the part, and 1 to 4 prints");
                        return;
                    }
                    final OrderRef ref = new OrderRef(o.key(), o.id(), o.label());
                    for (int i = 0; i < n; i++) {
                        dispatch.enqueue(part.getValue(), ref);
                    }
                    tracking.addExpectedJobs(o.key(), o.id(), n);
                    dispatch.passNow();
                    showNotification("Queued %d print%s of %s".formatted(n, n == 1 ? "" : "s", partName(part.getValue())));
                    render();
                });
    }

    private static String partName(final MappingPart p) {
        final String path = p.path() == null ? "" : p.path().substring(p.path().lastIndexOf('/') + 1);
        return path.replaceFirst("(?i)(\\.gcode)?\\.3mf$", "").replace('_', ' ') + (p.plateId() > 1 ? " (plate %d)".formatted(p.plateId()) : "");
    }

    private void fillDetail(final Div detail, final Shown o, final List<Component> lines, final Runnable dismiss,
            final java.util.function.Supplier<Optional<String>> retryAutoQueue) {
        if (o.note() != null && !o.note().isBlank()) {
            final Div noteBox = new Div(new Span("Buyer note: " + o.note()));
            noteBox.addClassName("order-note");
            detail.add(noteBox);
        }
        detail.add(progress(o.entry()));
        lines.forEach(detail::add);
        detail.add(OrderTimeline.folded(events, o.key(), o.id()));

        final Anchor open = new Anchor(o.url(), "Open on " + o.market());
        open.setTarget("_blank");
        final Button hide = new Button("Dismiss", new Icon(VaadinIcon.EYE_SLASH), ev -> {
            dismiss.run();
            render();
        });
        hide.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        hide.setTooltipText("Hide this order here. It does not mark it shipped on " + o.market() + ".");
        final HorizontalLayout actions = new HorizontalLayout(open, hide);
        if (o.entry().stage() == Stage.NOT_QUEUED && !o.personalized()) {
            // An order auto-queue skipped is never looked at again by itself (it is "seen"). This runs the same
            // check now - for when the reason has gone away: filament loaded, a mapping added, a printer back.
            final Button retry = new Button("Try auto-queue again", new Icon(VaadinIcon.REFRESH), ev -> retry(o, retryAutoQueue));
            retry.addThemeVariants(ButtonVariant.LUMO_SMALL);
            retry.setTooltipText("Run auto-queue for this order now, the same way it runs for a new order");
            actions.addComponentAtIndex(1, retry);
        }
        actions.setAlignItems(FlexComponent.Alignment.CENTER);
        detail.add(actions);
    }

    /** The bar and the sentence under an order's heading: printed, from stock, printing now, out of the total. */
    private static Component progress(final OrderBoardService.Entry e) {
        final int total = Math.max(1, e.expected() + e.fromStock());
        final Div bar = new Div();
        bar.getStyle().set("display", "flex").set("height", "4px").set("border-radius", "2px").set("overflow", "hidden")
                .set("background", "var(--lumo-contrast-10pct)");
        bar.add(segment(OK, e.printed(), total), segment(INFO, e.fromStock(), total),
                segment("var(--lumo-success-color-50pct)", Math.min(e.printing(), Math.max(0, e.expected() - e.printed())), total));

        final List<String> parts = new ArrayList<>();
        if (e.expected() > 0) {
            parts.add("%d of %d printed".formatted(e.printed(), e.expected()));
        }
        if (e.fromStock() > 0) {
            parts.add("%d from stock".formatted(e.fromStock()));
        }
        if (e.printing() > 0) {
            parts.add("%d printing now".formatted(e.printing()));
        }
        if (e.waiting() > 0) {
            parts.add("%d waiting for a printer".formatted(e.waiting()));
        }
        final Span text = new Span(parts.isEmpty() ? "Nothing queued or printed yet" : String.join(" · ", parts));
        text.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        final Div box = new Div(bar, text);
        box.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "3px");
        return box;
    }

    private static Component segment(final String color, final int count, final int total) {
        final Div d = new Div();
        d.getStyle().set("background", color).set("width", (100.0 * Math.max(0, count) / total) + "%");
        return d;
    }

    // -------------------------------------------------------------------------
    // one line of an order
    // -------------------------------------------------------------------------
    private Component line(final String title, final String detail, final Optional<String> personalization,
            final MappingPartsPanel panel, final boolean open) {
        final Div row = new Div();
        row.getStyle().set("border-top", "1px solid var(--lumo-contrast-10pct)").set("padding-top", "var(--lumo-space-xs)")
                .set("min-width", "0");
        final Span name = new Span(title);
        name.getStyle().set("font-weight", "600").set("overflow-wrap", "anywhere");
        row.add(new Div(name));
        if (detail != null && !detail.isBlank()) {
            final Span d = new Span(detail);
            d.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
            row.add(new Div(d));
        }
        personalization.ifPresent(p -> {
            final Span ps = new Span("Personalization: " + p);
            ps.getStyle().set("font-style", "italic");
            row.add(new Div(ps));
        });
        // The mapping editor and manual queueing, exactly as on the marketplace pages. Folded away unless the
        // order needs you, because for an order that is printing it is just noise.
        final Details details = new Details("Print jobs and mapping", panel);
        details.setOpened(open);
        details.setWidthFull();
        row.add(details);
        return row;
    }

    private List<String> printerNames() {
        return printers.getPrintersDetail().stream().map(BambuPrinters.PrinterDetail::name)
                .sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    private Component etsyLine(final EtsyApiClient.Transaction t, final String orderId, final OrderBoardService.Entry entry) {
        final List<MappingPart> parts = etsyMappings.find(t.listingId(), t.variations())
                .map(EtsyMappingService.MappingEntry::parts).orElse(List.of());
        final MappingPartsPanel panel = new MappingPartsPanel(queuer::listLibraryFiles, this::loadPlateIds,
                queuer::listProjects, queuer::listProjectFiles, printerNames(), parts, t.quantity(),
                saved -> {
                    etsyMappings.set(t.listingId(), t.variations(), new EtsyMappingService.MappingEntry(saved));
                    afterMappingSaved("Etsy order #" + orderId, "listing " + t.listingId(), entry,
                            () -> etsyPolling.retryAutoQueue(orderId));
                },
                (toQueue, selectedPrinters) -> queued(queuer.queue(toQueue, t.quantity(), selectedPrinters,
                        new OrderRef("etsy", orderId, "Etsy order #" + orderId))));
        final String variations = t.variations().stream()
                .map(v -> com.tfyre.bambu.printer.HtmlText.plain(v.propertyName() + ": " + v.value()))
                .collect(Collectors.joining(", "));
        return line("%d× %s".formatted(t.quantity(), t.title()), variations, t.personalization(), panel,
                true);
    }

    private Component ebayLine(final EbayApiClient.LineItem li, final String orderId, final OrderBoardService.Entry entry) {
        final String listingKey = li.listingKey();
        final List<MappingPart> parts = ebayMappings.find(listingKey, li.variationAspects())
                .map(EbayMappingService.MappingEntry::parts).orElse(List.of());
        final MappingPartsPanel panel = new MappingPartsPanel(queuer::listLibraryFiles, this::loadPlateIds,
                queuer::listProjects, queuer::listProjectFiles, printerNames(), parts, li.quantity(),
                saved -> {
                    if (listingKey == null || listingKey.isBlank()) {
                        showError("No SKU or item id to map against for this line");
                        return;
                    }
                    ebayMappings.set(listingKey, li.variationAspects(), new EbayMappingService.MappingEntry(saved));
                    afterMappingSaved("eBay order " + orderId, listingKey, entry,
                            () -> ebayPolling.retryAutoQueue(orderId));
                },
                (toQueue, selectedPrinters) -> queued(queuer.queue(toQueue, li.quantity(), selectedPrinters,
                        new OrderRef("ebay", orderId, "eBay order " + orderId))));
        final List<String> detail = new ArrayList<>();
        if (li.sku() != null && !li.sku().isBlank()) {
            detail.add("SKU: " + li.sku());
        }
        li.variationAspects().forEach(v -> detail.add(v.propertyName() + ": " + v.value()));
        return line("%d× %s".formatted(li.quantity(), li.title()), String.join(", ", detail), li.personalization(), panel,
                true);
    }

    /**
     * A mapping saved from an order that auto-queue skipped queues that order straight away - the reason it was
     * skipped is usually the missing mapping just added. Without this the order sat unqueued, because a skipped order
     * is only looked at again on "Try auto-queue again".
     */
    private void afterMappingSaved(final String order, final String what, final OrderBoardService.Entry entry,
            final java.util.function.Supplier<java.util.Optional<String>> retryAutoQueue) {
        if (entry.stage() != Stage.NOT_QUEUED) {
            showNotification("Mapping saved for " + what);
            render(); // the order card shows the mapped files - redraw it, or it keeps the old ones until a reload
            return;
        }
        final java.util.Optional<String> why = retryAutoQueue.get();
        if (why.isEmpty()) {
            showNotification("Mapping saved for %s - %s queued".formatted(what, order));
        } else {
            showError("Mapping saved for %s, but %s was not queued: %s".formatted(what, order, why.get()));
        }
        render();
    }

    private void queued(final GcodeMappingQueuer.QueueResult result) {
        if (result.totalQueued() > 0) {
            showNotification("Queued %d job(s)".formatted(result.totalQueued()));
        }
        result.errors().forEach(this::showError);
        render();
    }

    private List<Integer> loadPlateIds(final String filename) {
        final Path file = Path.of(config.batchPrint().library()).resolve(filename);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            return projectFileInstance.get().setup(filename, file.toFile()).getPlates().stream().map(Plate::plateId).toList();
        } catch (Exception ex) {
            Log.error(ex.getMessage(), ex);
            return List.of();
        }
    }
}
