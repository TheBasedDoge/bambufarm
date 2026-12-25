package com.tfyre.bambu.printer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.BambuConfig;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Where the Thumbnails tab (Thumbnail Generator) keeps its work, on the farm PC instead of in each browser.
 * <p>
 * Work is in <b>projects</b>: each is one of the app's sessions (which images, their order and settings, every
 * image and its background-removed cutout) with a name and the Etsy/eBay listings it makes images for, so a
 * listing's thumbnails can be reopened and edited later. The app's small saved values (presets, text suggestions,
 * guides on/off, folded sidebar sections) are shared by every project.
 * <p>
 * Layout under {@code <data>/etsystudio/}: {@code projects.json} (names, links, dates); {@code kv/<key>.txt};
 * {@code projects/<id>/session.json} and {@code projects/<id>/blobs/<image id>.orig|.cut}, each with a
 * {@code .type} file holding its content type. Written to a temp file and moved into place, so a crash never
 * leaves half an image. Not part of the nightly data backup (that only takes the {@code bambu-*.json} files), so
 * photos don't bloat it. Work saved before projects existed ({@code session.json} and {@code blobs/} at the top)
 * becomes the project "My thumbnails" the first time the store is used.
 */
@ApplicationScoped
public class EtsyStudioStore {

    /** The app's localStorage keys kept here. Anything else it stores stays in the browser. */
    public static final Set<String> KEYS = Set.of("etsy_studio_presets_v1", "etsy_studio_recent_v1",
            "etsy_studio_guides", "etsy_studio_collapsed", "etsy_studio_format");
    /** Image ids are the app's {@code Date.now() + Math.random()}: digits, a point, maybe an exponent. */
    private static final Pattern ID = Pattern.compile("[0-9][0-9.eE+-]{0,40}");
    public static final Set<String> KINDS = Set.of("orig", "cut");
    private static final long MAX_KV = 2_000_000;
    private static final Pattern PROJECT_ID = Pattern.compile("[a-z0-9]{8,32}");

    /** A listing a project makes images for. {@code key} is the listing key the Mappings page uses. */
    public record Link(String market, String key, String title) {

        public String label() {
            return ("etsy".equals(market) ? "Etsy" : "eBay") + " · " + (title == null || title.isBlank() ? key : title);
        }

        boolean sameListing(final String m, final String k) {
            return market.equals(m) && key.equals(k);
        }
    }

    /** One project. {@code created} / {@code updated} are ISO instants; {@code updated} moves on every save. */
    public record Project(String id, String name, List<Link> listings, String created, String updated) {
    }

    private final java.util.List<Project> projects = new java.util.ArrayList<>();
    private boolean loaded;

    @Inject
    BambuConfig config;
    @Inject
    ObjectMapper mapper;

    Path root() {
        final Path parent = Path.of(config.maintenanceFile()).toAbsolutePath().getParent();
        return (parent != null ? parent : Path.of(".")).resolve("etsystudio");
    }

    public static boolean validId(final String id) {
        return id != null && ID.matcher(id).matches();
    }

    private static void write(final Path target, final byte[] data) throws IOException {
        Files.createDirectories(target.getParent());
        final Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, data);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // ---- projects ----
    public static boolean validProject(final String id) {
        return id != null && PROJECT_ID.matcher(id).matches();
    }

    private Path projectDir(final String id) {
        if (!validProject(id)) {
            throw new IllegalArgumentException("bad project id");
        }
        return root().resolve("projects").resolve(id);
    }

