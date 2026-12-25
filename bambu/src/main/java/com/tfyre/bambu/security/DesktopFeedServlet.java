package com.tfyre.bambu.security;

import com.tfyre.bambu.BambuConfig;
import com.tfyre.bambu.printer.DesktopFeedService;
import io.quarkus.logging.Log;
import jakarta.inject.Inject;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/**
 * {@code GET /api/desktop}: the farm at a glance for the desktop skin ({@link DesktopFeedService} has the format).
 * <p>
 * Not behind the farm login - a widget can't log in - but behind its own read-only token,
 * {@code bambu.desktop.token} in {@code data/.env}, sent as {@code Authorization: Bearer <token>}. No token
 * configured (or one under 24 characters) = 503 and nothing is served. A wrong token gets 401; rejections are logged
 * at most every 10 minutes, so a skin left with an old token doesn't flood the log.
 */
@WebServlet(urlPatterns = DesktopFeedServlet.PATH)
public class DesktopFeedServlet extends HttpServlet {

    public static final String PATH = "/api/desktop";
    static final int MIN_TOKEN_LENGTH = 24;

    @Inject
    BambuConfig config;
    @Inject
    DesktopFeedService feed;

    private volatile long lastRejectLog;

    @Override
    protected void doGet(final HttpServletRequest req, final HttpServletResponse resp) throws IOException {
        resp.setHeader("Cache-Control", "no-store");
        final Optional<String> token = config.desktop().token().map(String::trim).filter(t -> t.length() >= MIN_TOKEN_LENGTH);
        if (token.isEmpty()) {
            text(resp, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "The desktop feed is off: set bambu.desktop.token in data/.env\n");
            return;
        }
        if (!allowed(req.getHeader("Authorization"), token.get())) {
            final long now = System.currentTimeMillis();
            if (now - lastRejectLog > 600_000) {
                lastRejectLog = now;
                final String from = Optional.ofNullable(req.getHeader("X-Forwarded-For")).orElse(req.getRemoteAddr());
                Log.warnf("Desktop feed: rejected a request from %s (missing or wrong token; further ones for 10 minutes not logged)", from);
            }
            resp.setHeader("WWW-Authenticate", "Bearer");
            text(resp, HttpServletResponse.SC_UNAUTHORIZED, "wrong or missing token\n");
            return;
        }
        text(resp, HttpServletResponse.SC_OK, feed.feed());
    }

    static boolean allowed(final String header, final String token) {
        if (header == null || header.length() <= 7 || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        return MessageDigest.isEqual(header.substring(7).trim().getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }

    private static void text(final HttpServletResponse resp, final int status, final String body) throws IOException {
        resp.setStatus(status);
        resp.setContentType("text/plain; charset=utf-8");
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        resp.setContentLength(bytes.length);
        resp.getOutputStream().write(bytes);
    }
}
