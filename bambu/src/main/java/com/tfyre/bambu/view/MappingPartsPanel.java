package com.tfyre.bambu.view;

import com.tfyre.bambu.printer.GcodeSource;
import com.tfyre.bambu.printer.MappingPart;
import com.tfyre.bambu.printer.PartCatalog;
import com.tfyre.bambu.printer.BambuConst;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.CheckboxGroup;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextField;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Shared print-mapping editor used by both the Etsy and eBay Sales Orders views, so the two marketplaces behave
 * identically. Lets a listing map to one or more {@link MappingPart}s - each either a file from the batch print
 * library or a path already on every printer's SD card - with a per-part "copies per unit ordered" count (for
 * items that need more than one physical print per order, or a multi-plate kit of different gcodes).
 */
public class MappingPartsPanel extends Div {

    private final List<PartRow> rows = new ArrayList<>();
    private final Div rowsContainer = new Div();
    private final CheckboxGroup<String> printerSelect = new CheckboxGroup<>();
    private final Span totalJobsLabel = new Span();
    private final Button saveBtn = new Button("Save mapping");
    private Consumer<List<MappingPart>> onSave;

    private final Supplier<List<String>> libraryFilesSupplier;
    private final Function<String, List<Integer>> plateIdsSupplier;
    private final Supplier<List<String>> projectsSupplier;
    private final Function<String, List<String>> projectFilesSupplier;
    private final int orderedQuantity;

    public MappingPartsPanel(
            final Supplier<List<String>> libraryFilesSupplier,
            final Function<String, List<Integer>> plateIdsSupplier,
            final Supplier<List<String>> projectsSupplier,
            final Function<String, List<String>> projectFilesSupplier,
            final List<String> printerNames,
            final List<MappingPart> initialParts,
            final int orderedQuantity,
            final Consumer<List<MappingPart>> onSave,
            final BiConsumer<List<MappingPart>, List<String>> onQueue) {
        this.libraryFilesSupplier = libraryFilesSupplier;
        this.plateIdsSupplier = plateIdsSupplier;
        this.projectsSupplier = projectsSupplier;
        this.projectFilesSupplier = projectFilesSupplier;
        this.orderedQuantity = orderedQuantity;
        addClassName("mapping-parts-panel");

        rowsContainer.addClassName("mapping-parts-rows");
        add(rowsContainer);

        if (initialParts.isEmpty()) {
            addRow(null);
        } else {
            initialParts.forEach(this::addRow);
        }

        // "Map to a project": adds one part row per file in the project. Deliberately an expansion rather than a
        // stored project reference - the saved mapping is still a plain list of MappingPart, so existing mappings,
        // auto-queue, dispatch, the dry run and stock all behave exactly as before. Trade-off: adding a file to the
        // project later does NOT update mappings already saved; re-pick the project to refresh them.
        final ComboBox<String> projectSelect = new ComboBox<>();
        projectSelect.setPlaceholder("Add a whole project…");
        projectSelect.setWidth("260px");
        projectSelect.setItems(projectsSupplier.get());
        projectSelect.setTooltipText("Adds every part of that project. Each keeps its own pieces per order, tray "
                + "and filament - edit them individually afterwards.");
        projectSelect.addValueChangeListener(e -> {
            final String project = e.getValue();
            if (project == null || !e.isFromClient()) {
                return;
            }
            final List<String> files = projectFilesSupplier.apply(project);
            if (files.isEmpty()) {
                return;
            }
            // Drop a single empty starter row so picking a project on a fresh mapping doesn't leave a blank part
            if (rows.size() == 1 && rows.get(0).toMappingPart() == null) {
                removeRow(rows.get(0));
            }
            final java.util.Set<String> already = rows.stream()
                    .map(PartRow::toMappingPart)
                    .filter(Objects::nonNull)
                    .filter(part -> part.source() == GcodeSource.LIBRARY)
                    .map(MappingPart::path)
                    .collect(java.util.stream.Collectors.toSet());
            // One row per PART whose main file is in the project - a file that is another part's slice for some
            // printer type is that part, not a part of its own.
            final PartCatalog catalog = bean(PartCatalog.class);
            if (catalog == null) {
                return;
            }
            final java.util.Set<String> inProject = new java.util.HashSet<>(files);
            catalog.all().stream()
                    .filter(c -> inProject.contains(c.main().path()) && !already.contains(c.main().path()))
                    .map(c -> catalog.resolve(new MappingPart(GcodeSource.LIBRARY, c.main().path(), c.main().plate(), 1, null, null)))
                    .forEach(this::addRow);
            projectSelect.clear();
        });
        add(projectSelect);

        final Button addPart = new Button("Add part", new Icon(VaadinIcon.PLUS));
        addPart.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        addPart.addClickListener(e -> addRow(null));
        add(addPart);

        saveBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        saveBtn.addClickListener(e -> save());
        this.onSave = onSave;
        add(saveBtn);

        if (onQueue == null) {
            // Mapping-only mode (Mappings tab): no printer selection / queue controls
            return;
        }

        printerSelect.setLabel("Printer(s)");
        printerSelect.addClassName("mapping-printer-select");
        printerSelect.setItems(printerNames);
        printerSelect.addValueChangeListener(e -> updateTotalJobsLabel());
        add(printerSelect);

        totalJobsLabel.getStyle().setColor("var(--lumo-secondary-text-color)");
        add(totalJobsLabel);
        updateTotalJobsLabel();

        final Button queueBtn = new Button("Queue Print", new Icon(VaadinIcon.ARROW_CIRCLE_RIGHT));
        queueBtn.addThemeVariants(ButtonVariant.LUMO_SUCCESS);
        queueBtn.addClickListener(e -> onQueue.accept(collectParts(), new ArrayList<>(printerSelect.getValue())));
        add(queueBtn);
    }

