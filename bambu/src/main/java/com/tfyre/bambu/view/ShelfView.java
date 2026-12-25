package com.tfyre.bambu.view;

import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.ShelfPlanService;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.DetachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.checkbox.CheckboxGroup;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.grid.ColumnTextAlign;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.timepicker.TimePicker;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

/**
 * The shelf planner's page: its settings, the plan (what sells, what is on the shelf, what it would print next)
 * and what it has done. See {@link ShelfPlanService}.
 */
@Route(value = "shelf", layout = com.tfyre.bambu.MainLayout.class)
@PageTitle("Shelf")
@RolesAllowed(SystemRoles.ROLE_ADMIN)
public class ShelfView extends VerticalLayout {

    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("MMM d, h:mm a");

    @Inject
    ShelfPlanService shelf;

    private final Span status = new Span();
    private final Span summary = new Span();
    private final Grid<ShelfPlanService.Row> grid = new Grid<>();
    private final Div logList = new Div();

    private final Checkbox enabled = new Checkbox("Print for the shelf");
    private final Checkbox dryRun = new Checkbox("Dry run - only log what it would print");
    private final IntegerField lookback = days("Sales window", 7, 365);
    private final IntegerField cover = days("Keep this many days of sales", 1, 60);
    private final IntegerField minSales = count("Sales needed to qualify", 1, 100);
    private final IntegerField maxPerPart = count("Most per part", 1, 50);
    private final IntegerField reserve = count("Printers kept free for orders", 0, 10);
    private final IntegerField maxConcurrent = count("Stock prints at once", 1, 10);
    private final TimePicker windowStart = new TimePicker("Start stock prints from");
    private final TimePicker windowEnd = new TimePicker("Until");
    private final Checkbox finishInWindow = new Checkbox("Must also finish by then");
    private final CheckboxGroup<DayOfWeek> days = new CheckboxGroup<>("Days");

