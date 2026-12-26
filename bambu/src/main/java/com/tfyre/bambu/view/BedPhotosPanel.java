package com.tfyre.bambu.view;

import com.tfyre.bambu.printer.BambuConst;
import com.tfyre.bambu.printer.BambuPrinter;
import com.tfyre.bambu.printer.BambuPrinters;
import com.tfyre.bambu.printer.BedDiffService;
import com.tfyre.bambu.printer.BedPhotoBank;
import com.tfyre.bambu.printer.BedReferenceService;
import com.tfyre.bambu.printer.PrintAiService;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Image;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * AI checks, Bed photos tab: one card per printer with everything about its bed check on it - the live camera with the
 * compared region drawn on it, the last reading and what it means, the empty-bed photo, and the photos kept per bed
 * height. It used to be a table, a folded list, five cards with folded pictures and four sliders that said nothing
 * about which picture they applied to.
 */
class BedPhotosPanel extends Div implements NotificationHelper {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MMM d, h:mm a").withZone(ZoneId.systemDefault());
    private static final String[] EDGES = {"left", "top", "right", "bottom"};

    private final BambuPrinters printers;
    private final PrintAiService ai;
    private final BedReferenceService reference;
    private final BedDiffService diff;
    private final BedPhotoBank bank;
    private final Executor executor;

    private final List<Card> cards = new ArrayList<>();
    /** Live pictures on screen, and the id of the frame each shows - swapped by {@link #tick()}. */
    private final Map<String, Image> live = new HashMap<>();
    private final Map<String, String> liveIds = new HashMap<>();

    BedPhotosPanel(final BambuPrinters printers, final PrintAiService ai, final BedReferenceService reference,
            final BedDiffService diff, final BedPhotoBank bank, final Executor executor) {
        this.printers = printers;
        this.ai = ai;
        this.reference = reference;
        this.diff = diff;
        this.bank = bank;
        this.executor = executor;
        addClassName("bed-photos");
        printers.getPrintersDetail().stream().sorted(java.util.Comparator.comparing(BambuPrinters.PrinterDetail::name)).forEach(d -> {
            final Card card = new Card(d);
            cards.add(card);
            add(card);
        });
    }

    /** Puts the newest camera frame in each live picture. Called on the page's refresh timer. */
    void tick() {
        live.forEach((name, img) -> printers.getPrinterDetail(name).flatMap(d -> d.printer().getThumbnail()).ifPresent(t -> {
            final String id = t.thumbnail().getId();
            if (!id.equals(liveIds.put(name, id))) {
                img.setSrc(t.thumbnail());
            }
        }));
    }

    /** "4h ago" / "2 days ago" - an exact timestamp is less useful here than how stale it is. */
    static String age(final Duration age) {
        final long days = age.toDays();
        if (days >= 1) {
            return days == 1 ? "1 day ago" : "%d days ago".formatted(days);
        }
        final long hours = age.toHours();
        if (hours >= 1) {
            return "%dh ago".formatted(hours);
        }
        final long mins = Math.max(0, age.toMinutes());
        return mins <= 1 ? "just now" : "%d min ago".formatted(mins);
    }

    /** What the photos per height changed, in words. */
    static String changed(final List<BedPhotoBank.Trial> trials) {
        if (trials.isEmpty()) {
            return "no checks yet";
        }
        final long starts = trials.stream().filter(BedPhotoBank.Trial::unblocked).count();
        final long odd = trials.stream().filter(BedPhotoBank.Trial::disagreesWithAi).count();
        final String s = starts == 0 ? "no wrong refusals in %d check%s".formatted(trials.size(), trials.size() == 1 ? "" : "s")
                : "kept %d of %d checks from a wrong refusal".formatted(starts, trials.size());
        return odd == 0 ? s : s + " · %d where the AI saw something".formatted(odd);
    }

    private RegionEditor.Region regionOf(final String printer) {
        return RegionEditor.Region.of(diff.getCrop(printer, "left"), diff.getCrop(printer, "top"),
                diff.getCrop(printer, "right"), diff.getCrop(printer, "bottom"));
    }

    private final class Card extends Div {

