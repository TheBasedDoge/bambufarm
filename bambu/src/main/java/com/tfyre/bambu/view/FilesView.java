package com.tfyre.bambu.view;

import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.YesNoCancelDialog;
import com.tfyre.bambu.printer.BambuConst;
import com.tfyre.bambu.printer.LibraryFileInfo;
import com.tfyre.bambu.printer.LibraryService;
import com.tfyre.bambu.printer.LibraryService.Part;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Image;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.component.upload.receivers.MultiFileBuffer;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.StreamResource;
import io.quarkus.runtime.configuration.MemorySize;
import jakarta.annotation.security.RolesAllowed;
import jakarta.inject.Inject;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Files - the print-file library, one row per part.
 * <p>
 * A part is printed from one slice per printer type - P1, X1, H2D, A1, and whatever is added to
 * {@link BambuConst.PrinterModel#FAMILIES} later. Each row shows which types can print the part, with the main
 * slice's material, weight and time; beside them, which listings use it and how it has been printing. Open a row
 * for its slices: add one for another printer type, replace or take one off, and how many one print makes.
 * <p>
 * This is where files are added and replaced. Replacing keeps the file's name, so mappings and stock stay
 * attached, and keeps the outgoing version so it can be put back.
 */
@Route(value = "files", layout = com.tfyre.bambu.MainLayout.class)
@PageTitle("Print")
@RolesAllowed(SystemRoles.ROLE_ADMIN)
public class FilesView extends VerticalLayout implements NotificationHelper {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.ENGLISH);
    private static final String DIM = "var(--lumo-secondary-text-color)";
    private static final String WARN = "var(--lumo-warning-color, #e8a33d)";
    private static final String BAD = "var(--lumo-error-color)";
    private static final String ROW = "56px minmax(0, 2.2fr) minmax(0, 2.6fr) minmax(110px, auto)";
    private static final List<String> FILTERS = List.of("All parts", "Not mapped", "Can't print on every printer", "Needs attention");

    @Inject
    LibraryService library;
    @Inject
    LibraryFileInfo fileInfo;
    @Inject
    com.tfyre.bambu.printer.BambuPrinters printers;
    @ConfigProperty(name = "quarkus.http.limits.max-body-size")
    MemorySize maxBodySize;

    private final TextField search = new TextField();
    private final Select<String> filter = new Select<>();
    private final ComboBox<String> uploadProject = new ComboBox<>("Save into project");
    private final Span summary = new Span();
    private final Div list = new Div();
    private final Set<String> open = new HashSet<>();
    /** Groups folded shut on this page. */
    private final Set<String> folded = new HashSet<>();
    private java.util.Map<String, String> groupOf = java.util.Map.of();
    /** path|modified → picture. Kept across renders so a click does not make the browser reload every thumbnail. */
    private final java.util.Map<String, StreamResource> thumbnails = new java.util.HashMap<>();
    @Inject
    jakarta.enterprise.inject.Instance<com.tfyre.bambu.view.batchprint.BatchPrintView> printPanelInstance;
    private com.tfyre.bambu.view.batchprint.BatchPrintView printPanel;
    private boolean built;

    @Override
    protected void onAttach(final AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        if (!built) {
            built = true;
            build();
        }
        render();
    }

    private void build() {
        setPadding(true);
        setSpacing(true);
        addClassName("print-page");

        search.setPlaceholder("Search files, listings, materials");
        search.setClearButtonVisible(true);
        search.setWidth("300px");
        search.setValueChangeMode(ValueChangeMode.TIMEOUT);
        search.addValueChangeListener(e -> render());
        filter.setItems(FILTERS);
        filter.setValue(FILTERS.get(0));
        filter.addValueChangeListener(e -> render());
        summary.getStyle().setColor(DIM);
        final HorizontalLayout top = new HorizontalLayout(new H3("Print"), search, filter, summary);
        top.setAlignItems(FlexComponent.Alignment.BASELINE);
        top.getStyle().set("flex-wrap", "wrap");

        final MultiFileBuffer buffer = new MultiFileBuffer();
        final Upload upload = new Upload(buffer);
        upload.setAcceptedFileTypes(BambuConst.FILE_3MF);
        upload.setMaxFileSize((int) maxBodySize.asLongValue());
        upload.setDropLabel(new Span("Drop sliced .3mf files here (several at once, max %dM each)"
                .formatted(maxBodySize.asLongValue() / 1_000_000)));
        upload.addFileRejectedListener(e -> showError(e.getErrorMessage()));
        upload.addSucceededListener(e -> {
            final String bare = java.nio.file.Path.of(e.getFileName()).getFileName().toString();
            final String project = sanitize(uploadProject.getValue());
            report(library.save(project.isBlank() ? bare : project + "/" + bare, buffer.getFileData(e.getFileName()).getFile().toPath()));
            render();
        });
        uploadProject.setPlaceholder("Library root");
        uploadProject.setAllowCustomValue(true);
        uploadProject.setClearButtonVisible(true);
        uploadProject.setWidth("240px");
        uploadProject.setHelperText("Type a new name to start a project");
        uploadProject.addCustomValueSetListener(e -> {
            final String name = sanitize(e.getDetail());
            if (!name.isBlank()) {
                final List<String> items = new ArrayList<>(library.projects());
                if (!items.contains(name)) {
                    items.add(name);
                }
                uploadProject.setItems(items);
                uploadProject.setValue(name);
            }
        });
        final Span hint = new Span("A file with the same name as one already here replaces it and the old one is kept. "
                + "Name another printer type's slice like the part's file plus _H2D, _A1... and it joins that part by itself.");
        hint.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        final HorizontalLayout uploadRow = new HorizontalLayout(uploadProject, upload);
        uploadRow.setAlignItems(FlexComponent.Alignment.END);
        uploadRow.getStyle().set("flex-wrap", "wrap");

        list.setWidthFull();
        list.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "6px");
        // Folded away: it took the top third of the page for something done a few times a week
        final com.vaadin.flow.component.details.Details uploadBox =
                new com.vaadin.flow.component.details.Details("Upload sliced files", new Div(uploadRow, hint));
        uploadBox.setOpened(false);
        // The library on the left, printing it on the right. On a narrow screen the panel is not shown and a part's
        // own "Print" button opens the same thing as a page.
        printPanel = printPanelInstance.get().asPanel();
        final Div left = new Div(uploadBox, list);
        left.addClassName("print-library");
        final Div columns = new Div(left, printPanel);
        columns.addClassName("print-columns");
        add(PageTabs.PRINT.create(), top, columns);
    }

    /** Folder names become paths on disk - the same flat character set Batch Print allows. */
    private static String sanitize(final String raw) {
        return raw == null ? "" : raw.trim().replaceAll("[^a-zA-Z0-9 _-]", "").trim();
    }

    private void report(final LibraryService.Result result) {
        if (result.ok()) {
            showNotification(result.message(), java.time.Duration.ofSeconds(6));
        } else {
            showError(result.message());
        }
    }

    // -------------------------------------------------------------------------
    // the list
    // -------------------------------------------------------------------------
    private boolean needsAttention(final Part p) {
        return attentionReason(p) != null;
    }

    /** Why a row carries the amber bar, in words - or null when it does not. Shown on the row, not left to guess. */
    private String attentionReason(final Part p) {
        if (!fileInfo.details(p.mainPath()).sliced()) {
            return "Not sliced - re-export it from Bambu Studio as a sliced file";
        }
        if (p.suggestion() != null) {
            return "Named like the %s slice of %s - open the row to join it".formatted(
                    BambuConst.PrinterModel.familyLabel(p.suggestion().family()), p.suggestion().partTitle());
        }
        if (p.failed() >= 2 && p.failPct() >= 20) {
            return "Fails often: %d of %d prints".formatted(p.failed(), p.finished() + p.failed());
        }
        return null;
    }

    /** The printer types the farm has printers of, in the order of the family table. */
    private List<String> farmFamilies() {
        final Set<String> have = new HashSet<>();
        printers.getPrintersDetail().forEach(d -> have.add(d.printer().getModel().gcodeFamily()));
        return BambuConst.PrinterModel.FAMILIES.stream().map(BambuConst.PrinterModel.Family::key).filter(have::contains).toList();
    }

    private boolean matches(final Part p, final String needle) {
        if (needle.isEmpty()) {
            return true;
        }
        final StringBuilder hay = new StringBuilder(p.title()).append(' ').append(p.project()).append(' ');
        p.slices().forEach((f, s) -> hay.append(s.path()).append(' ').append(BambuConst.PrinterModel.familyLabel(f)).append(' '));
        hay.append(fileInfo.details(p.mainPath()).material()).append(' ');
        p.uses().forEach(u -> hay.append(u.market()).append(' ').append(u.title()).append(' ').append(u.variation()).append(' '));
        return hay.toString().toLowerCase(Locale.ENGLISH).contains(needle);
    }

    private void render() {
        // Keep what is typed in "Save into project": several files dropped together must all land in it, and a
        // project that has no file yet is not in the list the library reports.
        final String chosenProject = uploadProject.getValue();
        final List<String> projectItems = new ArrayList<>(library.projects());
        if (chosenProject != null && !chosenProject.isBlank() && !projectItems.contains(chosenProject)) {
            projectItems.add(chosenProject);
        }
        uploadProject.setItems(projectItems);
        uploadProject.setValue(chosenProject);
        final List<Part> all = library.parts();
        final List<LibraryService.Loose> loose = library.loose();
        final String needle = search.getValue() == null ? "" : search.getValue().strip().toLowerCase(Locale.ENGLISH);
        final int mode = Math.max(0, FILTERS.indexOf(filter.getValue()));

        final List<String> farm = farmFamilies();
        final long everywhere = all.stream().filter(p -> p.slices().keySet().containsAll(farm)).count();
        final long unmapped = all.stream().filter(p -> !p.mapped()).count();
        summary.setText("%d part%s · %d print on every printer · %d not mapped".formatted(all.size(), all.size() == 1 ? "" : "s",
                everywhere, unmapped));

        groupOf = library.groups(all);
        // Group, then project inside the group (loose parts first), then name.
        final List<Part> ordered = new ArrayList<>(all);
        ordered.sort(java.util.Comparator
                .comparing((Part p) -> LibraryService.OTHER_GROUP.equals(groupOf.get(p.id())) ? 1 : 0)
                .thenComparing(p -> groupOf.getOrDefault(p.id(), ""), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Part::project, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Part::title, String.CASE_INSENSITIVE_ORDER));

        list.removeAll();
        String project = null;
        String group = null;
        Div body = null;
        int shown = 0;
        for (final Part p : ordered) {
            final boolean keep = switch (mode) {
                case 1 -> !p.mapped();
                case 2 -> !p.slices().keySet().containsAll(farm);
                case 3 -> needsAttention(p);
                default -> true;
            };
            if (!keep || !matches(p, needle)) {
                continue;
            }
            final String g = groupOf.getOrDefault(p.id(), LibraryService.OTHER_GROUP);
            if (!g.equals(group)) {
                group = g;
                project = null;
                final long inGroup = ordered.stream().filter(o -> g.equals(groupOf.get(o.id()))).count();
                // Each group's rows live in their own box, so folding a group is one show/hide - not a rebuild.
                body = new Div();
                body.getStyle().set("display", "flex").set("flex-direction", "column").set("gap", "6px");
                body.setVisible(!folded.contains(g));
                final Component groupHead = groupHeading(g, inGroup, body);
                // Drop a part on a group's name: it leaves its project (if it was in one) and joins the group.
                dropTarget(groupHead, dropped -> dropOnGroup(dropped, g));
                list.add(groupHead, body);
            }
            shown++;
            if (!p.project().equals(project)) {
                project = p.project();
                if (!project.isBlank()) {
                    final Component h = heading(project);
                    h.getElement().getStyle().set("margin-left", "var(--lumo-space-m)");
                    // Drop a part on a project's name to move it into that project.
                    final String intoProject = project;
                    dropTarget(h, dropped -> moveTo(dropped, intoProject));
                    body.add(h);
                }
            }
            final Component row = row(p);
            // One step in under the group, two under a project inside it.
            row.getElement().getStyle().set("margin-left", p.project().isBlank() ? "var(--lumo-space-m)" : "var(--lumo-space-xl)");
            body.add(row);
        }
        if (shown == 0) {
            final Span none = new Span(all.isEmpty() ? "The library is empty. Open Upload sliced files above to start."
                    : "No files match.");
            none.getStyle().setColor(DIM);
            list.add(none);
        }
        if (!loose.isEmpty() && (mode == 0 || mode == 3) && needle.isEmpty()) {
            list.add(heading("Mapped, but not in the library"));
            loose.forEach(l -> list.add(looseRow(l)));
        }
    }

    /** A group's name, how much is in it, and a click to fold it away. */
    private Component groupHeading(final String group, final long parts, final Div body) {
        final Span name = new Span((folded.contains(group) ? "▸ " : "▾ ") + group);
        name.getStyle().set("font-size", "var(--lumo-font-size-l)").set("font-weight", "600");
        final Span count = new Span("%d part%s".formatted(parts, parts == 1 ? "" : "s"));
        count.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        final Div head = new Div(name, count);
        head.getStyle().set("display", "flex").set("align-items", "baseline").set("gap", "10px").set("cursor", "pointer")
                .set("margin-top", "var(--lumo-space-m)").set("padding-bottom", "2px")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        head.addClickListener(e -> {
            if (!folded.remove(group)) {
                folded.add(group);
            }
            body.setVisible(!folded.contains(group));
            name.setText((folded.contains(group) ? "▸ " : "▾ ") + group);
        });
        return head;
    }

    private static Component heading(final String text) {
        final Span head = new Span(text);
        head.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-xs)").set("text-transform", "uppercase")
                .set("letter-spacing", "0.09em").set("font-weight", "600").set("margin-top", "var(--lumo-space-s)");
        return head;
    }

    private static Span badge(final String text, final String color, final boolean dashed) {
        final Span b = new Span(text);
        b.getStyle().setColor(color).set("border", "1px %s currentColor".formatted(dashed ? "dashed" : "solid"))
                .set("border-radius", "4px").set("padding", "0 6px").set("font-size", "var(--lumo-font-size-xs)")
                .set("font-weight", "700").set("margin-right", "6px");
        return b;
    }

    private static String duration(final long seconds) {
        return seconds <= 0 ? "" : "%dh %02dm".formatted(seconds / 3600, seconds % 3600 / 60);
    }

    /**
     * Which printer types can print the part: a badge per slice (with "×2" when one print makes two), then the
     * types the farm has that the part has no slice for, dashed. Under them, the main slice's material, weight
     * and time.
     */
    private Component slices(final Part p, final List<String> farm) {
        final Div box = new Div();
        box.getStyle().set("min-width", "0").set("font-size", "var(--lumo-font-size-s)");
        final Div badges = new Div();
        badges.getStyle().set("display", "flex").set("flex-wrap", "wrap").set("gap", "4px");
        p.slices().forEach((family, s) -> {
            final LibraryFileInfo.Info info = fileInfo.of(s.path());
            final boolean wrong = !info.family().isEmpty() && !info.family().equals(family);
            final Span b = badge(BambuConst.PrinterModel.familyLabel(family) + (s.makes() > 1 ? " ×" + s.makes() : ""),
                    wrong ? WARN : "var(--lumo-success-text-color)", false);
            b.getElement().setAttribute("title", "%s · plate %d%s%s".formatted(s.path(), s.plate(),
                    s.makes() > 1 ? " · one print makes " + s.makes() : "", wrong ? " · sliced for " + info.badge() : ""));
            badges.add(b);
        });
        farm.stream().filter(f -> !p.slices().containsKey(f)).forEach(f -> {
            final Span b = badge(BambuConst.PrinterModel.familyLabel(f), DIM, true);
            b.getElement().setAttribute("title", "No %s slice - those printers skip this part".formatted(BambuConst.PrinterModel.familyLabel(f)));
            b.getStyle().set("text-decoration", "line-through");
            badges.add(b);
        });
        box.add(badges);
        final LibraryFileInfo.Details d = fileInfo.details(p.mainPath());
        final List<String> facts = new ArrayList<>();
        if (!d.sliced()) {
            facts.add("not sliced");
        }
        if (!d.material().isBlank()) {
            facts.add(d.material());
        }
        if (d.grams() > 0) {
            facts.add("%.0f g".formatted(d.grams()));
        }
        if (d.seconds() > 0) {
            facts.add(duration(d.seconds()));
        }
        final Span line = new Span(String.join(" · ", facts));
        line.getStyle().setColor(d.sliced() ? DIM : WARN);
        box.add(new Div(line));
        return box;
    }

    private Component thumbnail(final String path) {
        final Image img = new Image();
        img.setAlt("");
        img.getStyle().set("width", "56px").set("height", "56px").set("object-fit", "contain").set("border-radius", "6px")
                .set("background", "var(--lumo-contrast-10pct)");
        if (path != null) {
            // Read from the file only when the browser asks for the picture, not for every row on every render.
            img.setSrc(thumbnails.computeIfAbsent(path + "|" + fileInfo.details(path).modifiedMillis(),
                    k -> Pictures.of("plate.png", () -> fileInfo.thumbnail(path))));
        }
        return img;
    }

    private Component row(final Part p) {
        final Div card = new Div();
        card.getStyle().set("background", "var(--lumo-contrast-5pct)").set("border-radius", "10px")
                .set("padding", "10px 12px").set("min-width", "0");
        if (needsAttention(p)) {
            card.getStyle().set("box-shadow", "inset 3px 0 0 " + WARN);
        }

        final LibraryFileInfo.Details d = fileInfo.details(p.mainPath());
        final Span title = new Span(p.title());
        title.getStyle().set("font-weight", "600").set("overflow-wrap", "anywhere");
        final Span sub = new Span(d.sliced()
                ? "%d object%s%s".formatted(d.objects(), d.objects() == 1 ? "" : "s", d.plates() > 1 ? " · plate %d of %d".formatted(
                        p.slices().get(p.primary()).plate(), d.plates()) : "")
                : "not sliced");
        sub.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        final Div name = new Div(new Div(title), new Div(sub));
        name.getStyle().set("min-width", "0");
        final String attention = attentionReason(p);
        if (attention != null) {
            final Span why = new Span(attention);
            why.getStyle().setColor(WARN).set("font-size", "var(--lumo-font-size-xs)");
            name.add(new Div(why));
        }

        final Div use = new Div();
        use.getStyle().set("text-align", "right").set("font-size", "var(--lumo-font-size-s)").setColor(DIM);
        final Span listings = new Span(p.mapped()
                ? "%d listing%s".formatted(p.uses().size(), p.uses().size() == 1 ? "" : "s") : "not mapped");
        if (!p.mapped()) {
            listings.getStyle().setColor(WARN);
        }
        final int ran = p.finished() + p.failed();
        final Span record = new Span(ran == 0 ? "never printed" : "%d print%s · %d%% failed".formatted(ran, ran == 1 ? "" : "s", p.failPct()));
        if (p.failed() >= 2 && p.failPct() >= 20) {
            record.getStyle().setColor("var(--lumo-error-text-color)");
        }
        use.add(new Div(listings), new Div(record));

        final Div head = new Div(thumbnail(p.mainPath()), name, slices(p, farmFamilies()), use);
        head.addClassName("part-head");
        head.getStyle().set("display", "grid").set("grid-template-columns", ROW).set("gap", "6px 14px")
                .set("align-items", "center").set("cursor", "pointer");
        // Opening a row fills in just that row. Rebuilding the whole list for it - reading every file's
        // details and redrawing forty rows - is what made every click feel like a page reload.
        // Drag the row by its top line onto a project or group name. Mouse only: browsers do not send drag
        // events for touch, so on a phone the Project and Group boxes in the opened row do the same job.
        final com.vaadin.flow.component.dnd.DragSource<Div> drag = com.vaadin.flow.component.dnd.DragSource.create(head);
        drag.setDragData(p);
        final Div detailSlot = new Div();
        head.addClickListener(e -> {
            if (open.remove(p.id())) {
                detailSlot.removeAll();
            } else {
                open.add(p.id());
                detailSlot.add(detail(p));
            }
            // Also when it folds an opened row: the panel shows the part clicked last, whichever way the row went
            printPanel.pick(p.mainPath());
        });
        card.add(head, detailSlot);
        if (open.contains(p.id())) {
            detailSlot.add(detail(p));
        }
        return card;
    }

    // -------------------------------------------------------------------------
    // an opened row
    // -------------------------------------------------------------------------
    private static Div block(final String heading) {
        final Div block = new Div();
        block.getStyle().set("min-width", "0").set("font-size", "var(--lumo-font-size-s)");
        final Span h = new Span(heading);
        h.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-xs)").set("text-transform", "uppercase")
                .set("letter-spacing", "0.09em").set("font-weight", "600");
        block.add(new Div(h));
        return block;
    }

    private static Div pair(final String left, final String right) {
        final Span l = new Span(left);
        l.getStyle().set("min-width", "0").set("overflow-wrap", "anywhere");
        final Span r = new Span(right);
        r.getStyle().setColor(DIM).set("white-space", "nowrap");
        final Div row = new Div(l, r);
        row.getStyle().set("display", "flex").set("justify-content", "space-between").set("gap", "10px").set("padding", "2px 0");
        return row;
    }

    private String fileFacts(final String path) {
        final LibraryFileInfo.Details d = fileInfo.details(path);
        return d.bytes() == 0 ? "missing" : "%s · %.1f MB".formatted(
                DAY.format(Instant.ofEpochMilli(d.modifiedMillis()).atZone(ZoneId.systemDefault())), d.bytes() / 1_000_000.0);
    }

    private Component detail(final Part p) {
        final Div uses = block("Used by");
        if (p.uses().isEmpty()) {
            uses.add(pair("No listing maps to this part", ""));
        }
        p.uses().stream().limit(8).forEach(u -> uses.add(pair(
                "%s · %s%s".formatted(u.market(), u.title(), u.variation().isBlank() ? "" : " (" + u.variation() + ")"),
                "%d per unit".formatted(u.piecesPerUnit()))));
        if (p.uses().size() > 8) {
            uses.add(pair("and %d more".formatted(p.uses().size() - 8), ""));
        }

        final Div record = block("Printing record");
        record.add(pair("Finished", String.valueOf(p.finished())), pair("Failed", String.valueOf(p.failed())));
        if (p.lastPrinted() != null) {
            record.add(pair("Last printed", "%s · %s".formatted(DAY.format(p.lastPrinted()), p.lastPrinter())));
        }

        final Div blocks = new Div(uses, record);
        blocks.getStyle().set("display", "grid").set("grid-template-columns", "repeat(auto-fit, minmax(min(100%, 260px), 1fr))")
                .set("gap", "14px");

        final Div detail = new Div(sliceTable(p), blocks, actions(p));
        detail.getStyle().set("border-top", "1px solid var(--lumo-contrast-10pct)").set("margin-top", "10px")
                .set("padding-top", "10px").set("display", "flex").set("flex-direction", "column").set("gap", "12px");
        return detail;
    }

    /**
     * One line per printer type: the part's slice for it (file, plate, pieces per print, replace / restore / take
     * off), or - for a type the farm has - that it has none, with a way to add one. Other types can be added
     * below; that is where a new printer's slices go before the printer itself arrives.
     */
    private Component sliceTable(final Part p) {
        final Div box = block("Slices, one per printer type");
        final Div table = new Div();
        table.getStyle().set("border", "1px solid var(--lumo-contrast-10pct)").set("border-radius", "8px").set("overflow", "hidden");
        final List<String> farm = farmFamilies();
        final List<String> shown = new ArrayList<>(p.slices().keySet());
        farm.stream().filter(f -> !shown.contains(f)).forEach(shown::add);
        for (final String family : shown) {
            table.add(sliceLine(p, family, p.slices().get(family)));
        }
        final List<BambuConst.PrinterModel.Family> others = BambuConst.PrinterModel.FAMILIES.stream()
                .filter(f -> !shown.contains(f.key())).toList();
        if (!others.isEmpty()) {
            final Select<BambuConst.PrinterModel.Family> add = new Select<>();
            add.setItems(others);
            add.setItemLabelGenerator(f -> f.label());
            add.setPlaceholder("Add a slice for another printer type…");
            add.setWidth("340px");
            add.addValueChangeListener(e -> {
                if (e.getValue() != null) {
                    addSlice(p, e.getValue().key());
                }
            });
            final Div foot = new Div(add);
            foot.getStyle().set("padding", "6px 10px");
            table.add(foot);
        }
        box.add(table);
        return box;
    }

    private Component sliceLine(final Part p, final String family, final com.tfyre.bambu.printer.PartCatalog.Slice s) {
        final Div line = new Div();
        line.getStyle().set("display", "flex").set("flex-wrap", "wrap").set("align-items", "center").set("gap", "6px 12px")
                .set("padding", "6px 10px").set("border-bottom", "1px solid var(--lumo-contrast-10pct)");
        final Span label = badge(BambuConst.PrinterModel.familyLabel(family), s == null ? DIM : "var(--lumo-success-text-color)", s == null);
        label.getStyle().set("min-width", "64px").set("text-align", "center");
        line.add(label);
        if (s == null) {
            final Span none = new Span("No slice · %s printers skip this part".formatted(BambuConst.PrinterModel.familyLabel(family)));
            none.getStyle().setColor(DIM).set("flex", "1 1 240px");
            final Button add = new Button("Add slice", new Icon(VaadinIcon.PLUS), e -> addSlice(p, family));
            add.addThemeVariants(ButtonVariant.LUMO_SMALL);
            line.add(none, add);
            return line;
        }
        final LibraryFileInfo.Details d = fileInfo.details(s.path());
        final LibraryFileInfo.Info info = fileInfo.of(s.path());
        final List<String> facts = new ArrayList<>();
        facts.add("plate " + s.plate());
        if (!info.family().isEmpty() && !info.family().equals(family)) {
            facts.add("sliced for " + info.badge() + "!");
        }
        if (d.grams() > 0) {
            facts.add("%.0f g".formatted(d.grams()));
        }
        if (d.seconds() > 0) {
            facts.add(duration(d.seconds()));
        }
        facts.add(fileFacts(s.path()));
        final Span file = new Span(s.path());
        file.getStyle().set("overflow-wrap", "anywhere");
        final Span fx = new Span(String.join(" · ", facts));
        fx.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-xs)");
        final Div text = new Div(new Div(file), new Div(fx));
        text.getStyle().set("flex", "1 1 260px").set("min-width", "0");
        line.add(text);
        if (!family.equals(p.primary())) {
            // A fact about the slice, so it is set here once for every listing that uses the part.
            final com.vaadin.flow.component.textfield.IntegerField makes = new com.vaadin.flow.component.textfield.IntegerField();
            makes.setValue(s.makes());
            makes.setMin(1);
            makes.setMax(12);
            makes.setStepButtonsVisible(true);
            makes.setWidth("150px");
            makes.setPrefixComponent(new Span("makes"));
            makes.setTooltipText("Pieces one print of this slice makes - 2 for a plate that holds a pair. The printer then "
                    + "takes that many from an order in one print, and only when that many are waiting.");
            makes.addValueChangeListener(e -> {
                if (e.isFromClient() && e.getValue() != null && e.getValue() != s.makes()) {
                    report(library.setMakes(p.key(), family, e.getValue()));
                    render();
                }
            });
            line.add(makes);
        }
        final Button replace = new Button("Replace", e -> uploadTo(s.path(), "Replace the %s slice of %s"
                .formatted(BambuConst.PrinterModel.familyLabel(family), p.title())));
        replace.addThemeVariants(ButtonVariant.LUMO_SMALL);
        line.add(replace);
        if (library.hasPrevious(s.path())) {
            final Button restore = new Button("Restore previous", e -> {
                report(library.restorePrevious(s.path()));
                render();
            });
            restore.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
            line.add(restore);
        }
        if (!family.equals(p.primary())) {
            final Button off = new Button(new Icon(VaadinIcon.CLOSE_SMALL), e -> {
                report(library.detachSlice(p.key(), family));
                render();
            });
            off.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
            off.setTooltipText("Take this slice off the part. The file stays in the library.");
            line.add(off);
        }
        return line;
    }

    /**
     * A slice for {@code family}: a file already in the library that was sliced for it and is not in use, or an
     * upload saved as {@code <Name>_<TYPE>.gcode.3mf} beside the main file, which joins the part by its name.
     */
    private void addSlice(final Part p, final String family) {
        final String label = BambuConst.PrinterModel.familyLabel(family);
        final Dialog dialog = new Dialog();
        dialog.setHeaderTitle("%s slice of %s".formatted(label, p.title()));
        final List<Part> candidates = library.parts().stream()
                .filter(o -> !o.key().equals(p.key()) && o.slices().size() == 1 && !o.mapped() && o.primary().equals(family))
                .toList();
        final VerticalLayout body = new VerticalLayout();
        body.setPadding(false);
        if (!candidates.isEmpty()) {
            final ComboBox<Part> pick = new ComboBox<>("A file already in the library");
            pick.setItems(candidates);
            pick.setItemLabelGenerator(o -> o.mainPath());
            pick.setWidthFull();
            final Button use = new Button("Use it", e -> {
                if (pick.getValue() != null) {
                    report(library.attachSlice(p.key(), family, pick.getValue().mainPath()));
                    dialog.close();
                    render();
                }
            });
            use.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            final HorizontalLayout row = new HorizontalLayout(pick, use);
            row.setAlignItems(FlexComponent.Alignment.END);
            row.setWidthFull();
            body.add(row, new Span("or upload one:"));
        }
        final String folder = p.mainPath().contains("/") ? p.mainPath().substring(0, p.mainPath().lastIndexOf('/') + 1) : "";
        final String base = LibraryFileInfo.stem(p.mainPath());
        final String target = folder + base + "_" + family.toUpperCase(Locale.ROOT) + ".gcode.3mf";
        final MultiFileBuffer buffer = new MultiFileBuffer();
        final Upload upload = new Upload(buffer);
        upload.setAcceptedFileTypes(BambuConst.FILE_3MF);
        upload.setMaxFiles(1);
        upload.setMaxFileSize((int) maxBodySize.asLongValue());
        upload.addFileRejectedListener(e -> showError(e.getErrorMessage()));
        upload.addSucceededListener(e -> {
            final LibraryService.Result saved = library.save(target, buffer.getFileData(e.getFileName()).getFile().toPath());
            if (saved.ok() && library.parts().stream().noneMatch(o -> o.key().equals(p.key()) && o.slices().containsKey(family))) {
                report(library.attachSlice(p.key(), family, target));
            } else {
                report(saved);
            }
            dialog.close();
            render();
        });
        final Span note = new Span("Slice it for the %s in Bambu Studio and export it sliced. It is saved as %s.".formatted(label, target));
        note.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        body.add(note, upload);
        dialog.add(body);
        dialog.getFooter().add(new Button("Cancel", e -> dialog.close()));
        dialog.open();
    }

    private Component actions(final Part p) {
        final HorizontalLayout actions = new HorizontalLayout();
        actions.getStyle().set("flex-wrap", "wrap");
        final Button batch = new Button("Print", new Icon(VaadinIcon.PRINT), e -> getUI().ifPresent(ui ->
                ui.navigate("batchprint", com.vaadin.flow.router.QueryParameters.of("file", p.mainPath()))));
        batch.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        batch.addClassName("print-open");
        actions.add(batch);
        if (p.suggestion() != null) {
            final LibraryService.Suggestion s = p.suggestion();
            final Button join = new Button("Make it the %s slice of %s".formatted(BambuConst.PrinterModel.familyLabel(s.family()), s.partTitle()),
                    new Icon(VaadinIcon.LINK), e -> {
                        report(library.attachSlice(s.partKey(), s.family(), p.mainPath()));
                        render();
                    });
            join.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
            actions.add(join);
        }
        final TextField name = new TextField("Name");
        name.setValue(p.title());
        name.setWidth("230px");
        name.setValueChangeMode(ValueChangeMode.ON_CHANGE);
        name.addValueChangeListener(e -> {
            if (e.isFromClient() && e.getValue() != null && !e.getValue().isBlank() && !e.getValue().equals(p.title())) {
                report(library.rename(p.key(), e.getValue()));
                render();
            }
        });
        actions.add(name);
        // Which project the part lives in. Moving re-points the mappings and the stock, so it is safe to do here
        // (unlike moving the file in Explorer, or Batch Print's own "move", which leave the mappings behind).
        final ComboBox<String> projectBox = new ComboBox<>("Project");
        final List<String> projectNames = new ArrayList<>(library.projects());
        if (!p.project().isBlank() && !projectNames.contains(p.project())) {
            projectNames.add(p.project());
        }
        projectBox.setItems(projectNames);
        projectBox.setValue(p.project().isBlank() ? null : p.project());
        projectBox.setPlaceholder("None (library root)");
        projectBox.setClearButtonVisible(true);
        projectBox.setAllowCustomValue(true);
        projectBox.setWidth("230px");
        projectBox.setHelperText("Pick one, or type a new name");
        projectBox.addCustomValueSetListener(e -> moveTo(p, sanitize(e.getDetail())));
        projectBox.addValueChangeListener(e -> {
            if (e.isFromClient()) {
                moveTo(p, e.getValue() == null ? "" : e.getValue());
            }
        });
        actions.add(projectBox);
        // The level above projects. For a part inside a project this moves the whole project.
        final ComboBox<String> groupBox = new ComboBox<>("Group");
        final List<String> groupNames = new ArrayList<>(new java.util.TreeSet<>(groupOf.values()));
        groupNames.remove(LibraryService.OTHER_GROUP);
        groupBox.setItems(groupNames);
        final String current = groupOf.getOrDefault(p.id(), LibraryService.OTHER_GROUP);
        groupBox.setValue(groupNames.contains(current) ? current : null);
        groupBox.setPlaceholder("Automatic");
        groupBox.setClearButtonVisible(true);
        groupBox.setAllowCustomValue(true);
        groupBox.setWidth("200px");
        groupBox.setHelperText(p.project().isBlank() ? "Pick one, or type a new name" : "Applies to the whole project");
        groupBox.addCustomValueSetListener(e -> {
            library.setGroup(p, sanitize(e.getDetail()));
            render();
        });
        groupBox.addValueChangeListener(e -> {
            if (e.isFromClient()) {
                library.setGroup(p, e.getValue());
                render();
            }
        });
        actions.add(groupBox);
        if (!p.mapped()) {
            final Button delete = new Button("Delete part", new Icon(VaadinIcon.TRASH),
                    e -> YesNoCancelDialog.show("Delete %s and its %d file%s from the library?\n\nCopies are kept with the previous versions."
                            .formatted(p.title(), p.slices().size(), p.slices().size() == 1 ? "" : "s"), ync -> {
                                if (ync.isConfirmed()) {
                                    final List<String> problems = new ArrayList<>();
                                    p.slices().values().stream().map(com.tfyre.bambu.printer.PartCatalog.Slice::path).distinct()
                                            .forEach(f -> {
                                                final LibraryService.Result r = library.delete(f);
                                                if (!r.ok()) {
                                                    problems.add(r.message());
                                                }
                                            });
                                    if (problems.isEmpty()) {
                                        showNotification("Deleted " + p.title(), java.time.Duration.ofSeconds(6));
                                    } else {
                                        showError(String.join("; ", problems));
                                    }
                                    render();
                                }
                            }));
            delete.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
            delete.setTooltipText("Only a part no listing uses can be deleted");
            actions.add(delete);
        }
        actions.setAlignItems(FlexComponent.Alignment.END);
        return actions;
    }

    /**
     * Makes {@code target} somewhere a dragged part can be dropped, and outlines it while one is held over it
     * (inline, so no stylesheet change is needed).
     */
    private void dropTarget(final Component target, final java.util.function.Consumer<Part> onDrop) {
        final com.vaadin.flow.component.dnd.DropTarget<Component> drop = com.vaadin.flow.component.dnd.DropTarget.create(target);
        drop.addDropListener(e -> e.getDragData().filter(Part.class::isInstance).map(Part.class::cast).ifPresent(onDrop));
        target.getElement().executeJs("""
                const el = this;
                const on = () => { el.style.outline = '2px dashed var(--lumo-primary-color)'; el.style.outlineOffset = '3px'; };
                const off = () => { el.style.outline = ''; };
                el.addEventListener('dragenter', on);
                el.addEventListener('dragover', on);
                el.addEventListener('dragleave', off);
                el.addEventListener('drop', off);""");
    }

    /** A part dropped on a group's name: out of its project if it is in one, then filed under that group. */
    private void dropOnGroup(final Part p, final String group) {
        final String label = LibraryService.OTHER_GROUP.equals(group) ? "" : group;
        if (p.project().isBlank()) {
            library.setGroup(p, label);
            render();
            return;
        }
        final List<String> problems = new ArrayList<>();
        for (final String path : p.slices().values().stream().map(com.tfyre.bambu.printer.PartCatalog.Slice::path).distinct().toList()) {
            final LibraryService.Result r = library.move(path, "");
            if (!r.ok()) {
                problems.add(r.message());
            }
        }
        if (problems.isEmpty()) {
            // Its path is now just the file name; that is what the group is filed under.
            final String id = p.id();
            library.setFileGroup(id.substring(id.lastIndexOf('/') + 1), label);
            showNotification("%s moved out of %s%s".formatted(p.title(), p.project(), label.isBlank() ? "" : " into " + label));
        } else {
            showError(String.join("; ", problems));
        }
        open.clear();
        render();
    }

    /** Moves the part - its P1 file and its H2D file together - into {@code project} (blank = the library root). */
    private void moveTo(final Part p, final String project) {
        if (project.equals(p.project())) {
            return;
        }
        final List<String> problems = new ArrayList<>();
        String done = null;
        for (final String path : p.slices().values().stream().map(com.tfyre.bambu.printer.PartCatalog.Slice::path).distinct().toList()) {
            final LibraryService.Result r = library.move(path, project);
            if (r.ok()) {
                done = r.message();
            } else {
                problems.add(r.message());
            }
        }
        open.clear();
        if (!problems.isEmpty()) {
            showError(String.join("; ", problems));
        } else if (done != null) {
            showNotification(done, java.time.Duration.ofSeconds(6));
        }
        render();
    }

    /** One file, saved at exactly {@code targetPath} whatever it is called on the computer it comes from. */
    private void uploadTo(final String targetPath, final String title) {
        final Dialog dialog = new Dialog();
        dialog.setHeaderTitle(title);
        final MultiFileBuffer buffer = new MultiFileBuffer();
        final Upload upload = new Upload(buffer);
        upload.setAcceptedFileTypes(BambuConst.FILE_3MF);
        upload.setMaxFiles(1);
        upload.setMaxFileSize((int) maxBodySize.asLongValue());
        upload.addFileRejectedListener(e -> showError(e.getErrorMessage()));
        upload.addSucceededListener(e -> {
            report(library.save(targetPath, buffer.getFileData(e.getFileName()).getFile().toPath()));
            dialog.close();
            render();
        });
        final Span note = new Span("Saved as %s. If a file is there already it is kept as the previous version.".formatted(targetPath));
        note.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        final VerticalLayout body = new VerticalLayout(note, upload);
        body.setPadding(false);
        dialog.add(body);
        dialog.getFooter().add(new Button("Cancel", e -> dialog.close()));
        dialog.open();
    }

    private Component looseRow(final LibraryService.Loose l) {
        final Div card = new Div();
        card.getStyle().set("background", "var(--lumo-contrast-5pct)").set("border-radius", "10px").set("padding", "10px 12px")
                .set("box-shadow", "inset 3px 0 0 " + (l.sdCard() ? WARN : BAD)).set("display", "flex")
                .set("flex-wrap", "wrap").set("gap", "8px 14px").set("align-items", "center");
        final Span path = new Span(l.path());
        path.getStyle().set("font-weight", "600").set("overflow-wrap", "anywhere");
        final Span why = new Span(l.sdCard()
                ? "On the printers' SD cards only - the app cannot read it, so there is nothing to show or check"
                : "Not in the library - an order for it would fail to queue");
        why.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        final Span who = new Span("%d listing%s: %s".formatted(l.uses().size(), l.uses().size() == 1 ? "" : "s",
                l.uses().get(0).market() + " · " + l.uses().get(0).title()));
        who.getStyle().setColor(DIM).set("font-size", "var(--lumo-font-size-s)");
        final Div text = new Div(new Div(l.sdCard() ? badge("SD card", WARN, false) : badge("Missing", BAD, false), path),
                new Div(why), new Div(who));
        text.getStyle().set("flex", "1 1 320px").set("min-width", "0");
        card.add(text);
        if (!l.sdCard()) {
            card.add(new Button("Upload it", e -> uploadTo(l.path(), "Upload " + l.path())));
        }
        return card;
    }
}
