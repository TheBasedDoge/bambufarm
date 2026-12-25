package com.tfyre.bambu.view;

import com.tfyre.bambu.printer.AiModelService;
import com.tfyre.bambu.printer.AiModelService.ModelInfo;
import com.tfyre.bambu.printer.AiModelService.Think;
import com.tfyre.bambu.printer.ModelBenchService;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.progressbar.ProgressBar;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;

/**
 * AI settings "Model" tab: which vision model the checks use, and a bench that scores a model on hand-labelled
 * frames before you switch to it.
 */
class AiModelPanel extends Div implements NotificationHelper {

    /** How often the page looks at a running test. */
    private static final Duration LOOK = Duration.ofSeconds(1);

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("MMM d, h:mm a").withZone(ZoneId.systemDefault());

    private final AiModelService models;
    private final ModelBenchService bench;
    private final ExecutorService executor;

    private final Span live = new Span();
    private final ComboBox<ModelInfo> pick = new ComboBox<>("Model");
    private final ComboBox<Think> pickThink = new ComboBox<>("Thinking");
    private final Button useDefault = new Button("Use config default");
    private final ComboBox<ModelInfo> testModel = new ComboBox<>("Model to test");
    private final ComboBox<Think> testThink = new ComboBox<>("Thinking");
    private final Map<String, Checkbox> checks = new LinkedHashMap<>();
    private final Button run = new Button("Run test", new Icon(VaadinIcon.PLAY));
    private final Button stop = new Button("Stop", new Icon(VaadinIcon.STOP));
    private final ProgressBar bar = new ProgressBar();
    private final Span status = new Span();
    private boolean following;
    private final Grid<ModelBenchService.Run> runs = new Grid<>();

    AiModelPanel(final AiModelService models, final ModelBenchService bench, final ExecutorService executor) {
        this.models = models;
        this.bench = bench;
        this.executor = executor;
        setWidthFull();
        add(buildPicker(), buildBench());
        refreshLive();
        loadModels();
    }

    // ---------------------------------------------------------------------------------------------------------

    private Div buildPicker() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");
        section.add(new H4("Model"));
        final Span sub = new Span("The vision model every AI check uses. Thinking AUTO turns it off for models that "
                + "can think - left on they took 11-30 s a frame. Score a model on the test bench below before switching.");
        sub.addClassName("bed-protect-sub");
        live.addClassName("ai-conn-line");

