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
import mx.aparta.payments.Payments;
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
    private final Payments payments = mock(Payments.class);
    private final PeyWebhook webhook = new PeyWebhook(new AppConfig("local", "http://127.0.0.1:8080",
            Base64.getEncoder().encodeToString(key), false, "", "", "[]", "", "", "https://api.pey.mx",
            "", KEY_ID, "whsec_" + Base64.getEncoder().encodeToString(key), 0, 0, 600),
            clock, payments, new ObjectMapper());

    @Test
    void acceptsExactAmountReceiverAndEventTimestamp() throws Exception {
        webhook.receive(request(KEY_ID, clock.instant().getEpochSecond(), true));
        verify(payments).acceptPey(argThat(event -> event.cents() == 60_005
                && RECEIVER.equals(event.bankAccount()) && event.paidAt().equals(clock.instant())
                && event.key().equals("msg_fixture") && event.bodyHash().length() == 64));
    }

    @Test
    void refusesUntrustedStaleAndWrongAccountEvents() throws Exception {
        MockHttpServletRequest unsigned = request(KEY_ID, clock.instant().getEpochSecond(), false);
        MockHttpServletRequest stale = request(KEY_ID, clock.instant().minusSeconds(301).getEpochSecond(), true);
        MockHttpServletRequest otherKey = request("otra-clave", clock.instant().getEpochSecond(), true);
        assertThatThrownBy(() -> webhook.receive(unsigned)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> webhook.receive(stale)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> webhook.receive(otherKey)).isInstanceOf(ApiProblem.class);
        verifyNoInteractions(payments);
    }

    private MockHttpServletRequest request(String keyId, long timestamp, boolean authenticated) throws Exception {
        String body = """
                {
                  "type": "codi.qr.payment_received", "apiKeyId": "%s", "bankAccountId": "%s",
                  "codiQrId": "35a13c183a", "transactionId": "01M3QR8H0RH0XBCKYYD242YXNV",
                  "amount": 600.05, "datePaid": %d
                }
                """.formatted(keyId, RECEIVER, clock.instant().getEpochSecond());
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
