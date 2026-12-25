package com.tfyre.bambu.printer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class SignInAddressTest {

    @Test
    void readsEtsy() {
        final SignInAddress a = SignInAddress.parse("  https://localhost/etsy-oauth-callback?code=ab-C_1&state=s-1#x\n");
        assertEquals(Optional.empty(), a.problem());
        assertEquals("ab-C_1", a.code());
        assertEquals("s-1", a.state());
    }

    @Test
    void readsEbaysOwnPageAndDecodesTheCode() {
        final SignInAddress a = SignInAddress.parse("https://signin.ebay.com/ws/eBayISAPI.dll?ThirdPartyAuthSucessFailure"
                + "&isAuthSuccessful=true&state=s&code=v%5E1.1%23i%5E1%2Bx%3D&expires_in=299");
        assertEquals("v^1.1#i^1+x=", a.code());
        assertEquals("s", a.state());
    }

    @Test
    void explainsWhatIsWrongWithoutRepeatingIt() {
        for (final String bad : new String[] {null, " ", "https://www.etsy.com/oauth/connect?state=SECRET",
            "https://localhost/x?code=SECRET", "https://localhost/x?code=&state=SECRET", "SECRET",
            "https://localhost/x?error=access_denied&state=SECRET", "https://localhost/x?state=1&code=SECRET%zz"}) {
            final SignInAddress a = SignInAddress.parse(bad);
            assertTrue(a.problem().isPresent(), String.valueOf(bad));
            assertFalse(a.problem().get().contains("SECRET"));
        }
    }

    @Test
    void neverPrintsTheCode() {
        assertFalse(SignInAddress.parse("https://localhost/x?code=SECRET&state=s").toString().contains("SECRET"));
    }
}