        private final String name;
        /** "model.p1s", or empty when the printer hasn't said what it is. */
        private final String modelScope;
        private final Span chip = new Span();
        private final Span reading = new Span();
        private final Span meaning = new Span();
        private final Span photoAge = new Span();
        private final Span scopeNote = new Span();
        private final Button inherit = new Button("Use the shared region");
        private final Checkbox shared = new Checkbox();
        private final Button measure = new Button("Measure now", new Icon(VaadinIcon.CROSSHAIRS));
        private final Button clear = new Button("Remove photo", new Icon(VaadinIcon.TRASH));
        private final Div pictures = new Div();
        private final Div heights = new Div();
        private final Span heightNote = new Span();
        private final RegionEditor editor;

        Card(final BambuPrinters.PrinterDetail detail) {
            name = detail.name();
            final BambuConst.PrinterModel model = detail.printer().getModel();
            modelScope = model == BambuConst.PrinterModel.UNKNOWN ? "" : "model." + model.getModel();
            final long sameModel = printers.getPrintersDetail().stream().filter(d -> d.printer().getModel() == model).count();
            addClassName("bed-card");

            final H3 title = new H3(name);
            chip.addClassName("bp-chip");
            final Div head = new Div(title, chip);
            head.addClassName("bed-card-head");

            editor = new RegionEditor(picture(detail), regionOf(name), "Compared region on " + name, this::regionChanged);

            // Where the camera sits is a property of the machine, so by default a region is for every printer of the
            // model. One that has been knocked gets its own.
            shared.setLabel(sameModel > 1 ? "Same region on every %s".formatted(model.getModel().toUpperCase()) : "");
            shared.setValue(!diff.hasCropOverride("printer." + name));
            shared.setVisible(!modelScope.isEmpty() && sameModel > 1);
            shared.addValueChangeListener(e -> {
                if (e.isFromClient()) {
                    if (Boolean.TRUE.equals(e.getValue())) {
                        diff.clearCrop("printer." + name);
                    } else {
                        write("printer." + name, regionOf(name));
                    }
                    refreshAll();
                }
            });
            inherit.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
            inherit.setText("Reset region");
            inherit.setTooltipText("Back to the region every printer starts with");
            inherit.addClickListener(e -> {
                diff.clearCrop("printer." + name);
                if (!modelScope.isEmpty()) {
                    diff.clearCrop(modelScope);
                }
                refreshAll();
            });
            scopeNote.addClassName("bp-mut");
            final Div regionRow = new Div(scopeNote, shared, inherit);
            regionRow.addClassName("bed-card-row");

            reading.addClassName("bed-card-big");
            meaning.addClassName("bed-card-sub");
            final Div result = new Div(reading, meaning);
            result.addClassName("bed-card-reading");

            final Div buttons = new Div(saveButton(), measureButton(), noiseButton(), clearButton());
            buttons.addClassName("bed-card-row");

            pictures.addClassName("bed-card-pics");
            heights.addClassName("bed-card-heights");
            heightNote.addClassName("bp-mut");
            final Div heightHead = new Div(new Span("Empty bed at other heights"), heightNote);
            heightHead.addClassName("bed-card-row");
            heightHead.getElement().setAttribute("title", "The bed parks at a different height after each print, so one photo stops "
                    + "matching. These are kept when you press Bed cleared and the AI agrees. A bed that matches one counts as empty "
                    + "if the AI says so too. The switch and the limit are on the Safety tab.");
            add(head, editor, regionRow, result, buttons, pictures, heightHead, heights);
            refresh();
            drawHeights();
        }

        /** The same picture the Overview shows: the stream where there is one, else the newest camera frame. */
        private Component picture(final BambuPrinters.PrinterDetail detail) {
            final BambuPrinter p = detail.printer();
            final Optional<String> stream = p.getIFrame();
            if (stream.isPresent()) {
                // Stretched like the photos: with bars at the sides the region would sit beside where it is drawn
                final LivePlayer player = new LivePlayer(stream.get(), false, LivePlayer.Fit.FILL);
                player.getElement().setAttribute("role", "img").setAttribute("aria-label", "Live camera, " + name);
                return player;
            }
            final Optional<BambuPrinter.Thumbnail> thumb = p.getThumbnail();
            if (thumb.isPresent()) {
                final Image img = new Image(thumb.get().thumbnail(), "Live camera, " + name);
                live.put(name, img);
                liveIds.put(name, thumb.get().thumbnail().getId());
                return img;
            }
            final Optional<byte[]> still = diff.getLastFrame(name).or(() -> reference.getReference(name));
            if (still.isPresent()) {
                return image("bed-still-%s.jpg".formatted(name), "Last picture from " + name, still::get);
            }
            final Span none = new Span("no camera picture");
            none.addClassName("bp-mut");
            return none;
        }

