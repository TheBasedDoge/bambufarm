package com.tfyre.bambu.printer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.mcp.AiLabels;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * The model test bench: runs a model over hand-labelled frames and scores it, so a model can be judged before
 * the farm switches to it. Frames come from {@code data/ai-eval/bench/bench.json} (copied there so the AI
 * history's rotation can't take them) plus every frame labelled with the label tool.
 * <p>
 * Each frame is asked exactly as the live check asks it - same prompt, same bed crop, same parser - but without
 * the pixel backstop, the second pass or HMS context: this scores the model, not the whole gate.
 */
@ApplicationScoped
public class ModelBenchService {

    /** How long one call may take: the first after a model swap loads it onto the GPU (92 s seen for gemma4:12b). */
    static final Duration TIMEOUT = Duration.ofSeconds(180);
    private static final int KEEP_RUNS = 30;

    public static final List<String> CHECKS = List.of("bed-clear", "failure", "first-layer", "presence");

    /** One frame to ask about. {@code problem} = there is something the check should catch. */
    record Case(String id, String printer, String check, boolean problem, Supplier<byte[]> frame) {
    }

    /** One check's score in a run. */
    public record Score(String check, int frames, int problems, int missed, int falseAlarms, int noAnswer,
            List<String> missedIds, List<String> falseAlarmIds) {
    }

    /** A finished (or stopped) run. */
    public record Run(String model, String think, String at, int frames, int skipped, long medianMs, long maxMs,
            boolean stopped, List<Score> scores) {

        public Optional<Score> score(final String check) {
            return scores.stream().filter(s -> s.check().equals(check)).findFirst();
        }
    }

    /** Progress for the page: how far, and the last answer. */
    public record Progress(int done, int total, String last) {
    }

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;
    @Inject
    OllamaService ollama;
    @Inject
    AiModelService models;
    @Inject
    AiPromptService prompts;
    @Inject
    BedDiffService bedDiff;
    @Inject
    AiLabels labels;

    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean stop = new AtomicBoolean();
    private volatile String runningModel;
    private volatile Progress last;

    public boolean isRunning() {
        return running.get();
    }

    public Optional<String> runningModel() {
        return running.get() ? Optional.ofNullable(runningModel) : Optional.empty();
    }

    /** How far the running test is, for a page opened while it runs. */
    public Optional<Progress> progress() {
        return running.get() ? Optional.ofNullable(last) : Optional.empty();
    }

    public void stop() {
        stop.set(true);
    }

    /** How many frames each check has on the bench right now. */
    public Map<String, int[]> counts() {
        final Map<String, int[]> out = new LinkedHashMap<>();
        CHECKS.forEach(c -> out.put(c, new int[2]));
        for (final Case c : cases()) {
            out.get(c.check())[c.problem() ? 1 : 0]++;
        }
        return out;
    }

