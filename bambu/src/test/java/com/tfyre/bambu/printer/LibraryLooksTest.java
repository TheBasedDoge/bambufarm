package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.BambuConfig;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Pages read what the background look saw; the app's own changes show at once, changes by hand at the next look. */
class LibraryLooksTest {

    @TempDir
    Path library;

    private BambuConfig config() {
        final Object batch = Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {BambuConfig.BatchPrint.class},
                (p, m, a) -> "library".equals(m.getName()) ? library.toString() : null);
        return (BambuConfig) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {BambuConfig.class},
                (p, m, a) -> "batchPrint".equals(m.getName()) ? batch : null);
    }

    private void slice(final String name, final int plate) throws Exception {
        final Path f = library.resolve(name);
        Files.createDirectories(f.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(f))) {
            zip.putNextEntry(new ZipEntry("Metadata/slice_info.config"));
            zip.write("<plate><metadata key=\"index\" value=\"%d\"/></plate>%s".formatted(plate, " ".repeat(plate))
                    .getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void aFileChangedByHandShowsAtTheNextLook() throws Exception {
        final LibraryFileInfo info = new LibraryFileInfo();
        info.config = config();
        slice("a.gcode.3mf", 1);
        assertEquals(List.of(1), info.plateIds("a.gcode.3mf"));
        slice("a.gcode.3mf", 14);
        assertEquals(List.of(1), info.plateIds("a.gcode.3mf"), "read from what was seen, not from the disk");
        info.warm(List.of());
        assertEquals(List.of(14), info.plateIds("a.gcode.3mf"));
    }

    @Test
    void theAppsOwnChangeShowsAtOnce() throws Exception {
        final LibraryFileInfo info = new LibraryFileInfo();
        info.config = config();
        slice("a.gcode.3mf", 1);
        info.warm(List.of("a.gcode.3mf"));
        slice("a.gcode.3mf", 14);
        info.invalidate();
        assertEquals(List.of(14), info.plateIds("a.gcode.3mf"));
    }

    @Test
    void projectsComeFromTheListing() throws Exception {
        final GcodeMappingQueuer queuer = new GcodeMappingQueuer();
        queuer.config = config();
        slice("loose.gcode.3mf", 1);
        slice("Lamp/b.gcode.3mf", 1);
        slice("Lamp/A.gcode.3mf", 1);
        Files.createDirectories(library.resolve("Empty"));
        assertEquals(List.of("Lamp"), queuer.listProjects());
        assertEquals(List.of("Lamp/A.gcode.3mf", "Lamp/b.gcode.3mf"), queuer.listProjectFiles("Lamp"));
        slice("New/c.gcode.3mf", 1);
        assertEquals(List.of("Lamp"), queuer.listProjects());
        queuer.invalidateLibraryListing();
        assertEquals(List.of("Lamp", "New"), queuer.listProjects());
        assertTrue(queuer.listLibraryFiles().contains("New/c.gcode.3mf"));
    }
}
