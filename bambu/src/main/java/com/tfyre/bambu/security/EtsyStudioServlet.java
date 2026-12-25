package com.tfyre.bambu.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tfyre.bambu.SystemRoles;
import com.tfyre.bambu.printer.EtsyStudioStore;
import io.quarkus.logging.Log;
import jakarta.inject.Inject;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Storage for the Thumbnails tab (Thumbnail Generator), so its work lives on the farm PC and every browser logged in to the
 * farm sees the same images, session and presets. The page's storage shim (resources/etsystudio/farm-storage.js)
 * is the only caller.
 * <pre>
 * GET/PUT/DELETE /_etsystudio/kv/{key}                    one of the app's small saved values (shared)
 * GET/PUT    /_etsystudio/p/{project}/session             the project's session JSON (204 when there is none)
 * GET/PUT/DELETE /_etsystudio/p/{project}/blob/{id}/{kind} an image (orig) or its cutout (cut)
 * DELETE     /_etsystudio/p/{project}/blob/{id}            both
 * GET/DELETE /_etsystudio/p/{project}/blobs                ids of the project's images / delete them all
 * </pre>
 * Projects are created, renamed, linked and deleted by the Thumbnails tab itself (server side), not here.
 * Same session cookie as the rest of the app, admins only. Every request must carry {@code X-EtsyStudio: 1}: a
 * custom header makes a cross-site page's request need a CORS preflight, which this never answers, so another
 * site can't write here with the user's cookie.
 */
@WebServlet(urlPatterns = EtsyStudioServlet.PATH + "/*")
public class EtsyStudioServlet extends HttpServlet {

    public static final String PATH = "/_etsystudio";

    @Inject
    EtsyStudioStore store;
    @Inject
    ObjectMapper mapper;

    @Override
    protected void service(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
        resp.setHeader("Cache-Control", "no-store");
        if (req.getUserPrincipal() == null || !req.isUserInRole(SystemRoles.ROLE_ADMIN)) {
            resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        if (!"1".equals(req.getHeader("X-EtsyStudio"))) {
            resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        final String path = Optional.ofNullable(req.getPathInfo()).orElse("");
        final String[] all = path.startsWith("/") ? path.substring(1).split("/", -1) : new String[0];
        final String method = req.getMethod();
        // /p/{project}/... - the rest of the path is per project
        String project = null;
        String[] p = all;
        if (all.length >= 3 && "p".equals(all[0])) {
            if (!EtsyStudioStore.validProject(all[1]) || store.project(all[1]).isEmpty()) {
                resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
                return;
            }
            project = all[1];
            p = java.util.Arrays.copyOfRange(all, 2, all.length);
        }
        try {
            if (project != null && p.length == 1 && "session".equals(p[0])) {
                if ("GET".equals(method)) {
                    final Optional<String> s = store.session(project);
                    if (s.isEmpty()) {
                        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                    } else {
                        text(resp, "application/json", s.get());
                    }
                    return;
                }
                if ("PUT".equals(method)) {
                    store.saveSession(project, new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                    resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                    return;
                }
            } else if (project == null && p.length == 2 && "kv".equals(p[0]) && EtsyStudioStore.KEYS.contains(p[1])) {
                switch (method) {
                    case "GET" -> {
                        final String v = store.values().get(p[1]);
                        if (v == null) {
                            resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
                        } else {
                            text(resp, "text/plain", v);
                        }
                        return;
                    }
                    case "PUT" -> {
                        store.setValue(p[1], new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                        return;
                    }
                    case "DELETE" -> {
                        store.removeValue(p[1]);
                        resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                        return;
                    }
                    default -> {
                    }
                }
            } else if (project != null && p.length == 1 && "blobs".equals(p[0])) {
                if ("GET".equals(method)) {
                    text(resp, "application/json", mapper.writeValueAsString(store.blobIds(project)));
                    return;
                }
                if ("DELETE".equals(method)) {
                    store.clearBlobs(project);
                    resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                    return;
                }
            } else if (project != null && (p.length == 2 || p.length == 3) && "blob".equals(p[0])
                    && EtsyStudioStore.validId(p[1])) {
                if (p.length == 2 && "DELETE".equals(method)) {
                    for (final String kind : EtsyStudioStore.KINDS) {
                        store.deleteBlob(project, p[1], kind);
                    }
                    resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                    return;
                }
                if (p.length == 3 && EtsyStudioStore.KINDS.contains(p[2])) {
                    switch (method) {
                        case "GET" -> {
                            final Optional<EtsyStudioStore.Blob> b = store.getBlob(project, p[1], p[2]);
                            if (b.isEmpty()) {
                                resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
                            } else {
                                resp.setContentType(b.get().type());
                                resp.setContentLength(b.get().data().length);
                                resp.getOutputStream().write(b.get().data());
                            }
                            return;
                        }
                        case "PUT" -> {
                            store.putBlob(project, p[1], p[2], req.getInputStream(), req.getContentType());
                            resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                            return;
                        }
                        case "DELETE" -> {
                            store.deleteBlob(project, p[1], p[2]);
                            resp.setStatus(HttpServletResponse.SC_NO_CONTENT);
                            return;
                        }
                        default -> {
                        }
                    }
                }
            }
            resp.setStatus(HttpServletResponse.SC_NOT_FOUND);
        } catch (IllegalArgumentException ex) {
            resp.sendError(HttpServletResponse.SC_BAD_REQUEST, ex.getMessage());
        } catch (IOException | RuntimeException ex) {
            Log.errorf(ex, "EtsyStudioServlet: %s %s failed: %s", method, path, ex.getMessage());
            resp.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "could not save");
        }
    }

    private static void text(final HttpServletResponse resp, final String type, final String body) throws IOException {
        resp.setContentType(type + "; charset=utf-8");
        resp.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    }
}