    private boolean built;
    private UI ui;
    private com.vaadin.flow.shared.Registration poll;

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        if (!built) {
            built = true;
            build();
        }
        loadSettings();
        render();
        ui = attachEvent.getUI();
        ui.setPollInterval(30_000);
        poll = ui.addPollListener(e -> render());
    }

    @PermitAll // runs after the login has expired too, and has to clean up then
    @Override
    protected void onDetach(final DetachEvent detachEvent) {
        if (poll != null) {
            poll.remove();
            poll = null;
        }
        if (ui != null) {
            ui.setPollInterval(-1);
        }
        super.onDetach(detachEvent);
    }

    private static IntegerField days(final String label, final int min, final int max) {
        final IntegerField f = count(label, min, max);
        f.setSuffixComponent(new Span("days"));
        return f;
    }

    private static IntegerField count(final String label, final int min, final int max) {
        final IntegerField f = new IntegerField(label);
        f.setMin(min);
        f.setMax(max);
        f.setStepButtonsVisible(true);
        f.setWidth("190px");
        return f;
    }

    private void build() {
        setWidthFull();
        addClassName("shelf-view");

        status.getStyle().set("font-weight", "600");
        summary.getStyle().setColor("var(--lumo-secondary-text-color)");
        final Button refresh = new Button(new Icon(VaadinIcon.REFRESH), e -> render());
        refresh.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refresh.setTooltipText("Refresh");
        final HorizontalLayout top = new HorizontalLayout(new H3("Shelf planner"), refresh);
        top.setAlignItems(FlexComponent.Alignment.BASELINE);
        final Paragraph intro = new Paragraph("Prints your best sellers when the farm would otherwise sit idle, so "
                + "orders ship from the shelf. Order jobs always come first; a finished stock print is added to "
                + "Inventory, and orders take from there automatically.");
        intro.getStyle().setColor("var(--lumo-secondary-text-color)").set("margin", "0");

        add(PageTabs.STOCK.create(), top, intro, new HorizontalLayout(new Span("Now:"), status), buildSettings(), new H4("Plan"), summary,
                buildGrid(), new H4("Activity"), logList);
    }

    private Component buildSettings() {
        windowStart.setStep(Duration.ofMinutes(30));
        windowEnd.setStep(Duration.ofMinutes(30));
        windowStart.setWidth("190px");
        windowEnd.setWidth("190px");
        days.setItems(DayOfWeek.values());
        days.setItemLabelGenerator(d -> d.getDisplayName(TextStyle.SHORT, Locale.ENGLISH));
        enabled.addValueChangeListener(e -> dryRun.setEnabled(e.getValue()));

        reserve.setHelperText("A stock print starts only when more printers than this are free");
        cover.setHelperText("Target = sales per day x this, rounded up");
        finishInWindow.getElement().setAttribute("title",
                "So a finished part isn't left on a bed overnight, blocking the next order until someone takes it off");

        final FormLayout form = new FormLayout();
        form.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1), new FormLayout.ResponsiveStep("600px", 2),
                new FormLayout.ResponsiveStep("1000px", 4));
        form.add(lookback, cover, minSales, maxPerPart, reserve, maxConcurrent, windowStart, windowEnd);
        final HorizontalLayout switches = new HorizontalLayout(enabled, dryRun, finishInWindow);
        switches.getStyle().set("flex-wrap", "wrap");

        final Button save = new Button("Save settings", new Icon(VaadinIcon.CHECK), e -> saveSettings());
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        final VerticalLayout body = new VerticalLayout(switches, form, days, save);
        body.setPadding(false);
        final Details details = new Details("Settings", body);
        details.setOpened(true);
        details.setWidthFull();
        return details;
    }

    private void loadSettings() {
        final ShelfPlanService.Settings s = shelf.getSettings();
        enabled.setValue(s.enabled());
        dryRun.setValue(s.dryRun());
        dryRun.setEnabled(s.enabled());
        lookback.setValue(s.lookbackDays());
        cover.setValue(s.coverDays());
        minSales.setValue(s.minSales());
        maxPerPart.setValue(s.maxPerPart());
        reserve.setValue(s.reservePrinters());
        maxConcurrent.setValue(s.maxConcurrent());
        windowStart.setValue(parse(s.windowStart()));
        windowEnd.setValue(parse(s.windowEnd()));
        finishInWindow.setValue(s.finishInWindow());
        days.setValue(s.days());
    }

    private static LocalTime parse(final String t) {
        try {
            return LocalTime.parse(t);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static int val(final IntegerField f, final int fallback) {
        return f.getValue() == null || f.isInvalid() ? fallback : f.getValue();
    }

    private void saveSettings() {
        final ShelfPlanService.Settings d = ShelfPlanService.Settings.defaults();
        final ShelfPlanService.Settings s = new ShelfPlanService.Settings(enabled.getValue(), dryRun.getValue(),
                val(lookback, d.lookbackDays()), val(cover, d.coverDays()), val(minSales, d.minSales()),
                val(maxPerPart, d.maxPerPart()), val(reserve, d.reservePrinters()), val(maxConcurrent, d.maxConcurrent()),
                windowStart.getValue() == null ? d.windowStart() : windowStart.getValue().toString(),
                windowEnd.getValue() == null ? d.windowEnd() : windowEnd.getValue().toString(),
                finishInWindow.getValue(), days.getValue().isEmpty() ? EnumSet.allOf(DayOfWeek.class) : EnumSet.copyOf(days.getValue()));
        shelf.setSettings(s);
        loadSettings();
        Notification.show(!s.enabled() ? "Saved - the planner is off"
                : s.dryRun() ? "Saved - dry run: it will log what it would print" : "Saved - printing for the shelf");
        render();
    }

    private Component buildGrid() {
        grid.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES, GridVariant.LUMO_WRAP_CELL_CONTENT);
        grid.setAllRowsVisible(true);
        grid.addColumn(r -> r.name()).setHeader("Part").setFlexGrow(4).setSortable(true)
                .setTooltipGenerator(r -> StockKeyText.of(r.partKey()));
        grid.addColumn(r -> (r.material() + " " + colorName(r.color())).strip()).setHeader("Filament").setFlexGrow(1);
        grid.addColumn(r -> r.sold30()).setHeader("Sold 30d").setTextAlign(ColumnTextAlign.END).setFlexGrow(0).setWidth("100px").setSortable(true);
        grid.addColumn(r -> r.sold()).setHeader("Sold (window)").setTextAlign(ColumnTextAlign.END).setFlexGrow(0).setWidth("130px").setSortable(true);
        grid.addColumn(r -> "%.1f".formatted(r.perWeek())).setHeader("Selling / week").setTextAlign(ColumnTextAlign.END).setFlexGrow(0).setWidth("100px");
        grid.addComponentColumn(this::modeCell).setHeader("Keep on shelf").setFlexGrow(0).setWidth("230px");
        grid.addColumn(r -> r.target()).setHeader("Target").setTextAlign(ColumnTextAlign.END).setFlexGrow(0).setWidth("90px");
        grid.addColumn(r -> r.onShelf()).setHeader("On shelf").setTextAlign(ColumnTextAlign.END).setFlexGrow(0).setWidth("95px");
        grid.addColumn(r -> r.queued() == 0 ? "" : String.valueOf(r.queued())).setHeader("Printing").setTextAlign(ColumnTextAlign.END).setFlexGrow(0).setWidth("95px");
        grid.addComponentColumn(r -> {
            final Span s = new Span(r.shortfall() == 0 ? "-" : String.valueOf(r.shortfall()));
            if (r.shortfall() > 0) {
                s.getStyle().set("font-weight", "700").setColor("var(--lumo-primary-text-color)");
            }
            return s;
        }).setHeader("To print").setTextAlign(ColumnTextAlign.END).setFlexGrow(0).setWidth("95px");
        grid.setWidthFull();
        return grid;
    }

    /** Auto / Pin to N / Never, saved as soon as it changes. */
    private Component modeCell(final ShelfPlanService.Row r) {
        final Select<ShelfPlanService.Mode> mode = new Select<>();
        mode.setItems(ShelfPlanService.Mode.values());
        mode.setItemLabelGenerator(m -> switch (m) {
            case AUTO -> "Auto";
            case PIN -> "Fixed";
            case NEVER -> "Never";
        });
        mode.setValue(r.mode());
        mode.setWidth("110px");
        final IntegerField pinned = new IntegerField();
        pinned.setMin(0);
        pinned.setMax(50);
        pinned.setStepButtonsVisible(true);
        pinned.setWidth("100px");
        pinned.setValue(r.mode() == ShelfPlanService.Mode.PIN ? r.target() : Math.max(1, r.target()));
        pinned.setVisible(r.mode() == ShelfPlanService.Mode.PIN);
        mode.addValueChangeListener(e -> {
            if (!e.isFromClient()) {
                return;
            }
            pinned.setVisible(e.getValue() == ShelfPlanService.Mode.PIN);
            shelf.setOverride(r.partKey(), e.getValue(), pinned.getValue() == null ? 1 : pinned.getValue());
            render();
        });
        pinned.addValueChangeListener(e -> {
            if (e.isFromClient() && e.getValue() != null) {
                shelf.setOverride(r.partKey(), ShelfPlanService.Mode.PIN, e.getValue());
                render();
            }
        });
        final HorizontalLayout h = new HorizontalLayout(mode, pinned);
        h.setSpacing(true);
        h.setPadding(false);
        return h;
    }

    private static String colorName(final String hex) {
        if (hex == null || hex.isBlank()) {
            return "";
        }
        return hex.startsWith("#") || hex.matches("[0-9A-Fa-f]{6,8}")
                ? com.tfyre.bambu.printer.FilamentColor.nearest(hex).map(c -> c.label()).orElse(hex) : hex;
    }

    private void render() {
        status.setText(shelf.getStatus());
        final List<ShelfPlanService.Row> rows = shelf.plan();
        grid.setItems(rows);
        final int qualifying = (int) rows.stream().filter(r -> r.target() > 0).count();
        final int short_ = rows.stream().mapToInt(ShelfPlanService.Row::shortfall).sum();
        final int onShelf = rows.stream().filter(r -> r.target() > 0).mapToInt(ShelfPlanService.Row::onShelf).sum();
        summary.setText("%d part%s sold in the window · %d qualify for the shelf · %d piece%s on it now · %d to print"
                .formatted(rows.size(), rows.size() == 1 ? "" : "s", qualifying, onShelf, onShelf == 1 ? "" : "s", short_));

        logList.removeAll();
        final List<ShelfPlanService.LogEntry> log = shelf.getLog();
        if (log.isEmpty()) {
            logList.add(new Span("Nothing yet."));
        }
        log.stream().limit(40).forEach(e -> {
            String when;
            try {
                when = OffsetDateTime.parse(e.at()).atZoneSameInstant(ZoneId.systemDefault()).format(LOG_TIME);
            } catch (RuntimeException ex) {
                when = e.at();
            }
            final Span t = new Span(when);
            t.getStyle().setColor("var(--lumo-secondary-text-color)").set("min-width", "110px").set("display", "inline-block");
            final Div line = new Div(t, new Span(e.text()));
            line.getStyle().set("padding", "2px 0");
            logList.add(line);
        });
    }

    /** The stock key as a readable tooltip: file, plate, material, colour. */
    private static final class StockKeyText {

        static String of(final String key) {
            final com.tfyre.bambu.printer.StockService.PartId id = com.tfyre.bambu.printer.StockService.describe(key);
            return "%s · plate %d%s".formatted(id.file(), id.plateId(),
                    id.material().isBlank() ? "" : " · " + id.material() + (id.color().isBlank() ? "" : " " + id.color()));
        }
    }
}
