package com.tfyre.bambu.printer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.HexFormat;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Reads the certificate a printer's camera shows. Printers sign their own, so the relay is told which one to expect:
 * its SHA-256 in lower-case hex, the way mediamtx compares it.
 */
final class CameraCertificate {

    private static final Duration TIME = Duration.ofSeconds(5);

    private CameraCertificate() {
    }

    /** Only shakes hands: no login, and no camera session that would push another viewer out. */
    static String fingerprint(final String host, final int port) throws IOException, GeneralSecurityException {
        final SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[] { new LookOnly() }, null);
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress(host, port), (int) TIME.toMillis());
            s.setSoTimeout((int) TIME.toMillis());
            s.startHandshake();
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getSession().getPeerCertificates()[0].getEncoded()));
        }
    }

    /** Accepts anything, because the connection is only used to look. The extended kind also skips Java's own rules on key sizes. */
    private static final class LookOnly extends X509ExtendedTrustManager {

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType) {
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final Socket socket) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final Socket socket) {
        }

        @Override
        public void checkClientTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(final X509Certificate[] chain, final String authType, final SSLEngine engine) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
