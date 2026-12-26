package com.tfyre.bambu.view;

import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.AiPromptService;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.printer.BedPhotoBank;
import com.tfyre.bambu.printer.OllamaService;
import com.tfyre.bambu.printer.PlateWatchService;
import com.tfyre.bambu.printer.PrintAiService;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.NumberField;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Image;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.StreamResource;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * AI Settings view — configure and monitor Ollama-based print checks at runtime.
 *
 * Accessible from the sidebar. Admin only.
 */
@Route(value = "ai-settings", layout = com.tfyre.bambu.MainLayout.class)
@PageTitle("AI checks")
@RolesAllowed(SystemRoles.ROLE_ADMIN)
public class AiSettingsView extends VerticalLayout implements NotificationHelper, ViewHelper {

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("MMM d, h:mm:ss a");

    @Inject
    BambuConfig config;
    @Inject
    PrintAiService aiService;
    @Inject
    OllamaService ollama;
    @Inject
    AiPromptService prompts;
    @Inject
    BambuPrinters printers;
    @Inject
    com.tfyre.bambu.printer.BedReferenceService bedReference;
    @Inject
    com.tfyre.bambu.printer.BedDiffService bedDiff;
    @Inject
    org.eclipse.microprofile.context.ManagedExecutor executor;
    @Inject
    com.tfyre.bambu.printer.AiModelService aiModel;
    @Inject
    com.tfyre.bambu.printer.ModelBenchService modelBench;
    @Inject
    BedPhotoBank bedBank;
    @Inject
    java.util.concurrent.ScheduledExecutorService ses;

