package com.tfyre.bambu.certificate;

import static com.tfyre.bambu.certificate.TestCertificates.join;
import static com.tfyre.bambu.certificate.TestCertificates.keys;
import static com.tfyre.bambu.certificate.TestCertificates.make;
import static com.tfyre.bambu.certificate.TestCertificates.pem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tfyre.bambu.certificate.CertificateBundle.UnusableException;
import com.tfyre.bambu.certificate.TestCertificates.Made;
import java.security.KeyPair;
import java.security.KeyStore;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CertificateTest {

    private static Made root;
    private static Made middle;
    private static Made farm;
    private static X509TrustManager authorities;

    @BeforeAll
    static void makeCertificates() throws Exception {
        root = make("Test Root", null, keys("RSA", 2048), -100, 1000);
        middle = make("Test Middle", root, keys("RSA", 2048), -100, 500);
        farm = make("farm", middle, keys("RSA", 2048), -1, 60, "*.example.com", "192.0.2.7");
        final KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        store.setCertificateEntry("root", root.certificate());
        final TrustManagerFactory f = TrustManagerFactory.getInstance("PKIX");
        f.init(store);
        authorities = (X509TrustManager) f.getTrustManagers()[0];
    }

    private static byte[] key(final Made m) {
        return pem("PRIVATE KEY", m.keys().getPrivate().getEncoded());
    }

    private static String refusal(final Map<String, byte[]> files) {
        return assertThrows(UnusableException.class, () -> CertificateBundle.read(files)).getMessage();
    }

    private static List<String> doubts(final CertificateBundle b, final String host, final Made current) {
        return CertificateFacts.doubts(b.chain(), List.of(host), Optional.ofNullable(current).map(Made::certificate), authorities, Instant.now());
    }

    @Test
    void putsAnyFilesInTheOrderTheWebServerNeeds() throws Exception {
        final Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("chain.crt", pem(root, middle));
        files.put("farm.key", key(farm));
        files.put("farm.cer", farm.certificate().getEncoded());
        final CertificateBundle b = CertificateBundle.read(files);
        assertEquals(List.of(farm.certificate(), middle.certificate()), b.chain());
        assertEquals(List.of(), doubts(b, "farm.example.com", null));
        // What the web server gets reads back as the same thing
        final CertificateBundle again = CertificateBundle.read(Map.of("x", b.toPem()));
        assertEquals(b.chain(), again.chain());
        assertEquals(b.key(), again.key());
        assertFalse(b.toString().contains("PRIVATE"), b.toString());
    }

    @Test
    void readsTheOlderKeyForms() throws Exception {
        final byte[] rsa = PrivateKeyInfo.getInstance(farm.keys().getPrivate().getEncoded()).parsePrivateKey().toASN1Primitive().getEncoded();
        assertEquals(farm.keys().getPrivate(), CertificateBundle.read(Map.of("a", join(pem(farm), pem("RSA PRIVATE KEY", rsa)))).key());

        final KeyPair ec = keys("EC", 256);
        final Made small = make("ec", root, ec, -1, 60, "farm.example.com");
        final PrivateKeyInfo info = PrivateKeyInfo.getInstance(ec.getPrivate().getEncoded());
        final org.bouncycastle.asn1.sec.ECPrivateKey inner = org.bouncycastle.asn1.sec.ECPrivateKey.getInstance(info.parsePrivateKey());
        final byte[] old = new org.bouncycastle.asn1.sec.ECPrivateKey(256, inner.getKey(), info.getPrivateKeyAlgorithm().getParameters()).getEncoded();
        assertEquals(((java.security.interfaces.ECPrivateKey) ec.getPrivate()).getS(), ((java.security.interfaces.ECPrivateKey) CertificateBundle.read(
                Map.of("a", join(pem(small), pem("EC PRIVATE KEY", old)))).key()).getS());
    }

    @Test
    void saysWhatIsWrongWithTheFiles() throws Exception {
        assertEquals("The private key is still missing. Add its file too.", refusal(Map.of("a.pem", pem(farm, middle))));
        assertEquals("The certificate is still missing. Add its file too.", refusal(Map.of("a.key", key(farm))));
        assertEquals("The private key belongs to a different certificate.", refusal(Map.of("a.pem", pem(farm), "b.key", key(root))));
        assertTrue(refusal(Map.of("a.pem", pem(farm), "b.key", pem("ENCRYPTED PRIVATE KEY", new byte[40]))).contains("protected by a password"));
        assertTrue(refusal(Map.of("a.txt", "hello".getBytes())).contains("no certificate or private key"));
        assertTrue(refusal(Map.of("a.key", pem("PRIVATE KEY", new byte[40]))).contains("damaged"));
        assertTrue(refusal(Map.of("a.pfx", new byte[] { 1 })).contains("PEM"));
    }

    @Test
    void picksTheRenewedOneWhenTheKeyStayedTheSame() throws Exception {
        final Made renewed = make("farm", middle, farm.keys(), 0, 90, "*.example.com");
        assertEquals(renewed.certificate(), CertificateBundle.read(Map.of("a", join(pem(farm, renewed, middle), key(farm)))).certificate());
    }

    @Test
    void refusesWhatEveryBrowserWould() throws Exception {
        final Instant now = Instant.now();
        assertEquals(List.of(), CertificateFacts.faults(farm.certificate(), now));
        assertEquals(List.of("This certificate has already expired."),
                CertificateFacts.faults(make("old", root, farm.keys(), -90, -1, "farm.example.com").certificate(), now));
        assertEquals(List.of("This certificate isn't valid yet."),
                CertificateFacts.faults(make("early", root, farm.keys(), 2, 90, "farm.example.com").certificate(), now));
        assertEquals(List.of("Its key is too short for today's browsers."),
                CertificateFacts.faults(make("weak", root, keys("RSA", 1024), -1, 90, "farm.example.com").certificate(), now));
    }

    @Test
    void asksFirstWhenItWorksButLooksWrong() throws Exception {
        final CertificateBundle alone = CertificateBundle.read(Map.of("a", join(pem(farm), key(farm))));
        assertTrue(doubts(alone, "farm.example.com", null).getFirst().contains("full chain"));

        final CertificateBundle whole = CertificateBundle.read(Map.of("a", join(pem(farm, middle), key(farm))));
        final Made current = make("now", middle, farm.keys(), -1, 90, "farm.example.org");
        assertEquals(List.of("It isn't for farm.example.org, so browsers will warn there. The one in use now is.", "It ends before the one in use now."),
                doubts(whole, "farm.example.org", current));

        final Made self = make("self", null, farm.keys(), -1, 90, "farm.example.com");
        assertEquals(List.of("It is self-made, so every browser will warn once."),
                doubts(CertificateBundle.read(Map.of("a", join(pem(self), key(self)))), "farm.example.com", null));
    }

    @Test
    void matchesNamesLikeABrowser() {
        assertTrue(CertificateFacts.covers(farm.certificate(), "Farm.Example.com"));
        assertTrue(CertificateFacts.covers(farm.certificate(), "192.0.2.7"));
        assertFalse(CertificateFacts.covers(farm.certificate(), "example.com"));
        assertFalse(CertificateFacts.covers(farm.certificate(), "a.farm.example.com"));
        assertFalse(CertificateFacts.covers(farm.certificate(), "192.0.2.8"));
    }

    @Test
    void alertsMoreOftenTowardsTheEnd() {
        assertEquals(List.of(0, 1, 1, 2, 3, 4, 5),
                List.of(21L, 20L, 7L, 6L, 2L, 0L, -1L).stream().map(d -> CertificateService.level(d, 21)).toList());
        assertEquals(0, CertificateService.level(4, 3));
        assertEquals(0, CertificateService.level(-1, 0));
        assertEquals(-1, CertificateFacts.daysLeft(farm.certificate(), farm.certificate().getNotAfter().toInstant().plusSeconds(1)));
    }
}