        pick.setItemLabelGenerator(AiModelPanel::label);
        pick.setWidth("340px");
        pickThink.setItems(Think.values());
        pickThink.setValue(models.thinkMode());
        pickThink.setWidth("120px");
        final Button use = new Button("Use for AI checks", new Icon(VaadinIcon.CHECK), e -> choose(
                pick.getValue() == null ? null : pick.getValue().name(), pickThink.getValue()));
        use.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        useDefault.addClickListener(e -> choose(null, Think.AUTO));
        useDefault.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);

        final Div controls = new Div(pick, pickThink, use, useDefault);
        controls.addClassName("model-controls");
        section.add(sub, live, controls);
        return section;
    }

    private void choose(final String model, final Think think) {
        try {
            models.choose(model, think);
            refreshLive();
            showNotification("AI checks now use " + models.model());
        } catch (Exception ex) {
            showError("Could not switch: " + ex.getMessage());
        }
    }

    private void refreshLive() {
        final String thinking = models.think().map(b -> b ? "thinking on" : "thinking off").orElse("thinking not sent");
        live.setText("Live: %s · %s · %s".formatted(models.model(), thinking,
                models.overridden() ? "chosen here" : "from the config file"));
        useDefault.setVisible(models.overridden());
    }

    private void loadModels() {
        final Optional<UI> ui = Optional.ofNullable(UI.getCurrent());
        executor.submit(() -> {
            List<ModelInfo> list;
            String error = null;
            try {
                list = models.installed().stream().filter(ModelInfo::vision).toList();
            } catch (Exception ex) {
                list = List.of();
                error = ex.getMessage();
            }
            final List<ModelInfo> found = list;
            final String why = error;
            ui.ifPresent(u -> u.access(() -> {
                if (why != null) {
                    showError("Could not list Ollama models: " + why);
                }
                pick.setItems(found);
                testModel.setItems(found);
                found.stream().filter(m -> m.name().equals(models.model())).findFirst().ifPresent(m -> {
                    pick.setValue(m);
                    testModel.setValue(m);
                });
            }));
        });
    }

    static String label(final ModelInfo m) {
        final StringBuilder sb = new StringBuilder(m.name());
        if (m.sizeBytes() > 0) {
            sb.append(" · %.1f GB".formatted(m.sizeBytes() / 1e9));
        }
        if (m.thinking()) {
            sb.append(" · thinks");
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------------------------------------------------

    private Div buildBench() {
        final Div section = new Div();
        section.addClassName("ai-settings-section");
        section.add(new H4("Test bench"));
        final List<String> parts = new ArrayList<>();
        bench.counts().forEach((check, n) -> {
            if (n[0] + n[1] > 0) {
                parts.add("%s %d (%d to catch)".formatted(check, n[0] + n[1], n[1]));
            }
        });
        final Span sub = new Span("Hand-labelled frames, asked exactly like the live check (same prompt, crop and parser; "
                + "no pixel backstop). " + (parts.isEmpty() ? "No frames on the bench yet." : String.join(" · ", parts))
                + ". Testing a model other than the live one swaps it onto the GPU: live checks wait while it runs, "
                + "and the gates hold beds rather than guess.");
        sub.addClassName("bed-protect-sub");

        testModel.setItemLabelGenerator(AiModelPanel::label);
        testModel.setWidth("340px");
        testThink.setItems(Think.values());
        testThink.setValue(Think.AUTO);
        testThink.setWidth("120px");
        final Div checkRow = new Div();
        checkRow.addClassName("model-checks");
        bench.counts().forEach((check, n) -> {
            if (n[0] + n[1] > 0) {
                final Checkbox cb = new Checkbox(check, true);
                checks.put(check, cb);
                checkRow.add(cb);
            }
        });
        run.addThemeVariants(ButtonVariant.LUMO_PRIMARY, ButtonVariant.LUMO_SMALL);
        run.addClickListener(e -> startRun());
        stop.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        stop.addClickListener(e -> {
            bench.stop();
            status.setText("Stopping after this frame…");
        });
        final Div controls = new Div(testModel, testThink, run, stop);
        controls.addClassName("model-controls");

        bar.setWidth("340px");
        status.addClassName("bp-mut");
        final Div progress = new Div(bar, status);
        progress.addClassName("model-progress");

        buildRunsGrid();
        section.add(sub, controls, checkRow, progress, runs);
        setRunning(bench.isRunning());
        bench.runningModel().ifPresent(m -> {
            status.setText("A test of %s is running.".formatted(m));
            follow();
        });
        return section;
    }

    private void setRunning(final boolean on) {
        run.setEnabled(!on);
        stop.setVisible(on);
        bar.setVisible(on);
        testModel.setEnabled(!on);
        testThink.setEnabled(!on);
        checks.values().forEach(c -> c.setEnabled(!on));
    }

    private void startRun() {
        final ModelInfo m = testModel.getValue();
        if (m == null) {
            showError("Pick a model to test first.");
            return;
        }
        final Set<String> picked = new LinkedHashSet<>();
        checks.forEach((k, cb) -> {
            if (cb.getValue()) {
                picked.add(k);
            }
        });
        if (picked.isEmpty()) {
            showError("Tick at least one check to test.");
            return;
        }
        final Think think = testThink.getValue();
        if (bench.isRunning()) {
            showError("Another test is already running.");
            follow();
            return;
        }
        setRunning(true);
        bar.setIndeterminate(true);
        status.setText("Loading %s…".formatted(m.name()));
        // The run doesn't belong to this page: it goes on, and is saved, if the page is closed. The page follows it.
        executor.submit(() -> bench.run(m.name(), think, picked));
        follow();
    }

    /** Shows the running test until it ends - one started here, or one already going when the page was opened. */
    private void follow() {
        final UI ui = UI.getCurrent();
        if (ui == null || following) {
            return;
        }
        following = true;
        final Instant from = Instant.now();
        executor.submit(() -> {
            boolean seen = false;
            while (true) {
                try {
                    Thread.sleep(LOOK.toMillis());
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                final boolean on = bench.isRunning();
                seen |= on;
                // Give a run just submitted a moment to begin before taking "not running" for "finished".
                final boolean over = !on && (seen || Duration.between(from, Instant.now()).toSeconds() > 5);
                final Optional<ModelBenchService.Progress> p = bench.progress();
                try {
                    ui.access(() -> show(p, over));
                } catch (com.vaadin.flow.component.UIDetachedException ex) {
                    return; // the page is gone; the test isn't
                }
                if (over) {
                    return;
                }
            }
        });
    }

    private void show(final Optional<ModelBenchService.Progress> progress, final boolean over) {
        if (!over) {
            setRunning(true);
            bar.setIndeterminate(progress.isEmpty());
            progress.ifPresent(p -> {
                bar.setValue(p.total() == 0 ? 1 : (double) p.done() / p.total());
                status.setText("%d/%d · %s".formatted(p.done(), p.total(), p.last()));
            });
            return;
        }
        following = false;
        setRunning(false);
        final List<ModelBenchService.Run> history = bench.history();
        runs.setItems(history);
        status.setText(history.isEmpty() ? "" : history.get(0).stopped() ? "Stopped."
                : "Done - %d frames.".formatted(history.get(0).frames()));
    }

    private void buildRunsGrid() {
        runs.addClassName("model-runs");
        runs.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        runs.setAllRowsVisible(true);
        runs.addColumn(r -> r.model() + (r.stopped() ? " (stopped)" : "")).setHeader("Model").setAutoWidth(true).setFlexGrow(0);
        runs.addColumn(ModelBenchService.Run::think).setHeader("Thinking").setAutoWidth(true).setFlexGrow(0);
        runs.addColumn(r -> when(r.at())).setHeader("When").setAutoWidth(true).setFlexGrow(0);
        runs.addColumn(r -> cell(r, "bed-clear", "missed", "refused")).setHeader(tip("Bed clear", "Parts called clear · empty beds refused")).setAutoWidth(true);
        runs.addColumn(r -> cell(r, "failure", "missed", "false alarm")).setHeader(tip("Failure", "Failures missed · healthy prints flagged")).setAutoWidth(true);
        runs.addColumn(r -> cell(r, "presence", "missed", "false empty")).setHeader(tip("Presence", "Empty plates missed · real parts called empty")).setAutoWidth(true);
        runs.addColumn(r -> cell(r, "first-layer", "missed", "false poor")).setHeader(tip("First layer", "Bad first layers missed · good ones called poor")).setAutoWidth(true);
        runs.addColumn(r -> {
            final int n = r.scores().stream().mapToInt(ModelBenchService.Score::noAnswer).sum();
            return n == 0 ? "–" : String.valueOf(n);
        }).setHeader(tip("No ans.", "Empty, unreadable or timed-out replies - the gates treat these as not clear")).setAutoWidth(true).setFlexGrow(0);
        runs.addColumn(r -> "%.1f / %.1f s".formatted(r.medianMs() / 1000.0, r.maxMs() / 1000.0))
                .setHeader(tip("Time", "Median / slowest answer")).setAutoWidth(true).setFlexGrow(0);
        runs.addComponentColumn(r -> {
            final Button use = new Button("Use", e -> choose(r.model(), switch (r.think()) {
                case "off" -> Think.OFF;
                case "on" -> Think.ON;
                default -> Think.AUTO;
            }));
            use.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
            use.setTooltipText("Make this model (and thinking setting) the one the AI checks use");
            return use;
        }).setHeader("").setAutoWidth(true).setFlexGrow(0);
        runs.setItemDetailsRenderer(new com.vaadin.flow.data.renderer.ComponentRenderer<>(r -> {
            final Div d = new Div();
            d.addClassName("model-run-detail");
            for (final ModelBenchService.Score s : r.scores()) {
                if (!s.missedIds().isEmpty()) {
                    d.add(new Div(new Span("%s missed: %s".formatted(s.check(), String.join(", ", s.missedIds())))));
                }
                if (!s.falseAlarmIds().isEmpty()) {
                    d.add(new Div(new Span("%s false alarms: %s".formatted(s.check(), String.join(", ", s.falseAlarmIds())))));
                }
            }
            if (d.getChildren().findAny().isEmpty()) {
                d.add(new Span("Every frame answered right."));
            }
            return d;
        }));
        runs.setItems(bench.history());
    }

    private static Span tip(final String text, final String tooltip) {
        final Span s = new Span(text);
        s.setTitle(tooltip);
        return s;
    }

    /** "3/44 missed · 1/42 refused", only the halves the bench has frames for. */
    static String cell(final ModelBenchService.Run r, final String check, final String missWord, final String falseWord) {
        return r.score(check).map(s -> {
            final List<String> out = new ArrayList<>();
            if (s.problems() > 0) {
                out.add("%s %d/%d".formatted(missWord, s.missed(), s.problems()));
            }
            if (s.frames() - s.problems() > 0) {
                out.add("%s %d/%d".formatted(falseWord, s.falseAlarms(), s.frames() - s.problems()));
            }
            return String.join(" · ", out);
        }).orElse("–");
    }

    private static String when(final String at) {
        try {
            return WHEN.format(Instant.parse(at));
        } catch (Exception ex) {
            return at;
        }
    }
}