        private void regionChanged(final RegionEditor.Region r) {
            write(shared.isVisible() && Boolean.TRUE.equals(shared.getValue()) ? modelScope : "printer." + name, r);
            refreshAll();
            showNotification("%s: region saved - press Measure now to see what it reads".formatted(
                    shared.isVisible() && Boolean.TRUE.equals(shared.getValue()) ? shared.getLabel().replace("Same region on every", "Every") : name));
        }

        private void write(final String scope, final RegionEditor.Region r) {
            final double[] v = {r.left(), r.top(), r.right(), r.bottom()};
            for (int i = 0; i < EDGES.length; i++) {
                diff.setCrop(scope, EDGES[i], v[i]);
            }
        }

        void refresh() {
            final RegionEditor.Region r = regionOf(name);
            editor.setRegion(r);
            final boolean own = diff.hasCropOverride("printer." + name);
            shared.setValue(!own);
            scopeNote.setText("Drag the box over the build plate only.");
            inherit.setVisible(own || !modelScope.isEmpty() && diff.hasCropOverride(modelScope));

            final boolean has = reference.hasReference(name);
            final Optional<Instant> at = reference.referenceCapturedAt(name);
            photoAge.setText(at.map(t -> "Empty-bed photo · " + age(Duration.between(t, Instant.now()))).orElse("Empty-bed photo"));
            measure.setEnabled(has);
            clear.setVisible(has);

            final Optional<BedDiffService.Measurement> m = diff.getLastMeasurement(name);
            final String tone;
            if (m.isPresent()) {
                final BedDiffService.Trust trust = diff.trustOf(m.get());
                tone = switch (trust) {
                    case PROTECTING -> "ok";
                    case CANNOT_TELL -> "warn";
                    case OVER_LIMIT -> "err";
                };
                chip.setText(switch (trust) {
                    case PROTECTING -> "protecting";
                    case CANNOT_TELL -> "can't tell";
                    case OVER_LIMIT -> "over limit";
                });
                reading.setText("%.2f".formatted(m.get().mean()));
                meaning.setText("limit %.1f · %s".formatted(diff.getThreshold(), diff.meaningOf(m.get())));
            } else {
                tone = "mut";
                chip.setText(has ? "not measured" : "no photo");
                reading.setText("—");
                meaning.setText(has ? "No reading since the last restart. Press Measure now."
                        : "Clear the bed, then press Save empty bed to switch this printer's backstop on.");
            }
            chip.setClassName("bp-chip bp-chip-" + tone);
            reading.setClassName("bed-card-big bp-" + tone);
            drawPictures();
        }

        /** Rendered when the browser asks for them, so the page does not wait on the image work. */
        private void drawPictures() {
            pictures.removeAll();
            if (reference.hasReference(name)) {
                pictures.add(captioned(photoAge, image("bed-ref-%s.jpg".formatted(name), "Empty-bed photo of " + name,
                        () -> reference.getReference(name).orElse(new byte[0]))));
            }
            if (diff.getLastFrame(name).isPresent()) {
                pictures.add(captioned(new Span("What the check compares"), image("bed-crop-%s.jpg".formatted(name), "Compared region of " + name,
                        () -> diff.getLastFrame(name).flatMap(f -> diff.renderCrop(name, f)).orElse(new byte[0]))));
                if (reference.hasReference(name)) {
                    pictures.add(captioned(new Span("What differs (red)"), image("bed-diff-%s.jpg".formatted(name), "Differences on " + name,
                            () -> diff.getLastFrame(name).flatMap(f -> reference.getReference(name)
                                    .flatMap(ref -> diff.renderDiff(name, f, ref))).orElse(new byte[0]))));
                }
            }
        }