    /**
     * Runs the bench. Blocks; call it off the UI thread and watch {@link #progress()} - the run belongs to no page,
     * so closing the one that started it neither stops it nor loses its result. Returns empty if a run is already going. Shares the GPU
     * with the live checks, and loading a model other than the live one swaps the live one out - so live checks
     * during a run wait, and the first one after it reloads.
     */
    public Optional<Run> run(final String model, final AiModelService.Think think, final Set<String> checks) {
        if (!running.compareAndSet(false, true)) {
            return Optional.empty();
        }
        stop.set(false);
        runningModel = model;
        last = null;
        final boolean other = !model.equals(models.model());
        if (other) {
            models.unload(models.model()); // the two don't fit together; the live one comes back below
        }
        try {
            final Optional<Boolean> thinkFlag = models.thinkFor(model, think);
            final List<Case> all = cases().stream().filter(c -> checks.contains(c.check())).toList();
            final Map<String, int[]> tally = new LinkedHashMap<>();
            final Map<String, List<String>> missedIds = new LinkedHashMap<>();
            final Map<String, List<String>> falseIds = new LinkedHashMap<>();
            final List<Long> times = new ArrayList<>();
            int done = 0;
            int skipped = 0;
            for (final Case c : all) {
                if (stop.get()) {
                    break;
                }
                final byte[] frame = c.frame().get();
                done++;
                if (frame == null || frame.length == 0) {
                    skipped++;
                    continue;
                }
                // frames, problems, missed, false alarms, no answer
                final int[] t = tally.computeIfAbsent(c.check(), k -> new int[5]);
                final OllamaService.Probe p = ask(c, frame, model, thinkFlag);
                times.add(p.millis());
                t[0]++;
                if (c.problem()) {
                    t[1]++;
                }
                String said;
                if (p.result().isEmpty()) {
                    t[4]++;
                    said = "no answer" + (p.error() != null ? " (" + p.error() + ")" : "");
                } else {
                    final boolean calledProblem = calledProblem(c.check(), p.result().get().positive());
                    said = calledProblem ? "problem" : "ok";
                    if (c.problem() && !calledProblem) {
                        t[2]++;
                        missedIds.computeIfAbsent(c.check(), k -> new ArrayList<>()).add(c.id());
                    } else if (!c.problem() && calledProblem) {
                        t[3]++;
                        falseIds.computeIfAbsent(c.check(), k -> new ArrayList<>()).add(c.id());
                    }
                }
                last = new Progress(done, all.size(), "%s %s: %s (%.1f s)".formatted(c.check(), c.id(), said,
                        p.millis() / 1000.0));
            }
            final List<Score> scores = new ArrayList<>();
            tally.forEach((check, t) -> scores.add(new Score(check, t[0], t[1], t[2], t[3], t[4],
                    missedIds.getOrDefault(check, List.of()), falseIds.getOrDefault(check, List.of()))));
            final List<Long> sorted = times.stream().sorted().toList();
            final Run run = new Run(model, thinkFlag.map(b -> b ? "on" : "off").orElse("not sent"), Instant.now().toString(),
                    sorted.size(), skipped, sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 2),
                    sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1), stop.get(), scores);
            save(run);
            Log.infof("ModelBench: %s - %d frames, %s", model, run.frames(), scores);
            return Optional.of(run);
        } finally {
            running.set(false);
            runningModel = null;
            if (other) {
                models.unload(model);
                models.warmUp();
            }
        }
    }

    private OllamaService.Probe ask(final Case c, final byte[] frame, final String model, final Optional<Boolean> think) {
        return switch (c.check()) {
            case "bed-clear" -> ollama.probeBed(frame, bedDiff.cropForAi(c.printer(), frame, 0),
                    prompts.getPrompt(AiPromptService.PromptType.BED_CLEAR), Optional.empty(), model, think, TIMEOUT);
            case "failure" -> ollama.probe(List.of(frame), prompts.getPrompt(AiPromptService.PromptType.FAILURE),
                    AiPromptService.PromptType.FAILURE.positiveKeyword(), Optional.empty(), model, think, TIMEOUT);
            case "first-layer" -> ollama.probe(List.of(frame), prompts.getPrompt(AiPromptService.PromptType.FIRST_LAYER),
                    AiPromptService.PromptType.FIRST_LAYER.positiveKeyword(), Optional.empty(), model, think, TIMEOUT);
            default -> ollama.probe(List.of(frame), PrintAiService.PRESENCE_PROMPT,
                    AiPromptService.PromptType.FAILURE.positiveKeyword(), Optional.empty(), model, think, TIMEOUT);
        };
    }

    /**
     * Whether an answer flags something. A positive answer is the all-clear for bed-clear (YES, clear) and
     * first-layer (GOOD), and the alarm for failure (YES, failing) and presence (the plate is empty).
     */
    static boolean calledProblem(final String check, final boolean positive) {
        return switch (check) {
            case "failure", "presence" -> positive;
            default -> !positive;
        };
    }

    // ---------------------------------------------------------------------------------------------------------

    /** The bench file's cases, then labelled frames the bench file doesn't already cover. */
    List<Case> cases() {
        final List<Case> out = new ArrayList<>();
        final Set<String> covered = new HashSet<>();
        final Path dir = benchDir();
        final Path file = dir.resolve("bench.json");
        if (Files.isRegularFile(file)) {
            try {
                for (final JsonNode n : mapper.readTree(file.toFile()).path("cases")) {
                    final String name = n.path("file").asText("");
                    final String check = n.path("check").asText("");
                    if (name.isBlank() || name.contains("/") || name.contains("\\") || !CHECKS.contains(check)) {
                        continue;
                    }
                    final String id = n.path("frameId").asText(name.replaceFirst("\\.jpg$", ""));
                    covered.add(id);
                    final Path jpg = dir.resolve(name);
                    out.add(new Case(id, n.path("printer").asText(""), check, "problem".equals(n.path("truth").asText()),
                            () -> read(jpg)));
                }
            } catch (Exception ex) {
                Log.warnf("ModelBench: could not read %s: %s", file, ex.getMessage());
            }
        }
        for (final PrintAiService.CheckRecord r : labels.allKept()) {
            final String id = r.printer() + "@" + r.at().toEpochMilli();
            if (covered.contains(id) || !CHECKS.contains(r.checkType())) {
                continue;
            }
            labels.get(id).ifPresent(l -> out.add(new Case(id, r.printer(), r.checkType(), "problem".equals(l.truth()),
                    r::snapshot)));
        }
        return out;
    }

    private static byte[] read(final Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readAllBytes(p) : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /** Past runs, newest first. */
    public synchronized List<Run> history() {
        final Path f = resultsFile();
        if (!JsonStore.exists(f)) {
            return List.of();
        }
        try {
            final List<Run> runs = JsonStore.read(mapper, f, new TypeReference<List<Run>>() {
            }).value();
            return runs == null ? List.of() : runs;
        } catch (Exception ex) {
            Log.warnf("ModelBench: could not read %s: %s", f, ex.getMessage());
            return List.of();
        }
    }

    private synchronized void save(final Run run) {
        final List<Run> runs = new ArrayList<>(history());
        runs.add(0, run);
        while (runs.size() > KEEP_RUNS) {
            runs.remove(runs.size() - 1);
        }
        try {
            Files.createDirectories(resultsFile().getParent());
            JsonStore.write(mapper, resultsFile(), runs);
        } catch (Exception ex) {
            Log.warnf("ModelBench: could not save results: %s", ex.getMessage());
        }
    }

    private Path benchDir() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve("ai-eval").resolve("bench");
    }

    private Path resultsFile() {
        return Path.of(config.maintenanceFile()).toAbsolutePath().getParent().resolve("ai-eval").resolve("bench-results.json");
    }
}
