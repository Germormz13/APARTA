package mx.aparta.provider;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import mx.aparta.payments.LinkInbox;
import java.util.UUID;
import static org.mockito.ArgumentMatchers.eq;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.ObjectMapper;

class PeyWebhookTest {
    private static final String KEY_ID = "01M3QMMR6X9CBVDY1SF3G8QWNW";
    private static final String RECEIVER = "01JBAVWE4NS5TGXHWGMX3KH23Q";
    private final Clock clock = Clock.fixed(Instant.parse("2026-10-23T15:00:00Z"), ZoneOffset.UTC);
    private final byte[] key = new SecureRandom().generateSeed(32);
    private final LinkInbox inbox = mock(LinkInbox.class);
    private final UUID attempt = UUID.randomUUID();
    private final PeyNotificationVerifier webhook = new PeyNotificationVerifier(new AppConfig("local", "http://127.0.0.1:8080",
            Base64.getEncoder().encodeToString(key), false, "", "", "[]", "", "", "https://api.pey.mx",
            "", KEY_ID, "whsec_" + Base64.getEncoder().encodeToString(key), 0, 0, 600),
            clock, inbox, new ObjectMapper());

    @Test
    void acceptsExactAmountReceiverAndEventTimestamp() throws Exception {
        webhook.receive(request(KEY_ID, clock.instant().getEpochSecond(), true));
        verify(inbox).receive(eq("msg_fixture"), argThat(hash -> hash.length() == 64), eq(attempt), eq(RECEIVER), eq("01M3QR8H0RH0XBCKYYD242YXNV"), eq(true));
    }

    @Test
    void refusesUntrustedStaleAndWrongAccountEvents() throws Exception {
        MockHttpServletRequest unsigned = request(KEY_ID, clock.instant().getEpochSecond(), false);
        MockHttpServletRequest stale = request(KEY_ID, clock.instant().minusSeconds(301).getEpochSecond(), true);
        MockHttpServletRequest otherKey = request("otra-clave", clock.instant().getEpochSecond(), true);
        assertThatThrownBy(() -> webhook.receive(unsigned)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> webhook.receive(stale)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> webhook.receive(otherKey)).isInstanceOf(ApiProblem.class);
        verifyNoInteractions(inbox);
    }

    private MockHttpServletRequest request(String keyId, long timestamp, boolean authenticated) throws Exception {
        String body = """
                {
                  "type": "payment_link.status_updated", "apiKeyId": "%s", "paymentLinkId": "%s",
                  "clientReferenceId": "%s", "status":"paid", "transactions":[{"transactionId":"01M3QR8H0RH0XBCKYYD242YXNV"}],
                  "amount": 600.05, "datePaid": %d
                }
                """.formatted(keyId, RECEIVER, attempt, clock.instant().getEpochSecond());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        request.addHeader("webhook-id", "msg_fixture");
        request.addHeader("webhook-timestamp", Long.toString(timestamp));
        if (authenticated) {
            Mac signer = Mac.getInstance("HmacSHA256");
            signer.init(new SecretKeySpec(key, "HmacSHA256"));
            String signed = "msg_fixture." + timestamp + "." + body;
            request.addHeader("webhook-signature", "v1," + Base64.getEncoder()
                    .encodeToString(signer.doFinal(signed.getBytes(StandardCharsets.UTF_8))));
        }
        return request;
    }
}