        private void drawHeights() {
            heights.removeAll();
            final List<BedPhotoBank.Photo> photos = bank.photos(name);
            heightNote.setText("%s%d photo%s · %s".formatted(diff.isPhotoBank() ? "" : "switched off · ", photos.size(),
                    photos.size() == 1 ? "" : "s", changed(bank.trials().stream().filter(t -> t.printer().equals(name)).toList())));
            heights.setVisible(!photos.isEmpty());
            for (final BedPhotoBank.Photo p : photos) {
                final Image img = image(name + "-" + p.id(), "Empty bed, " + WHEN.format(p.at()),
                        () -> bank.image(name, p.id()).orElse(new byte[0]));
                img.getElement().setAttribute("title", WHEN.format(p.at()) + " · " + switch (p.source()) {
                    case "hand" -> "cleared by hand";
                    case "seed" -> "from history";
                    default -> "saved as the empty bed";
                });
                final Button remove = new Button(new Icon(VaadinIcon.CLOSE_SMALL), e -> {
                    bank.remove(name, p.id());
                    drawHeights();
                });
                remove.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_ICON);
                remove.setTooltipText("Remove - if the bed in this one isn't empty");
                remove.setAriaLabel("Remove photo from " + WHEN.format(p.at()));
                heights.add(new Div(img, remove));
            }
        }

        private Button saveButton() {
            final Button b = new Button("Save empty bed", new Icon(VaadinIcon.CAMERA));
            b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_PRIMARY);
            b.setTooltipText("Take a photo now and use it as this printer's empty bed. Make sure the bed IS empty.");
            b.addClickListener(e -> background(b, () -> {
                final Optional<BambuConst.LightMode> prior = ai.illuminateForCheck(name);
                final Optional<byte[]> snap;
                try {
                    snap = ai.getSnapshot(name);
                } finally {
                    ai.restoreLight(name, prior);
                }
                if (snap.isEmpty()) {
                    return () -> showError("%s: no camera picture could be taken".formatted(name));
                }
                reference.saveReference(name, snap.get());
                return () -> {
                    showNotification("%s: empty-bed photo saved".formatted(name));
                    refresh();
                    drawHeights();
                };
            }));
            return b;
        }

        private Button measureButton() {
            measure.addThemeVariants(ButtonVariant.LUMO_SMALL);
            measure.setTooltipText("Compare the bed with its empty-bed photo now, without asking the model");
            measure.addClickListener(e -> background(measure, () -> {
                final Optional<BedDiffService.Measurement> m = ai.measureBedNow(name);
                return () -> {
                    if (m.isEmpty()) {
                        showError("%s: could not measure (no camera picture, or no empty-bed photo)".formatted(name));
                    }
                    refresh();
                };
            }));
            return measure;
        }

        private Button noiseButton() {
            final Button b = new Button("Noise floor", new Icon(VaadinIcon.CHART));
            b.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
            b.setTooltipText("Two live pictures against each other. Whatever it reads is noise, not an object.");
            b.addClickListener(e -> background(b, () -> {
                final Optional<BedDiffService.Measurement> m = ai.measureNoiseFloor(name);
                return () -> m.ifPresentOrElse(v -> showNotification("%s: noise floor %.2f".formatted(name, v.mean())),
                        () -> showError("%s: could not take two pictures".formatted(name)));
            }));
            return b;
        }

        private Button clearButton() {
            clear.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
            clear.addClickListener(e -> com.tfyre.bambu.YesNoCancelDialog.show(
                    "Remove %s's empty-bed photo?\n\nIts pixel backstop is off until you save a new one.".formatted(name), ync -> {
                        if (ync.isConfirmed()) {
                            reference.clearReference(name);
                            refresh();
                        }
                    }));
            return clear;
        }

        /** Runs camera work off the UI thread, with the button greyed out meanwhile. */
        private void background(final Button button, final Supplier<Runnable> work) {
            final Optional<UI> ui = Optional.ofNullable(UI.getCurrent());
            button.setEnabled(false);
            executor.execute(() -> {
                Runnable after;
                try {
                    after = work.get();
                } catch (RuntimeException ex) {
                    after = () -> showError("%s: %s".formatted(name, ex.getMessage()));
                }
                final Runnable then = after;
                ui.ifPresent(u -> u.access(() -> {
                    button.setEnabled(true);
                    then.run();
                }));
            });
        }
    }

    /** A region can be shared, so a change to one card can move the box on others. */
    private void refreshAll() {
        cards.forEach(Card::refresh);
    }

    private static Image image(final String file, final String alt, final Supplier<byte[]> bytes) {
        final Image img = new Image(Pictures.of(file, bytes), alt);
        img.getElement().setAttribute("loading", "lazy");
        return img;
    }

    private static Div captioned(final Span caption, final Image img) {
        caption.addClassName("bp-mut");
        return new Div(img, caption);
    }
}