    private final Grid<PrinterAiRow> grid = new Grid<>();
    private final Grid<PrintAiService.CheckRecord> historyGrid = new Grid<>();
    /** The Bed photos tab while it is the one open; its live pictures follow the cameras. */
    private BedPhotosPanel bedPhotos;
    private Optional<java.util.concurrent.ScheduledFuture<?>> ticker = Optional.empty();
    private final Span statusSpan = new Span();
    /** Stays on every tab while the empty-bed photos match more easily than is safe. */
    private final Div matchWarning = new Div();

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        removeAll();
        bedPhotos = null;
        build();
        ticker.ifPresent(t -> t.cancel(true));
        ticker = Optional.of(RefreshTicker.start(ses, attachEvent.getUI(), "AiSettingsView", config.refreshInterval(), () -> {
            if (bedPhotos != null) {
                bedPhotos.tick();
            }
        }));
    }

    @PermitAll // runs after the login has expired too, and has to clean up then
    @Override
    protected void onDetach(final com.vaadin.flow.component.DetachEvent detachEvent) {
        super.onDetach(detachEvent);
        ticker.ifPresent(t -> t.cancel(true));
        ticker = Optional.empty();
    }

    /**
     * Four sub-tabs rather than seven stacked sections. Everything here used to be on one page, which meant
     * several screens of scrolling to reach the prompts - and the day-to-day view (is it connected, what did it
     * last decide) was buried above content you only touch while tuning.
     */
    private void build() {
        addClassName("ai-settings-view");
        addClassName("ai-settings-wide");
        setPadding(true);
        setSpacing(true);

        final H3 title = new H3("AI checks");
        final Div top = new Div(title, buildControlSection());
        top.addClassName("ai-top");
        add(top);
        ClearConfidenceWarning.of(Optional.of(String.valueOf(config.ollama().clearConfidence()))).ifPresent(this::add);
        matchWarning.setWidthFull();
        add(matchWarning);
        showMatchWarning();

        final Tab statusTab = new Tab("Latest");
        final Tab bedTab = new Tab("Bed photos");
        final Tab safetyTab = new Tab("Safety");
        final Tab historyTab = new Tab("History");
        final Tab promptsTab = new Tab("Prompts");
        final Tab modelTab = new Tab("Model");
        final Tabs subTabs = new Tabs(statusTab, bedTab, safetyTab, promptsTab, modelTab, historyTab);
        final Div body = new Div();
        body.setWidthFull();
        subTabs.addSelectedChangeListener(e -> {
            body.removeAll();
            bedPhotos = null;
            final Tab sel = e.getSelectedTab();
            if (sel == bedTab) {
                bedPhotos = new BedPhotosPanel(printers, aiService, bedReference, bedDiff, bedBank, executor);
                body.add(bedPhotos);
            } else if (sel == safetyTab) {
                body.add(buildSafetySection());
            } else if (sel == historyTab) {
                body.add(buildHistorySection());
            } else if (sel == promptsTab) {
                body.add(buildPromptsSection());
            } else if (sel == modelTab) {
                body.add(new AiModelPanel(aiModel, modelBench, executor));
            } else {
                body.add(buildResultsSection(), buildConnectionSection());
            }
        });
        add(subTabs);
        add(body);
        body.add(buildResultsSection(), buildConnectionSection());
    }

    // -------------------------------------------------------------------------
    // Safety
    // -------------------------------------------------------------------------

    private void showMatchWarning() {
        matchWarning.removeAll();
        ClearConfidenceWarning.ofPhotoMatch(bedDiff).ifPresent(matchWarning::add);
        matchWarning.setVisible(matchWarning.getComponentCount() > 0);
    }

    /** What stands between a waiting job and a print starting, and what watches the start of a print. */
    private Div buildSafetySection() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");
        final Span matchValue = new Span();
        final Span plateValue = new Span();
        final Runnable values = () -> {
            matchValue.setText("≤ %.1f matches".formatted(bedDiff.getPhotoMatch()));
            plateValue.setText("%d px counts".formatted(bedDiff.getPlatePlastic()));
            showMatchWarning();
        };
        values.run();
        section.add(buildPixelDiffControls(matchValue), buildPlateWatch(plateValue), buildAdvanced(values));
        return section;
    }

    private Div buildPlateWatch(final Span value) {
        final Checkbox plateWatch = new Checkbox("Watch the start of a print on P1 printers");
        plateWatch.setValue(bedDiff.isPlateWatch());
        plateWatch.addValueChangeListener(e -> {
            bedDiff.setPlateWatch(Boolean.TRUE.equals(e.getValue()));
            showNotification("Plate watch " + (bedDiff.isPlateWatch() ? "on from the next print" : "off"));
        });
        final Div box = new Div(new H4("Once a print has started"), layerRow(plateWatch, null,
                "Measures whether plastic lands on the plate in the first 12 minutes, no model involved. Alerts and never "
                + "pauses. Also works with AI checks off, and turns the printer's light on while it looks.", value, null));
        return box;
    }

    /** The limits that came out of measurements on real prints. Few farms need to touch them. */
    private com.vaadin.flow.component.details.Details buildAdvanced(final Runnable changed) {
        final NumberField match = new NumberField();
        match.setAriaLabel("Photo match limit");
        match.setStep(0.1);
        match.setMin(BedPhotoBank.MATCH_MIN);
        match.setMax(BedPhotoBank.MATCH_MAX);
        match.setValue(bedDiff.getPhotoMatch());
        match.setWidth("130px");
        match.setHelperText("normally %.1f".formatted(BedPhotoBank.MATCH));
        match.addValueChangeListener(e -> {
            if (!e.isFromClient()) {
                return;
            }
            final Double v = e.getValue();
            if (v == null || v < BedPhotoBank.MATCH_MIN || v > BedPhotoBank.MATCH_MAX) {
                match.setValue(bedDiff.getPhotoMatch());
                showError("The photo match limit goes from %.1f to %.1f".formatted(BedPhotoBank.MATCH_MIN, BedPhotoBank.MATCH_MAX));
                return;
            }
            confirmLooseMatch(v, () -> {
                bedDiff.setPhotoMatch(v);
                changed.run();
                showNotification("Photo match limit set to %.1f".formatted(v));
            }, () -> match.setValue(bedDiff.getPhotoMatch()));
        });

        final IntegerField plastic = limitField("Plastic that counts as printing", PlateWatchService.PLASTIC_MIN, PlateWatchService.PLASTIC_MAX,
                PlateWatchService.PLASTIC, " px", bedDiff::getPlatePlastic, v -> {
                    bedDiff.setPlatePlastic(v);
                    changed.run();
                });
        final IntegerField readable = limitField("Plate that must be readable", PlateWatchService.READABLE_MIN, PlateWatchService.READABLE_MAX,
                PlateWatchService.READABLE, "%", bedDiff::getPlateReadable, bedDiff::setPlateReadable);

        final Details advanced = new Details("Advanced", new Div(
                layerRow(null, "Photo match limit",
                        "How closely a bed must match an empty-bed photo from another height. Lower is stricter. In a week of "
                        + "real checks, beds with a part read 3.3 or more and empty ones 0.2 to 2.7.", match, null),
                layerRow(null, "Plate watch: plastic that counts as printing",
                        "Pixels of new plastic in a 640 x 360 picture. Higher gives more false alarms on small parts, lower can "
                        + "miss a clog. Real prints read 735 or more, a clogged one 201 at most.", plastic, null),
                layerRow(null, "Plate watch: plate that must be readable",
                        "Glare and the print head hide parts of the plate. With less than this readable, it gives no verdict.",
                        readable, null)));
        advanced.addClassName("bed-card-diag");
        advanced.setWidthFull();
        return advanced;
    }

    private IntegerField limitField(final String name, final int min, final int max, final int normal, final String unit,
            final java.util.function.IntSupplier get, final java.util.function.IntConsumer set) {
        final IntegerField field = new IntegerField();
        field.setAriaLabel(name);
        field.setMin(min);
        field.setMax(max);
        field.setValue(get.getAsInt());
        field.setSuffixComponent(new Span(unit.strip()));
        field.setWidth("130px");
        field.setHelperText("normally %d%s".formatted(normal, unit));
        field.addValueChangeListener(e -> {
            if (!e.isFromClient()) {
                return;
            }
            final Integer v = e.getValue();
            if (v == null || v < min || v > max) {
                field.setValue(get.getAsInt());
                showError("%s goes from %d to %d%s".formatted(name, min, max, unit));
                return;
            }
            set.accept(v);
            showNotification("%s set to %d%s, from the next print".formatted(name, v, unit));
        });
        return field;
    }

    /** Runs the action, but asks first when it would let a bed with a part on it pass for an empty one. */
    private void confirmLooseMatch(final double value, final Runnable action, final Runnable cancelled) {
        if (value <= BedPhotoBank.MATCH) {
            action.run();
            return;
        }
        final Checkbox understood = new Checkbox("I understand that a print can start on top of a part");
        final boolean[] saved = {false};
        AppSettingsView.dialog("Raise the photo match limit to %.1f?".formatted(value), "Save anyway", () -> {
            if (!understood.getValue()) {
                showError("Tick the box to save this, or press Cancel.");
                return false;
            }
            action.run();
            saved[0] = true;
            return true;
        }, new ClearConfidenceWarning(("Above %.1f, a bed with a part on it can pass for an empty one, and a print could start on top of it. "
                + "That can ruin both prints and damage the printer.").formatted(BedPhotoBank.MATCH)), understood)
                .addOpenedChangeListener(e -> {
                    if (!e.isOpened() && !saved[0]) {
                        cancelled.run();
                    }
                });
    }

    /**
     * One safety layer: its switch, what it protects against, and its current value.
     *
     * @param toggle the on/off control, or null for a layer that is switched off by setting its value to zero
     * @param flag   an amber note when a layer is deliberately off - an unchecked box cannot distinguish
     *               "disabled on purpose, and here is why" from "nobody ever turned this on"
     */
    private Div layerRow(final Checkbox toggle, final String title, final String description,
            final com.vaadin.flow.component.Component value, final String flag) {
        final Div row = new Div();
        row.addClassName("ai-layer");

        final Div sw = new Div();
        sw.addClassName("ai-layer-sw");
        if (toggle != null) {
            // The checkbox carries its own label, which IS the layer title - nothing to keep in step.
            sw.add(toggle);
        }
        row.add(sw);

        final Div text = new Div();
        text.addClassName("ai-layer-txt");
        if (title != null) {
            final Span titleSpan = new Span(title);
            titleSpan.addClassName("ai-layer-ttl");
            text.add(titleSpan);
        }
        if (flag != null) {
            final Span flagSpan = new Span(flag);
            flagSpan.addClassName("ai-layer-flag");
            text.add(flagSpan);
        }
        final Span desc = new Span(description);
        desc.addClassName("ai-layer-desc");
        text.add(desc);
        row.add(text);

        final Div val = new Div();
        val.addClassName("ai-layer-val");
        val.add(value);
        row.add(val);
        return row;
    }

    private Div buildPixelDiffControls(final Span matchValue) {
        final Div box = new Div();

        box.add(new H4("Safety layers"));
        final Span blurb = new Span("What stands between a pooled job and a print starting.");
        blurb.addClassName("bed-protect-sub");
        box.add(blurb);

        final Checkbox pixelToggle = new Checkbox("Enable the pixel-diff backstop");
        pixelToggle.setValue(bedDiff.isEnabled());
        pixelToggle.addValueChangeListener(e -> {
            bedDiff.setEnabled(Boolean.TRUE.equals(e.getValue()));
            showNotification("Pixel-diff backstop " + (bedDiff.isEnabled() ? "enabled" : "disabled"));
        });

        final NumberField limit = new NumberField("Mean limit");
        limit.setValue(bedDiff.getThreshold());
        limit.setStep(0.5);
        limit.setMin(0.5);
        limit.setWidth("130px");
        limit.setHelperText("avg over region");
        limit.setTooltipText("Measure a known-empty bed, then one with a part, and set this between them.");
        limit.addValueChangeListener(e -> {
            if (e.getValue() != null && e.getValue() > 0) {
                bedDiff.setThreshold(e.getValue());
                showNotification("Mean limit set to %.1f".formatted(e.getValue()));
            }
        });

        // Not a gate. On this fleet the worst block read 19.91 with an organizer on the plate and 21.24 / 23.15
        // on two EMPTY ones - it ranked the occupied bed as the cleanest of the three. It is kept because the
        // heatmap below is shaded against it and it is useful to eyeball, but nothing blocks on it.
        final NumberField blockLimit = new NumberField("Worst-block scale");
        blockLimit.setValue(bedDiff.getBlockThreshold());
        blockLimit.setStep(0.5);
        blockLimit.setMin(0.5);
        blockLimit.setWidth("150px");
        blockLimit.setTooltipText("Shading only for the heatmap. Gates nothing.");
        blockLimit.addValueChangeListener(e -> {
            if (e.getValue() != null && e.getValue() > 0) {
                bedDiff.setBlockThreshold(e.getValue());
                showNotification("Heatmap scale set to %.1f".formatted(e.getValue()));
            }
        });

        final Checkbox autoRefresh = new Checkbox("Self-refresh the reference after a passing check");
        autoRefresh.setValue(bedDiff.isAutoRefresh());
        autoRefresh.setTooltipText("Keeps a good reference current. Cannot rescue a stale one.");
        autoRefresh.addValueChangeListener(e -> {
            bedDiff.setAutoRefresh(Boolean.TRUE.equals(e.getValue()));
            showNotification("Reference self-refresh " + (bedDiff.isAutoRefresh() ? "on" : "off"));
        });

        final Checkbox strict = new Checkbox("Auto-start only on a bed that matches an empty photo");
        strict.setValue(bedDiff.isStrict());
        strict.setTooltipText("Off: a mid-range reading passes if the AI says the bed is clear.");
        strict.addValueChangeListener(e -> {
            bedDiff.setStrict(Boolean.TRUE.equals(e.getValue()));
            showNotification("Matching photo " + (bedDiff.isStrict() ? "required" : "not required"));
        });

        final Checkbox twoPass = new Checkbox("Confirm a clear bed with a second look");
        twoPass.setValue(bedDiff.isTwoPass());
        twoPass.setTooltipText("Costs one extra check, and only when the bed looks clear.");
        twoPass.addValueChangeListener(e -> {
            bedDiff.setTwoPass(Boolean.TRUE.equals(e.getValue()));
            showNotification("Second-look confirmation " + (bedDiff.isTwoPass() ? "on" : "off"));
        });

        final Checkbox photoBank = new Checkbox("Also accept empty-bed photos at other heights");
        photoBank.setValue(bedDiff.isPhotoBank());
        photoBank.addValueChangeListener(e -> {
            bedDiff.setPhotoBank(Boolean.TRUE.equals(e.getValue()));
            showMatchWarning();
            showNotification("Empty-bed photos at other heights " + (bedDiff.isPhotoBank() ? "on" : "off"));
        });

        final IntegerField cooldown = new IntegerField();
        cooldown.setValue((int) bedDiff.getPostPrintCooldown().toMinutes());
        cooldown.setMin(0);
        cooldown.setStepButtonsVisible(true);
        cooldown.setWidth("170px");
        cooldown.setHelperText("0 = off");
        cooldown.setTooltipText("Minutes to wait after a print before this printer can take a job.");
        cooldown.addValueChangeListener(e -> {
            if (e.getValue() == null) {
                return;
            }
            bedDiff.setPostPrintCooldownMinutes(e.getValue());
            showNotification(e.getValue() == 0
                    ? "Post-print hold off - a printer can take a job as soon as it reports ready"
                    : "Holding printers %d min after a print".formatted(e.getValue()));
        });

        // One row per layer, each stating what it protects against. The previous single wrapping row of seven
        // controls gave no clue which of them mattered, or that one was switched off deliberately.
        box.add(layerRow(pixelToggle, null,
                "Compares the live frame with the saved reference, no model involved. Catches a dark part on a "
                + "dark plate.",
                limit, null));
        box.add(layerRow(photoBank, null,
                "The bed parks at a different height after each print. If it matches a photo from that height, it passes the "
                + "comparison above, and the AI still has to agree. Off keeps the photos but refuses more empty beds.",
                matchValue, null));
        box.add(layerRow(strict, null,
                "The bed has to look like the reference or one of the empty photos at other heights. A height with "
                + "no photo yet waits until you mark the bed cleared, which keeps one.",
                new Span("above %.1f".formatted(bedDiff.trustCeiling())),
                bedDiff.isStrict() ? null : "off - only the AI stands between a mid-range reading and a start"));
        box.add(layerRow(twoPass, null,
                "A clear verdict must survive a second, freshly captured snapshot.",
                new Span("2 passes"), null));
        box.add(layerRow(null, "Hold after a print finishes",
                "The bed is certainly occupied right after a print, so nothing is dispatched during this window.",
                cooldown, null));
        box.add(layerRow(autoRefresh, null,
                "Adopts a passing frame as the new baseline, but only well under the limit. Capture the first "
                + "one by hand.",
                new Span("≤ %.1f adopts".formatted(bedDiff.trustCeiling())), null));

        box.add(layerRow(null, "Heatmap shading",
                "How strongly the \"What differs\" picture is coloured. Blocks nothing.", blockLimit, null));
        return box;
    }

    // -------------------------------------------------------------------------
    // Connection section
    // -------------------------------------------------------------------------

    private Div buildConnectionSection() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");

        final boolean configured = ollama.isEnabled();
        final String urlText = config.ollama().url().orElse("(not configured)");
        final String model = aiModel.model();
        final String failureInterval = config.ollama().failureCheckInterval().toString();
        final String firstLayerDelay = config.ollama().firstLayerDelay().toString();
        final String timeout = config.ollama().timeout().toString();

        final Span connectionBadge = new Span(configured ? "● Connected" : "● Not set up (optional)");
        connectionBadge.getStyle()
                .setColor(configured ? "var(--lumo-success-text-color)" : "var(--lumo-secondary-text-color)")
                .setFontWeight("bold");

        // One line, because none of this changes without a restart - it's reference material, not a dashboard.
        // Six labelled rows of static config were taking as much vertical space as the results they sat above.
        final Div head = new Div();
        head.addClassName("ai-conn-line");
        final Span summary = new Span(configured ? "%s · %s".formatted(model, urlText) : "AI checks need an Ollama server. Everything else works without one.");
        summary.addClassName("bp-mut");
        head.add(connectionBadge, summary);

        final Div detail = new Div(
                row("Failure check interval:", new Span(failureInterval)),
                row("First-layer delay:", new Span(firstLayerDelay)),
                row("Request timeout:", new Span(timeout)),
                new Span("To change these, open Settings, App settings, AI checks. "
                        + "The model is picked on the Model tab."));
        final Details more = new Details("Ollama connection details", detail);
        more.addClassName("bed-card-diag");

        section.add(head, more);
        return section;
    }

    // -------------------------------------------------------------------------
    // Runtime control section
    // -------------------------------------------------------------------------

    private Div buildControlSection() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");
        section.add(new H4("Runtime controls"));

        final Checkbox enableToggle = new Checkbox("AI checks enabled");
        enableToggle.setValue(aiService.isRuntimeEnabled());
        enableToggle.setTooltipText("Disable to suspend all scheduled AI checks without restarting. On-demand checks are also disabled. "
                + "Plate watch doesn't use the AI and has its own switch on the Safety tab.");
        enableToggle.addValueChangeListener(e -> {
            aiService.setRuntimeEnabled(e.getValue());
            showNotification("AI checks " + (e.getValue() ? "enabled" : "disabled"));
        });

        if (ollama.isEnabled()) {
            section.add(enableToggle);
        } else {
            final Span note = new Span("AI checks are optional and not set up. With auto-start on, the next queued print starts after you "
                    + "press Bed cleared. To use AI checks, enter your Ollama server under Settings, App settings, AI checks.");
            note.getStyle().setColor("var(--lumo-secondary-text-color)");
            section.add(note);
        }

        return section;
    }

    // -------------------------------------------------------------------------
    // Results section
    // -------------------------------------------------------------------------

    /**
     * Every printer's last check, once. This was two sections - a grid of results and, below it, a stack of
     * snapshot cards - which listed the same five printers twice in two different shapes, the same duplication
     * the Automation overview had before its printer table. The snapshot is now a column, so a row carries the
     * frame, the verdict and the reason together instead of making you match them up by name across two lists.
     */
    private Div buildResultsSection() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");
        section.add(new H4("Last check per printer"));
        final Span sub = new Span("The exact frame the model looked at, why the check ran, and what it concluded. "
                + "Click a thumbnail to enlarge.");
        sub.addClassName("bed-protect-sub");
        section.add(sub);

        if (grid.getColumns().isEmpty()) {
            // Guard: this view can be re-attached (it lives inside the Automation page's tabs) and the grids
            // are fields - reconfiguring columns on every attach would duplicate them.
            grid.addColumn(PrinterAiRow::printerName).setHeader("Printer").setAutoWidth(true).setFlexGrow(0);
            // The analyzed frame, pulled from the same CheckRecord the old snapshot cards used.
            grid.addComponentColumn(row -> aiService.getLastCheck(row.printerName())
                    .filter(rec -> rec.snapshot() != null)
                    .map(rec -> (com.vaadin.flow.component.Component) snapshotImage(rec, "96px"))
                    .orElseGet(() -> {
                        final Span none = new Span("no frame");
                        none.addClassName("bp-mut");
                        return none;
                    })).setHeader("Snapshot").setAutoWidth(true).setFlexGrow(0);
            grid.addColumn(PrinterAiRow::checkType).setHeader("Check").setAutoWidth(true).setFlexGrow(0);
            grid.addComponentColumn(row -> aiService.getLastCheck(row.printerName())
                    .map(rec -> (com.vaadin.flow.component.Component) triggerChip(rec.trigger()))
                    .orElseGet(Span::new)).setHeader("Trigger").setAutoWidth(true).setFlexGrow(0);
            grid.addComponentColumn(row -> {
                final Span s = new Span(row.resultText());
                // No check yet is not a pass - grey, not green
                s.getStyle().setColor("—".equals(row.checkType()) ? "var(--lumo-secondary-text-color)" : switch (row.severity()) {
                    case OK -> "var(--lumo-success-text-color)";
                    case WARN -> "var(--lumo-warning-text-color, #e8a33d)";
                    case FAIL -> "var(--lumo-error-text-color)";
                });
                return s;
            }).setHeader("Result").setWidth("260px").setFlexGrow(1);
            grid.addColumn(PrinterAiRow::timeAgo).setHeader("When").setAutoWidth(true).setFlexGrow(0);
            grid.addComponentColumn(row -> {
                final Button btn = new Button("Check Now", new Icon(VaadinIcon.EYE));
                btn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
                btn.setTooltipText("Run a failure detection check on this printer now");
                btn.setEnabled(aiService.isEnabled());
                btn.addClickListener(e -> doManualCheck(row.printerName()));
                return btn;
            }).setHeader("Action").setAutoWidth(true).setFlexGrow(0);

            grid.setWidth("100%");
            grid.setAllRowsVisible(true);
            grid.addThemeVariants(GridVariant.LUMO_WRAP_CELL_CONTENT, GridVariant.LUMO_ROW_STRIPES);
            grid.setColumnReorderingAllowed(true);
            GridLayoutMemory.remember(grid, "ai-status");
            grid.getColumns().forEach(c -> c.setResizable(true));
        }

        section.add(grid);

        final Button refresh = new Button("Refresh", new Icon(VaadinIcon.REFRESH), e -> refreshGrid());
        refresh.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        section.add(refresh);
        section.add(statusSpan);

        refreshGrid();
        return section;
    }

    // -------------------------------------------------------------------------
    // Last checked snapshot per printer
    // -------------------------------------------------------------------------

    // -------------------------------------------------------------------------
    // History
    // -------------------------------------------------------------------------

    private Div buildHistorySection() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");
        section.add(new H4("Check history"));
        section.add(new Span("The last %d check attempts across the farm, newest first (in-memory - resets on restart). Click a row to see the analyzed snapshot.".formatted(50)));

        if (historyGrid.getColumns().isEmpty()) {
            // Same re-attach guard as the results grid above
            historyGrid.addColumn(rec -> TIME_FMT.format(rec.at().atZone(ZoneId.systemDefault()))).setHeader("When").setAutoWidth(true);
            historyGrid.addColumn(PrintAiService.CheckRecord::printer).setHeader("Printer").setAutoWidth(true);
            historyGrid.addColumn(rec -> checkTypeLabel(rec.checkType())).setHeader("Check").setAutoWidth(true);
            historyGrid.addComponentColumn(rec -> triggerChip(rec.trigger())).setHeader("Trigger").setAutoWidth(true);
            historyGrid.addComponentColumn(this::resultSpan).setHeader("Result").setAutoWidth(true);
            // The calibration data: every bed check records its measured diff, so the threshold can be set from
            // real numbers (empty beds vs beds with a part) instead of guessed.
            historyGrid.addColumn(rec -> rec.pixelDiff() == null ? "—" : "%.2f".formatted(rec.pixelDiff()))
                    .setHeader("Pixel diff").setAutoWidth(true);
            historyGrid.addColumn(PrintAiService.CheckRecord::description).setHeader("Description").setFlexGrow(1);
            historyGrid.setWidth("100%");
            // Up to 1000 checks now - a scrolling grid that renders the rows in view, not one row per check
            historyGrid.setHeight("70vh");
            historyGrid.addThemeVariants(GridVariant.LUMO_WRAP_CELL_CONTENT, GridVariant.LUMO_ROW_STRIPES, GridVariant.LUMO_COMPACT);
            historyGrid.setColumnReorderingAllowed(true);
            GridLayoutMemory.remember(historyGrid, "ai-history");
            historyGrid.getColumns().forEach(c -> c.setResizable(true));
            historyGrid.addItemClickListener(e -> showSnapshotDialog(e.getItem()));
        }
        setHistoryItems(true);

        section.add(historyGrid);
        return section;
    }

    /** Newest check shown in the history grid - the grid is only refilled when a new check arrives. */
    private java.time.Instant historyShownAt;

    /** Refills the history grid when there's a newer check (refilling every tick would jump it back to the top). */
    private void setHistoryItems(final boolean force) {
        final List<PrintAiService.CheckRecord> history = aiService.getHistory();
        final java.time.Instant newest = history.isEmpty() ? null : history.get(0).at();
        if (force || !java.util.Objects.equals(newest, historyShownAt)) {
            historyShownAt = newest;
            historyGrid.setItems(history);
        }
    }

    private void showSnapshotDialog(final PrintAiService.CheckRecord rec) {
        final Dialog dialog = new Dialog();
        dialog.setHeaderTitle("%s — %s (%s)".formatted(rec.printer(), checkTypeLabel(rec.checkType()),
                TIME_FMT.format(rec.at().atZone(ZoneId.systemDefault()))));
        dialog.setWidth("860px");
        final VerticalLayout layout = new VerticalLayout();
        layout.setPadding(false);
        // Older checks keep their frame on disk only - frameOf reads it back
        final byte[] frame = aiService.frameOf(rec);
        if (frame != null) {
            final Image img = new Image(new StreamResource("ai-check.jpg",
                    () -> new ByteArrayInputStream(frame)), "AI check snapshot");
            img.setWidth("100%");
            img.getStyle().set("border-radius", "6px");
            layout.add(img);
        } else {
            layout.add(new Span("No snapshot could be grabbed for this check."));
        }
        layout.add(new HorizontalLayout(triggerChip(rec.trigger()), resultSpan(rec)));
        if (rec.context() != null && !rec.context().isBlank()) {
            layout.add(new Span("HMS/error hint given to the model: " + rec.context()));
        }
        final Span desc = new Span(rec.description());
        layout.add(desc);
        dialog.add(layout);
        dialog.getFooter().add(new Button("Close", e -> dialog.close()));
        dialog.open();
    }

    private Image snapshotImage(final PrintAiService.CheckRecord rec, final String width) {
        final Image img = new Image(Pictures.of("ai-check-%s.jpg".formatted(rec.printer()), () -> aiService.frameOf(rec)), "AI check snapshot for " + rec.printer());
        img.setWidth(width);
        img.getStyle().set("border-radius", "6px").setCursor("pointer");
        img.addClickListener(e -> showSnapshotDialog(rec));
        return img;
    }

    private static String checkTypeLabel(final String checkType) {
        return switch (checkType) {
            case "bed-clear" -> "Bed Clear";
            case "first-layer" -> "First Layer";
            case "failure" -> "Failure Detection";
            default -> checkType;
        };
    }

    private static Span triggerChip(final String trigger) {
        final String label = switch (trigger == null ? "" : trigger) {
            case "manual" -> "Manual check";
            case "scheduled" -> "Scheduled check";
            case "start-next" -> "Start Next gate";
            case "auto-start" -> "Auto-start gate";
            case "test" -> "Prompt test";
            case "plate-watch" -> "Plate watch";
            default -> trigger;
        };
        final Span chip = new Span(label);
        chip.getStyle().setColor("var(--lumo-secondary-text-color)")
                .set("border", "1px solid var(--lumo-contrast-30pct)")
                .set("border-radius", "10px")
                .set("padding", "0 8px")
                .set("font-size", "0.85em");
        return chip;
    }

    private Span resultSpan(final PrintAiService.CheckRecord rec) {
        final Span s;
        if (rec.good() == null) {
            s = new Span("— did not complete");
            s.getStyle().setColor("var(--lumo-secondary-text-color)");
            return s;
        }
        final String icon = switch (rec.severity()) {
            case OK -> "✓";
            case WARN -> "⚠";
            case FAIL -> "✗";
        };
        s = new Span("%s %s".formatted(icon, rec.good() ? "OK" : "Problem"));
        s.getStyle().setFontWeight("bold").setColor(switch (rec.severity()) {
            case OK -> "var(--lumo-success-text-color)";
            case WARN -> "var(--lumo-warning-text-color, #e8a33d)";
            case FAIL -> "var(--lumo-error-text-color)";
        });
        return s;
    }


    // -------------------------------------------------------------------------
    // Prompt editors
    // -------------------------------------------------------------------------

    private Div buildPromptsSection() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");
        section.add(new H4("Check prompts"));
        section.add(new Span("The exact prompts sent to the model (%s) for each check, editable at runtime (saved to bambu-ai-prompts.json, applies to the next check immediately). "
                .formatted(config.ollama().model())
                + "Keep the leading answer keyword instructions intact - result parsing looks for that first word."));

        // One shared printer picker for the per-prompt Test buttons: grabs that printer's current camera frame and
        // runs the (possibly unsaved) prompt text against it, so a prompt can be tuned without waiting for a real check.
        final ComboBox<String> testPrinter = new ComboBox<>("Test against printer");
        testPrinter.setItems(printers.getPrinters().stream().map(p -> p.getName()).sorted().toList());
        testPrinter.setClearButtonVisible(true);
        testPrinter.setTooltipText("Printer whose current camera frame the prompt tests below will use.");
        final Button testAll = new Button("Test all three now", new Icon(VaadinIcon.FLASK));
        testAll.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        testAll.setTooltipText("Runs all three saved prompts against one capture.");
        testAll.addClickListener(e -> runAllPromptsTest(testPrinter.getValue()));
        final HorizontalLayout testBar = new HorizontalLayout(testPrinter, testAll);
        testBar.setDefaultVerticalComponentAlignment(com.vaadin.flow.component.orderedlayout.FlexComponent.Alignment.END);
        section.add(testBar);

        for (final AiPromptService.PromptType type : AiPromptService.PromptType.values()) {
            section.add(buildPromptEditor(type, testPrinter));
        }
        section.add(buildContextEditor());
        return section;
    }

    /** Editor for the HMS/error context wrapper - not a standalone check, so no keyword or Test button. */
    private Div buildContextEditor() {
        final Div wrap = new Div();
        wrap.getStyle().set("margin-top", "24px").set("border-top", "1px solid var(--lumo-contrast-20pct)").set("padding-top", "16px");

        final Span customized = new Span("customized");
        customized.getStyle().setColor("var(--lumo-primary-text-color)").set("font-size", "0.85em")
                .set("border", "1px solid var(--lumo-primary-color-50pct)").set("border-radius", "10px").set("padding", "0 8px");
        customized.setVisible(prompts.isContextCustomized());

        final Span title = new Span("HMS / error context hint ");
        title.getStyle().setFontWeight("bold");
        wrap.add(new Div(title, customized));
        wrap.add(new Div(new Span("Prepended to the three checks above ONLY when the printer is actively reporting an "
                + "HMS alert or print-error code, so the model gets that as a hint. This is what makes the checks "
                + "HMS-aware - there is no separate HMS check. Keep the {context} placeholder; it is replaced with the "
                + "live code/description.")));

        final TextArea area = new TextArea();
        area.setWidthFull();
        area.setValue(prompts.getContextTemplate());
        area.getStyle().set("--vaadin-input-field-height", "auto");
        area.setMinHeight("120px");
        wrap.add(area);

        final Button save = new Button("Save", new Icon(VaadinIcon.CHECK), e -> {
            prompts.setContextTemplate(area.getValue());
            customized.setVisible(prompts.isContextCustomized());
            area.setValue(prompts.getContextTemplate());
            if (!area.getValue().contains("{context}")) {
                showError("Heads up: the {context} placeholder is missing, so the live HMS code won't be inserted.");
            } else {
                showNotification("HMS context hint %s".formatted(prompts.isContextCustomized() ? "saved" : "reset to default (matched the default text)"));
            }
        });
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        final Button reset = new Button("Reset to default", new Icon(VaadinIcon.ROTATE_LEFT), e -> {
            prompts.resetContext();
            area.setValue(prompts.getContextTemplate());
            customized.setVisible(false);
            showNotification("HMS context hint reset to default");
        });
        reset.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        wrap.add(new HorizontalLayout(save, reset));
        return wrap;
    }

    private Div buildPromptEditor(final AiPromptService.PromptType type, final ComboBox<String> testPrinter) {
        final Div wrap = new Div();
        wrap.getStyle().set("margin-top", "16px");

        final Span customized = new Span("customized");
        customized.getStyle().setColor("var(--lumo-primary-text-color)").set("font-size", "0.85em")
                .set("border", "1px solid var(--lumo-primary-color-50pct)").set("border-radius", "10px").set("padding", "0 8px");
        customized.setVisible(prompts.isCustomized(type));

        final Span title = new Span(type.label() + " ");
        title.getStyle().setFontWeight("bold");
        final Span keywordHint = new Span(" (model must answer %s-first)".formatted(type.positiveKeyword()));
        keywordHint.getStyle().setColor("var(--lumo-secondary-text-color)").set("font-size", "0.85em");
        wrap.add(new Div(title, customized, keywordHint));

        final TextArea area = new TextArea();
        area.setWidthFull();
        area.setValue(prompts.getPrompt(type));
        area.getStyle().set("--vaadin-input-field-height", "auto");
        area.setMinHeight("160px");
        wrap.add(area);

        final Button save = new Button("Save", new Icon(VaadinIcon.CHECK), e -> {
            prompts.setPrompt(type, area.getValue());
            customized.setVisible(prompts.isCustomized(type));
            area.setValue(prompts.getPrompt(type));
            showNotification("%s prompt %s".formatted(type.label(), prompts.isCustomized(type) ? "saved" : "reset to default (matched the default text)"));
        });
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        final Button reset = new Button("Reset to default", new Icon(VaadinIcon.ROTATE_LEFT), e -> {
            prompts.reset(type);
            area.setValue(prompts.getPrompt(type));
            customized.setVisible(false);
            showNotification("%s prompt reset to default".formatted(type.label()));
        });
        reset.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);

        final Button test = new Button("Test", new Icon(VaadinIcon.FLASK), e -> runPromptTest(type, testPrinter.getValue(), area.getValue()));
        test.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        test.setTooltipText("Run this prompt (as edited above, unsaved) against the selected printer's current camera frame");
        wrap.add(new HorizontalLayout(save, reset, test));
        return wrap;
    }

    /**
     * Grabs the selected printer's current frame and runs the (possibly unsaved) prompt text against it, then shows
     * the model's raw verdict + the analyzed frame. Tests the prompt in isolation - no HMS context is injected.
     */
    private void runPromptTest(final AiPromptService.PromptType type, final String printerName, final String promptText) {
        if (printerName == null || printerName.isBlank()) {
            showError("Pick a printer to test against first (the \"Test against printer\" box above).");
            return;
        }
        if (!ollama.isEnabled()) {
            showError("Ollama is not configured - set bambu.ollama.url first.");
            return;
        }
        showNotification("Testing %s prompt on %s…".formatted(type.label(), printerName));
        final Optional<UI> ui = Optional.ofNullable(UI.getCurrent());
        executor.submit(() -> {
            final Optional<OllamaService.AiResult> result = aiService.testPrompt(printerName, type, promptText);
            final byte[] snap = aiService.getLastCheck(printerName).map(PrintAiService.CheckRecord::snapshot).orElse(null);
            ui.ifPresent(u -> u.access(() -> {
                showPromptTestResult(type, printerName, snap, result);
                refreshGrid();
            }));
        });
    }

    /** Runs all three SAVED prompts against one frame (one light cycle), records each, and shows a combined verdict. */
    private void runAllPromptsTest(final String printerName) {
        if (printerName == null || printerName.isBlank()) {
            showError("Pick a printer to test against first (the \"Test against printer\" box above).");
            return;
        }
        if (!ollama.isEnabled()) {
            showError("Ollama is not configured - set bambu.ollama.url first.");
            return;
        }
        showNotification("Testing all three prompts on %s…".formatted(printerName));
        final java.util.Map<AiPromptService.PromptType, String> texts = new java.util.LinkedHashMap<>();
        for (final AiPromptService.PromptType type : AiPromptService.PromptType.values()) {
            texts.put(type, prompts.getPrompt(type));
        }
        final Optional<UI> ui = Optional.ofNullable(UI.getCurrent());
        executor.submit(() -> {
            final java.util.Map<AiPromptService.PromptType, Optional<OllamaService.AiResult>> results
                    = aiService.testPrompts(printerName, texts);
            ui.ifPresent(u -> u.access(() -> {
                showAllPromptsResult(printerName, results);
                refreshGrid();
            }));
        });
    }

    private void showAllPromptsResult(final String printerName,
            final java.util.Map<AiPromptService.PromptType, Optional<OllamaService.AiResult>> results) {
        final Dialog dialog = new Dialog();
        dialog.setHeaderTitle("Test all prompts — " + printerName);
        dialog.setWidth("620px");
        final VerticalLayout layout = new VerticalLayout();
        layout.setPadding(false);
        results.forEach((type, result) -> {
            final Span line;
            if (result.isEmpty()) {
                line = new Span("%s: — did not complete (no snapshot or AI error)".formatted(type.label()));
                line.getStyle().setColor("var(--lumo-secondary-text-color)");
            } else {
                final OllamaService.AiResult r = result.get();
                line = new Span("%s: %s-first %s — %s".formatted(type.label(), type.positiveKeyword(),
                        r.positive() ? "YES" : "no", truncate(r.description(), 160)));
                line.getStyle().setColor(switch (r.severity()) {
                    case OK -> "var(--lumo-success-text-color)";
                    case WARN -> "var(--lumo-warning-text-color, #e8a33d)";
                    case FAIL -> "var(--lumo-error-text-color)";
                });
            }
            layout.add(line);
        });
        layout.add(secondaryNote("All three were recorded in the check history below. Uses the SAVED prompts."));
        dialog.add(layout);
        dialog.getFooter().add(new Button("Close", e -> dialog.close()));
        dialog.open();
    }

    private void showPromptTestResult(final AiPromptService.PromptType type, final String printerName,
            final byte[] snapshot, final Optional<OllamaService.AiResult> result) {
        final Dialog dialog = new Dialog();
        dialog.setHeaderTitle("Prompt test — %s on %s".formatted(type.label(), printerName));
        dialog.setWidth("760px");
        final VerticalLayout layout = new VerticalLayout();
        layout.setPadding(false);
        if (snapshot == null) {
            final Span none = new Span("No camera snapshot could be grabbed for this printer, so the prompt could not be tested.");
            none.getStyle().setColor("var(--lumo-error-text-color)");
            layout.add(none);
        } else {
            final Image img = new Image(new StreamResource("prompt-test.jpg",
                    () -> new ByteArrayInputStream(snapshot)), "tested frame");
            img.setWidth("100%");
            img.getStyle().set("border-radius", "6px");
            layout.add(img);
            if (result.isEmpty()) {
                final Span err = new Span("The model did not answer (Ollama error or timeout).");
                err.getStyle().setColor("var(--lumo-error-text-color)");
                layout.add(err);
            } else {
                final OllamaService.AiResult r = result.get();
                final Span verdict = new Span("Model answered %s-first: %s".formatted(type.positiveKeyword(),
                        r.positive() ? "YES (matched \"%s\")".formatted(type.positiveKeyword()) : "no"));
                verdict.getStyle().setFontWeight("bold").setColor(switch (r.severity()) {
                    case OK -> "var(--lumo-success-text-color)";
                    case WARN -> "var(--lumo-warning-text-color, #e8a33d)";
                    case FAIL -> "var(--lumo-error-text-color)";
                });
                layout.add(verdict);
                layout.add(new Span(r.description()));
                layout.add(secondaryNote("This tests the prompt only - no HMS/error context was injected."));
            }
        }
        dialog.add(layout);
        dialog.getFooter().add(new Button("Close", e -> dialog.close()));
        dialog.open();
    }

    private static Span secondaryNote(final String text) {
        final Span s = new Span(text);
        s.getStyle().setColor("var(--lumo-secondary-text-color)").set("font-size", "0.85em");
        return s;
    }

    private void refreshGrid() {
        final List<PrinterAiRow> rows = new ArrayList<>();
        printers.getPrinters().forEach(printer -> {
            final Optional<PrintAiService.AiCheckResult> last = aiService.getLastResult(printer.getName());
            if (last.isPresent()) {
                final PrintAiService.AiCheckResult r = last.get();
                final String typeLabel = switch (r.checkType()) {
                    case "bed-clear" -> "Bed Clear";
                    case "first-layer" -> "First Layer";
                    default -> "Print";
                };
                final String icon = switch (r.severity()) {
                    case OK -> "✓";
                    case WARN -> "⚠";
                    case FAIL -> "✗";
                };
                rows.add(new PrinterAiRow(
                        printer.getName(),
                        typeLabel,
                        icon + " " + (r.description() == null ? "" : r.description()),
                        r.severity(),
                        formatTimeAgo(r.checkedAt())
                ));
            } else {
                // Nothing since this start - the last check saved before the restart, if there is one
                final Optional<PrintAiService.CheckRecord> saved = aiService.getLastCheck(printer.getName())
                        .filter(c -> c.good() != null && c.severity() != null);
                if (saved.isPresent()) {
                    final PrintAiService.CheckRecord c = saved.get();
                    final String typeLabel = switch (c.checkType()) {
                        case "bed-clear" -> "Bed Clear";
                        case "first-layer" -> "First Layer";
                        case "extrusion" -> "Extrusion";
                        case "presence" -> "Part Present";
                        default -> "Print";
                    };
                    final String icon = switch (c.severity()) {
                        case OK -> "✓";
                        case WARN -> "⚠";
                        case FAIL -> "✗";
                    };
                    rows.add(new PrinterAiRow(printer.getName(), typeLabel,
                            icon + " " + (c.description() == null ? "" : c.description()), c.severity(),
                            formatTimeAgo(c.at())));
                } else {
                    rows.add(new PrinterAiRow(printer.getName(), "—", "No check yet", OllamaService.Severity.OK, ""));
                }
            }
        });
        grid.setItems(rows);
        setHistoryItems(false);
        statusSpan.setText("Last refreshed: " + java.time.LocalTime.now().withNano(0));
    }

    private void doManualCheck(final String printerName) {
        showNotification("%s: running failure check…".formatted(printerName));
        final Optional<UI> ui = Optional.ofNullable(UI.getCurrent());
        aiService.checkFailure(printerName, "manual").thenAccept(result ->
                ui.ifPresent(u -> u.access(() -> {
                    if (result.isEmpty()) {
                        showError("%s: no snapshot available yet".formatted(printerName));
                    } else {
                        showNotification("%s: check done — %s".formatted(printerName, truncate(result.get().description(), 200)));
                    }
                    refreshGrid();
                })));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static HorizontalLayout row(final String label, final com.vaadin.flow.component.Component value) {
        final HorizontalLayout hl = new HorizontalLayout();
        hl.setSpacing(true);
        hl.setAlignItems(Alignment.BASELINE);
        final Span lbl = new Span(label);
        lbl.getStyle().setFontWeight("bold").setMinWidth("200px");
        hl.add(lbl, value);
        return hl;
    }

    private static String truncate(final String s, final int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max) + "…");
    }

    private static String formatTimeAgo(final Instant t) {
        if (t == null) return "";
        final long secs = Duration.between(t, Instant.now()).getSeconds();
        if (secs < 60) return "just now";
        if (secs < 3600) return "%d min ago".formatted(secs / 60);
        return "%dh %dm ago".formatted(secs / 3600, (secs % 3600) / 60);
    }

    private record PrinterAiRow(String printerName, String checkType, String resultText,
            OllamaService.Severity severity, String timeAgo) {}

}
     