    /** Saves the mapping: refuses (and says so) when a part was started but not finished. */
    public void save() {
        // Never save a row away without a word: a half-filled row used to vanish and the listing turned "manual".
        final List<Integer> bad = new java.util.ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).incomplete()) {
                bad.add(i + 1);
            }
        }
        if (!bad.isEmpty()) {
            final com.vaadin.flow.component.notification.Notification n = com.vaadin.flow.component.notification.Notification.show(
                    "Part %s is not complete: give its SD card path, or pick a part. Nothing was saved."
                            .formatted(bad.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", "))),
                    8000, com.vaadin.flow.component.notification.Notification.Position.MIDDLE);
            n.addThemeVariants(com.vaadin.flow.component.notification.NotificationVariant.LUMO_ERROR);
            return;
        }
        onSave.accept(collectParts());
    }

    /** For a dialog that puts Save in its own footer beside Cancel. */
    public Button detachSaveButton() {
        remove(saveBtn);
        return saveBtn;
    }

    /** Mapping-only variant for the Mappings tab: edit and save parts, no printer selection or queueing. */
    public MappingPartsPanel(
            final Supplier<List<String>> libraryFilesSupplier,
            final Function<String, List<Integer>> plateIdsSupplier,
            final Supplier<List<String>> projectsSupplier,
            final Function<String, List<String>> projectFilesSupplier,
            final List<MappingPart> initialParts,
            final Consumer<List<MappingPart>> onSave) {
        this(libraryFilesSupplier, plateIdsSupplier, projectsSupplier, projectFilesSupplier,
                List.of(), initialParts, 1, onSave, null);
    }

    private void addRow(final MappingPart initial) {
        final PartRow row = new PartRow(initial);
        rows.add(row);
        rowsContainer.add(row.container);
        updateTotalJobsLabel();
    }

    private void removeRow(final PartRow row) {
        rows.remove(row);
        rowsContainer.remove(row.container);
        updateTotalJobsLabel();
    }

    private List<MappingPart> collectParts() {
        return rows.stream().map(PartRow::toMappingPart).filter(Objects::nonNull).toList();
    }

    private void updateTotalJobsLabel() {
        final int perUnit = collectParts().stream().mapToInt(MappingPart::copiesPerUnit).sum();
        final int totalJobs = perUnit * Math.max(1, orderedQuantity);
        final int printerCount = printerSelect.getValue().size();
        totalJobsLabel.setText(printerCount > 0
                ? "Will queue %d job(s) across %d printer(s)".formatted(totalJobs, printerCount)
                : "Will queue %d job(s) - select a printer".formatted(totalJobs));
    }

    /** Looked up rather than injected: this panel is built with {@code new} by several views. */
    private static com.tfyre.bambu.printer.LibraryFileInfo fileInfo() {
        try {
            return jakarta.enterprise.inject.spi.CDI.current().select(com.tfyre.bambu.printer.LibraryFileInfo.class).get();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** "[P1] file" / "[H2D] file" - what the file is, in front of its name. */
    private static String labelled(final com.tfyre.bambu.printer.LibraryFileInfo fileInfo, final String file) {
        if (file == null) {
            return "";
        }
        return fileInfo == null ? file : "[%s] %s".formatted(fileInfo.of(file).badge(), file);
    }

    private static <T> T bean(final Class<T> type) {
        try {
            return jakarta.enterprise.inject.spi.CDI.current().select(type).get();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static final String DIM = "var(--lumo-secondary-text-color)";
    private static final String WARN = "var(--lumo-warning-text-color, #b26b00)";

    /** "P1 · H2D ×2" - which printer types can print a part, from its slices. */
    private static String slicesText(final PartCatalog.Part part) {
        return part.slices().entrySet().stream()
                .map(e -> BambuConst.PrinterModel.familyLabel(e.getKey()) + (e.getValue().makes() > 1 ? " ×" + e.getValue().makes() : ""))
                .collect(java.util.stream.Collectors.joining(" · "));
    }

    /**
     * One part of the mapping, as a card: its picture, name, which printer types can print it and what the main
     * slice is (plate, material, weight, time) - so three parts from one project no longer read as three
     * identical truncated file names. Click the card to open its fields. Plates are not picked here: each slice
     * prints its own plate, as the part catalog has it.
     */
    private final class PartRow {

        final Div container = new Div();
        private final Div head = new Div();
        private final Div fields = new Div();
        final ComboBox<GcodeSource> sourceSelect = new ComboBox<>("Source");
        final ComboBox<PartCatalog.Part> partSelect = new ComboBox<>("Part");
        final TextField sdPathField = new TextField("SD card path");
        final IntegerField sdPlateField = new IntegerField("Plate");
        final IntegerField copiesField = new IntegerField("Pieces per order");
        final ComboBox<Integer> amsSlotSelect = new ComboBox<>("Tray");
        final ComboBox<Integer> extraSlotSelect = new ComboBox<>("2nd filament tray");
        final ComboBox<String> filamentSelect = new ComboBox<>("Filament");
        final ComboBox<com.tfyre.bambu.printer.FilamentColor> colorSelect = new ComboBox<>("Colour");
        final Button removeBtn = new Button("Remove part", new Icon(VaadinIcon.TRASH));
        /** A mapped file that is no longer in the library: kept as it is unless the row is changed. */
        private MappingPart missing;

        PartRow(final MappingPart initial) {
            final PartCatalog catalog = bean(PartCatalog.class);
            final com.tfyre.bambu.printer.LibraryFileInfo info = fileInfo();
            container.addClassName("mapping-part-row");
            container.getStyle().set("border", "1px solid var(--lumo-contrast-10pct)").set("border-radius", "10px")
                    .set("padding", "8px 12px").set("margin-bottom", "8px").set("width", "100%").set("box-sizing", "border-box");
            head.getStyle().set("display", "grid").set("grid-template-columns", "44px minmax(0, 1fr) auto").set("gap", "12px")
                    .set("align-items", "center").set("cursor", "pointer");
            fields.getStyle().set("display", "flex").set("flex-wrap", "wrap").set("gap", "4px 12px").set("align-items", "baseline")
                    .set("margin-top", "8px");
            head.addClickListener(e -> fields.setVisible(!fields.isVisible()));

            sourceSelect.setItems(GcodeSource.values());
            sourceSelect.setItemLabelGenerator(s -> s == GcodeSource.LIBRARY ? "Library" : "SD card");
            sourceSelect.setWidth("120px");
            sourceSelect.setValue(GcodeSource.LIBRARY);
            sourceSelect.addValueChangeListener(e -> refresh());

            partSelect.setItems(catalog == null ? List.of() : catalog.all());
            partSelect.setItemLabelGenerator(c -> "%s  (%s)".formatted(c.name(), slicesText(c)));
            partSelect.setWidth("340px");
            partSelect.getStyle().set("--vaadin-combo-box-overlay-width", "520px");
            partSelect.setPlaceholder("Pick a part");
            partSelect.setTooltipText("The part, by name. Its slices - which file each printer type prints, which plate, "
                    + "how many one print makes - are set once on the Print page and used by every listing.");
            partSelect.addValueChangeListener(e -> {
                if (e.isFromClient()) {
                    missing = null;
                }
                refresh();
            });

            sdPathField.setWidth("240px");
            sdPathField.setPlaceholder("gcode/adapter.gcode.3mf");
            sdPathField.addValueChangeListener(e -> refresh());
            sdPlateField.setWidth("90px");
            sdPlateField.setValue(1);
            sdPlateField.setMin(1);
            sdPlateField.setStepButtonsVisible(true);

            copiesField.setWidth("140px");
            copiesField.setValue(1);
            copiesField.setMin(1);
            copiesField.setStepButtonsVisible(true);
            copiesField.setTooltipText("How many pieces of this part one unit sold needs.");
            copiesField.addValueChangeListener(e -> {
                updateTotalJobsLabel();
                refresh();
            });

            amsSlotSelect.setItems(AmsSlotSupport.ITEMS);
            amsSlotSelect.setItemLabelGenerator(AmsSlotSupport::label);
            amsSlotSelect.setWidth("140px");
            amsSlotSelect.setClearButtonVisible(true);
            amsSlotSelect.setPlaceholder("Printer default");
            amsSlotSelect.setTooltipText("Force one specific AMS tray. Blank uses whatever is loaded.");
            amsSlotSelect.addValueChangeListener(e -> refresh());

            extraSlotSelect.setItems(AmsSlotSupport.EXTRA_ITEMS);
            extraSlotSelect.setItemLabelGenerator(AmsSlotSupport::label);
            extraSlotSelect.setWidth("160px");
            extraSlotSelect.setClearButtonVisible(true);
            extraSlotSelect.setPlaceholder("None");
            extraSlotSelect.setTooltipText("For a slice that feeds from two filaments - a part with supports in another "
                    + "material. Where the second one is: on the H2D, usually the AMS HT on the other nozzle.");
            extraSlotSelect.addValueChangeListener(e -> refresh());

            filamentSelect.setItems("PLA", "PETG", "ASA", "ABS", "TPU", "PC", "PA", "PVA", "PET-CF", "PA-CF", "PLA-CF");
            filamentSelect.setAllowCustomValue(true);
            filamentSelect.addCustomValueSetListener(e -> filamentSelect.setValue(e.getDetail().toUpperCase()));
            filamentSelect.setWidth("120px");
            filamentSelect.setClearButtonVisible(true);
            filamentSelect.setPlaceholder("Any");
            filamentSelect.setTooltipText("Only send this part to a printer with this material loaded. Blank means no requirement.");
            filamentSelect.addValueChangeListener(e -> refresh());

            colorSelect.setItems(com.tfyre.bambu.printer.FilamentColor.values());
            colorSelect.setItemLabelGenerator(com.tfyre.bambu.printer.FilamentColor::label);
            colorSelect.setWidth("130px");
            colorSelect.setClearButtonVisible(true);
            colorSelect.setPlaceholder("Any");
            colorSelect.setTooltipText("Only use a tray whose colour is closest to this. Blank means any colour - "
                    + "which is how an order once printed in grey ASA because that tray happened to be first. "
                    + "A tray whose colour the printer hasn't reported never matches.");
            // The swatch is the point: "Black" and "Grey" are two words that look alike in a dropdown and very
            // much do not look alike on a customer's part.
            colorSelect.setRenderer(new com.vaadin.flow.data.renderer.ComponentRenderer<Div, com.tfyre.bambu.printer.FilamentColor>(c -> {
                final Span dot = new Span();
                dot.addClassName("filament-swatch");
                dot.getStyle().setBackgroundColor(c.hex());
                final Div row = new Div(dot, new Span(c.label()));
                row.addClassName("filament-swatch-row");
                return row;
            }));
            colorSelect.addValueChangeListener(e -> refresh());

            removeBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_SMALL);
            removeBtn.addClickListener(e -> removeRow(this));

            if (initial != null) {
                sourceSelect.setValue(initial.source());
                if (initial.source() == GcodeSource.LIBRARY) {
                    final java.util.Optional<PartCatalog.Part> part = catalog == null ? java.util.Optional.empty() : catalog.forMapping(initial);
                    if (part.isPresent()) {
                        partSelect.setValue(part.get());
                    } else {
                        missing = initial;
                    }
                } else {
                    sdPathField.setValue(initial.path());
                    sdPlateField.setValue(initial.plateId());
                }
                copiesField.setValue(initial.copiesPerUnit());
                amsSlotSelect.setValue(initial.amsSlot());
                extraSlotSelect.setValue(initial.extraSlots().isEmpty() ? null : initial.extraSlots().get(0));
                filamentSelect.setValue(initial.filamentType());
                colorSelect.setValue(initial.color().orElse(null));
            }
            fields.add(sourceSelect, partSelect, sdPathField, sdPlateField, copiesField, amsSlotSelect, extraSlotSelect,
                    filamentSelect, colorSelect, removeBtn);
            container.add(head, fields);
            // A part already chosen opens folded; a new row opens ready to pick one.
            fields.setVisible(initial == null);
            refresh();
        }

        /** Redraws the card's head from the fields, and shows only the fields that apply. */
        private void refresh() {
            final boolean isLibrary = sourceSelect.getValue() == GcodeSource.LIBRARY;
            partSelect.setVisible(isLibrary);
            sdPathField.setVisible(!isLibrary);
            sdPlateField.setVisible(!isLibrary);
            final com.tfyre.bambu.printer.LibraryFileInfo info = fileInfo();
            final PartCatalog.Part part = isLibrary ? partSelect.getValue() : null;
            final boolean twoFilaments = part != null && info != null && info.filamentCount(part.main().path()) > 1;
            extraSlotSelect.setVisible(twoFilaments || extraSlotSelect.getValue() != null);

            head.removeAll();
            final com.vaadin.flow.component.html.Image pic = new com.vaadin.flow.component.html.Image();
            pic.setAlt("");
            pic.getStyle().set("width", "44px").set("height", "44px").set("object-fit", "contain").set("border-radius", "8px")
                    .set("background", "var(--lumo-contrast-10pct)");
            if (part != null && info != null) {
                final String path = part.main().path();
                pic.setSrc(new com.vaadin.flow.server.StreamResource("part.png", () -> {
                    final byte[] bytes = info.thumbnail(path);
                    return new java.io.ByteArrayInputStream(bytes == null ? new byte[0] : bytes);
                }));
            }
            final Span name = new Span();
            name.getStyle().set("font-weight", "600").set("overflow-wrap", "anywhere");
            final Span facts = new Span();
            facts.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
            final Span warn = new Span();
            warn.getStyle().setColor(WARN).set("font-size", "var(--lumo-font-size-s)");
            if (!isLibrary) {
                name.setText(sdPathField.getValue() == null || sdPathField.getValue().isBlank() ? "SD card file" : sdPathField.getValue());
                facts.setText("On every printer's SD card · plate %d · not checked by the app"
                        .formatted(sdPlateField.getValue() == null ? 1 : sdPlateField.getValue()));
            } else if (part != null) {
                name.setText(part.name());
                final List<String> f = new ArrayList<>();
                f.add(slicesText(part));
                if (info != null) {
                    final com.tfyre.bambu.printer.LibraryFileInfo.Details d = info.details(part.main().path());
                    if (d.plates() > 1) {
                        f.add("plate " + part.main().plate());
                    }
                    if (!d.material().isBlank()) {
                        f.add(d.material());
                    }
                    if (d.grams() > 0) {
                        f.add("%.0f g".formatted(d.grams()));
                    }
                    if (d.seconds() > 0) {
                        f.add("%dh %02dm".formatted(d.seconds() / 3600, d.seconds() % 3600 / 60));
                    }
                }
                facts.setText(String.join(" · ", f));
                if (twoFilaments && extraSlotSelect.getValue() == null) {
                    warn.setText("Uses %d filaments - set the 2nd filament tray, or no printer will take it"
                            .formatted(info.filamentCount(part.main().path())));
                }
            } else if (missing != null) {
                name.setText(missing.path());
                warn.setText("Not in the library any more - pick its part again, or upload the file on the Print page");
            } else {
                name.setText("New part");
                facts.setText("Pick a part");
            }
            final Div text = new Div(new Div(name), new Div(facts));
            if (!warn.getText().isEmpty()) {
                text.add(new Div(warn));
            }
            text.getStyle().set("min-width", "0");
            final Div chips = new Div();
            chips.getStyle().set("display", "flex").set("gap", "6px").set("flex-wrap", "wrap").set("justify-content", "flex-end");
            chips.add(chip("%d per order".formatted(copiesField.getValue() == null ? 1 : copiesField.getValue())));
            final String tray = (amsSlotSelect.getValue() == null ? "" : AmsSlotSupport.label(amsSlotSelect.getValue()) + " ")
                    + (filamentSelect.getValue() == null ? "" : filamentSelect.getValue())
                    + (colorSelect.getValue() == null ? "" : " " + colorSelect.getValue().label());
            if (!tray.isBlank()) {
                chips.add(chip(tray.strip()));
            }
            if (extraSlotSelect.getValue() != null) {
                chips.add(chip("2nd " + AmsSlotSupport.label(extraSlotSelect.getValue())));
            }
            head.add(pic, text, chips);
        }

        private static Span chip(final String text) {
            final Span s = new Span(text);
            s.getStyle().set("font-size", "var(--lumo-font-size-s)").set("padding", "2px 8px").set("border-radius", "6px")
                    .set("border", "1px solid var(--lumo-contrast-20pct)").set("white-space", "nowrap");
            return s;
        }

        /** Something was picked or typed, but not enough to make a part - saving would silently drop it. */
        boolean incomplete() {
            return sourceSelect.getValue() != GcodeSource.LIBRARY
                    && sdPathField.getValue() != null && !sdPathField.getValue().isBlank() && toMappingPart() == null;
        }

        MappingPart toMappingPart() {
            final GcodeSource source = sourceSelect.getValue();
            final int copies = copiesField.getValue() == null ? 1 : copiesField.getValue();
            final Integer amsSlot = amsSlotSelect.getValue();
            final String filamentType = filamentSelect.getValue();
            final String filamentColor = colorSelect.getValue() == null ? null : colorSelect.getValue().label();
            final List<Integer> extra = extraSlotSelect.getValue() == null ? List.of() : List.of(extraSlotSelect.getValue());
            if (source == GcodeSource.LIBRARY) {
                final PartCatalog.Part part = partSelect.getValue();
                if (part == null) {
                    // A file gone from the library keeps its mapping as it was until the row is changed.
                    return missing == null ? null : new MappingPart(missing.source(), missing.path(), missing.plateId(), copies,
                            amsSlot, filamentType, filamentColor, missing.variants(), missing.variantYields(), extra);
                }
                // Every slice the part has goes with it: saving must not take a printer type off the part.
                final java.util.Map<String, String> variants = new java.util.LinkedHashMap<>();
                final java.util.Map<String, Integer> yields = new java.util.LinkedHashMap<>();
                part.slices().forEach((family, s) -> {
                    if (!family.equals(part.primary())) {
                        variants.put(family, s.path());
                        yields.put(family, s.makes());
                    }
                });
                return new MappingPart(GcodeSource.LIBRARY, part.main().path(), part.main().plate(), copies, amsSlot,
                        filamentType, filamentColor, variants, yields, extra);
            }
            if (sdPathField.getValue() == null || sdPathField.getValue().isBlank()) {
                return null;
            }
            final int plate = sdPlateField.getValue() == null ? 1 : sdPlateField.getValue();
            return new MappingPart(GcodeSource.SD_CARD, sdPathField.getValue().trim(), plate, copies, amsSlot,
                    filamentType, filamentColor);
        }
    }

}
