package com.tfyre.bambu.view;

import com.vaadin.flow.component.DetachEvent;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A page is detached when its session ends, with nobody signed in any more. The page's role check then refuses
 * its own onDetach, and whatever that would stop or close stays: refreshes, listeners, printer connections.
 */
class DetachAfterLoginExpiryTest {

    private static final Path CLASSES = Path.of("target", "classes");

    @Test
    void pagesForSignedInUsersCleanUpWithoutALogin() throws IOException, ClassNotFoundException {
        final List<String> refused = new ArrayList<>();
        int checked = 0;
        for (final String name : viewClasses()) {
            final Class<?> view = Class.forName(name, false, getClass().getClassLoader());
            if (!view.isAnnotationPresent(RolesAllowed.class)) {
                continue;
            }
            final Method detach;
            try {
                detach = view.getDeclaredMethod("onDetach", DetachEvent.class);
            } catch (NoSuchMethodException ex) {
                continue;
            }
            checked++;
            if (!detach.isAnnotationPresent(PermitAll.class)) {
                refused.add(view.getSimpleName());
            }
        }
        assertTrue(checked > 0, "no page with an onDetach found");
        assertEquals(List.of(), refused, "onDetach needs @PermitAll on these pages");
    }

    private static List<String> viewClasses() throws IOException {
        try (Stream<Path> files = Files.walk(CLASSES.resolve("com/tfyre/bambu"))) {
            return files.map(CLASSES::relativize).map(Path::toString)
                    .filter(f -> f.endsWith(".class"))
                    .map(f -> f.substring(0, f.length() - ".class".length()).replace('/', '.').replace('\\', '.'))
                    .sorted().toList();
        }
    }
}