    private synchronized void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        final Path list = root().resolve("projects.json");
        try {
            if (Files.exists(list)) {
                projects.addAll(java.util.Arrays.asList(mapper.readValue(list.toFile(), Project[].class)));
            }
            migrateSingleSession();
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "EtsyStudioStore: cannot load %s: %s", list, ex.getMessage());
        }
    }

    /** Work saved before projects existed becomes the project "My thumbnails". */
    private void migrateSingleSession() throws IOException {
        final Path session = root().resolve("session.json");
        final Path blobs = root().resolve("blobs");
        if (!Files.exists(session) && !Files.isDirectory(blobs)) {
            return;
        }
        final Project p = newProject("My thumbnails", List.of());
        final Path dir = projectDir(p.id());
        Files.createDirectories(dir);
        if (Files.exists(session)) {
            Files.move(session, dir.resolve("session.json"), StandardCopyOption.REPLACE_EXISTING);
        }
        if (Files.isDirectory(blobs)) {
            Files.move(blobs, dir.resolve("blobs"), StandardCopyOption.REPLACE_EXISTING);
        }
        projects.add(p);
        saveProjects();
        Log.infof("EtsyStudioStore: moved the saved thumbnails work into the project \"%s\" (%s)", p.name(), p.id());
    }

    private static Project newProject(final String name, final List<Link> links) {
        final String id = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        final String now = java.time.Instant.now().toString();
        return new Project(id, name == null || name.isBlank() ? "Untitled" : name.strip(), List.copyOf(links), now, now);
    }

    private void saveProjects() throws IOException {
        write(root().resolve("projects.json"),
                mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(projects));
    }

    /** Every project, most recently changed first. */
    public synchronized List<Project> projects() {
        ensureLoaded();
        return projects.stream()
                .sorted(java.util.Comparator.comparing(Project::updated, java.util.Comparator.nullsLast(
                        java.util.Comparator.reverseOrder())))
                .toList();
    }

    public synchronized Optional<Project> project(final String id) {
        ensureLoaded();
        return projects.stream().filter(p -> p.id().equals(id)).findFirst();
    }

    /** The project linked to this listing, the most recently changed if several are. */
    public synchronized Optional<Project> projectFor(final String market, final String key) {
        return projects().stream().filter(p -> p.listings().stream().anyMatch(l -> l.sameListing(market, key))).findFirst();
    }

    public synchronized Project create(final String name, final List<Link> links) throws IOException {
        ensureLoaded();
        final Project p = newProject(name, links);
        Files.createDirectories(projectDir(p.id()));
        projects.add(p);
        saveProjects();
        return p;
    }

    private Project replace(final String id, final java.util.function.UnaryOperator<Project> change) throws IOException {
        ensureLoaded();
        for (int i = 0; i < projects.size(); i++) {
            if (projects.get(i).id().equals(id)) {
                final Project p = change.apply(projects.get(i));
                projects.set(i, p);
                saveProjects();
                return p;
            }
        }
        throw new IllegalArgumentException("no such project");
    }

    public synchronized Project rename(final String id, final String name) throws IOException {
        return replace(id, p -> new Project(p.id(), name == null || name.isBlank() ? p.name() : name.strip(),
                p.listings(), p.created(), java.time.Instant.now().toString()));
    }

    public synchronized Project setListings(final String id, final List<Link> links) throws IOException {
        return replace(id, p -> new Project(p.id(), p.name(), List.copyOf(links), p.created(),
                java.time.Instant.now().toString()));
    }

    /** A save in the project: it moves to the top of the list. */
    public synchronized void touch(final String id) {
        try {
            replace(id, p -> new Project(p.id(), p.name(), p.listings(), p.created(), java.time.Instant.now().toString()));
        } catch (IOException | IllegalArgumentException ex) {
            Log.debugf("EtsyStudioStore: touch %s: %s", id, ex.getMessage());
        }
    }

    /** Removes the project and everything in it: its photos, cutouts and session. */
    public synchronized void delete(final String id) throws IOException {
        ensureLoaded();
        if (!projects.removeIf(p -> p.id().equals(id))) {
            return;
        }
        saveProjects();
        final Path dir = projectDir(id);
        if (Files.isDirectory(dir)) {
            try (Stream<Path> walk = Files.walk(dir)) {
                for (final Path f : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(f);
                }
            }
        }
    }

    /** How many photos the project holds. */
    public int imageCount(final String id) {
        try {
            return blobIds(id).size();
        } catch (IOException | IllegalArgumentException ex) {
            return 0;
        }
    }

    // ---- session ----
    public synchronized Optional<String> session(final String project) throws IOException {
        final Path p = projectDir(project).resolve("session.json");
        return Files.exists(p) ? Optional.of(Files.readString(p)) : Optional.empty();
    }

    public synchronized void saveSession(final String project, final String json) throws IOException {
        mapper.readTree(json); // refuse anything that is not JSON
        write(projectDir(project).resolve("session.json"), json.getBytes(StandardCharsets.UTF_8));
        touch(project);
    }

    // ---- small values ----
    public synchronized Map<String, String> values() {
        final Map<String, String> out = new LinkedHashMap<>();
        for (final String k : KEYS) {
            final Path p = root().resolve("kv").resolve(k + ".txt");
            try {
                if (Files.exists(p)) {
                    out.put(k, Files.readString(p));
                }
            } catch (IOException ex) {
                Log.warnf("EtsyStudioStore: cannot read %s: %s", p, ex.getMessage());
            }
        }
        return out;
    }

    public synchronized void setValue(final String key, final String value) throws IOException {
        if (!KEYS.contains(key)) {
            throw new IllegalArgumentException("unknown key");
        }
        if (value.length() > MAX_KV) {
            throw new IllegalArgumentException("value too large");
        }
        write(root().resolve("kv").resolve(key + ".txt"), value.getBytes(StandardCharsets.UTF_8));
    }

    public synchronized void removeValue(final String key) throws IOException {
        if (KEYS.contains(key)) {
            Files.deleteIfExists(root().resolve("kv").resolve(key + ".txt"));
        }
    }

    // ---- images ----
    private Path blob(final String project, final String id, final String kind) {
        if (!validId(id) || !KINDS.contains(kind)) {
            throw new IllegalArgumentException("bad image id");
        }
        return projectDir(project).resolve("blobs").resolve(id + "." + kind);
    }

    public record Blob(byte[] data, String type) {
    }

    public Optional<Blob> getBlob(final String project, final String id, final String kind) throws IOException {
        final Path p = blob(project, id, kind);
        if (!Files.exists(p)) {
            return Optional.empty();
        }
        final Path t = p.resolveSibling(p.getFileName() + ".type");
        final String type = Files.exists(t) ? Files.readString(t).strip() : "application/octet-stream";
        return Optional.of(new Blob(Files.readAllBytes(p), type));
    }

    public void putBlob(final String project, final String id, final String kind, final InputStream in, final String type)
            throws IOException {
        final Path p = blob(project, id, kind);
        write(p, in.readAllBytes());
        write(p.resolveSibling(p.getFileName() + ".type"),
                (type == null || type.isBlank() || type.length() > 100 ? "application/octet-stream" : type)
                        .getBytes(StandardCharsets.UTF_8));
    }

    public void deleteBlob(final String project, final String id, final String kind) throws IOException {
        final Path p = blob(project, id, kind);
        Files.deleteIfExists(p);
        Files.deleteIfExists(p.resolveSibling(p.getFileName() + ".type"));
    }

    /** Ids that have an original image stored, in no particular order. */
    public List<String> blobIds(final String project) throws IOException {
        final Path dir = projectDir(project).resolve("blobs");
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString())
                    .filter(n -> n.endsWith(".orig"))
                    .map(n -> n.substring(0, n.length() - ".orig".length()))
                    .filter(EtsyStudioStore::validId)
                    .toList();
        }
    }

    public void clearBlobs(final String project) throws IOException {
        final Path dir = projectDir(project).resolve("blobs");
        if (!Files.isDirectory(dir)) {
            return;
        }
        try (Stream<Path> s = Files.list(dir)) {
            for (final Path p : s.toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}
