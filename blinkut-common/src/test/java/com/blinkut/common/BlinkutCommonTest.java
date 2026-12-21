package com.blinkut.common;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class BlinkutCommonTest {
    @Test
    void jwtSignAndVerifyRoundTrip() {
        String token = AuthUtil.signJwt("eval_user_1", "test-secret", 3600);
        AuthUtil.VerifyResult vr = AuthUtil.verifyJwt(token, "test-secret");
        assertTrue(vr.valid());
        assertEquals("eval_user_1", vr.subject());
        assertFalse(AuthUtil.verifyJwt(token, "wrong-secret").valid());
    }

    @Test
    void serviceTokenRoundTrip() {
        String tok = AuthUtil.signServiceToken("api-gateway", "svc-secret");
        AuthUtil.VerifyResult vr = AuthUtil.verifyServiceToken(tok, "svc-secret", 60);
        assertTrue(vr.valid());
        assertEquals("api-gateway", vr.subject());
        assertFalse(AuthUtil.verifyServiceToken(tok, "bad-secret", 60).valid());
    }

    @Test
    void webhookExactHmacSpecVerification() {
        String raw = "{\"order_id\":\"ord_123\",\"event_type\":\"payment.succeeded\"}";
        long now = Instant.now().getEpochSecond();
        String sig = WebhookSigner.sign(raw, "whsec_aiopen_r2_test", now);
        assertTrue(sig.startsWith("t=" + now + ",v1="));
        assertTrue(WebhookSigner.verify(sig, raw, "whsec_aiopen_r2_test", 300).valid());
        assertFalse(WebhookSigner.verify(sig, raw + " ", "whsec_aiopen_r2_test", 300).valid());
        assertFalse(WebhookSigner.verify(sig, raw, "wrong_secret", 300).valid());
    }
}
