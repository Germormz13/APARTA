package mx.aparta.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import mx.aparta.payments.PaymentProvider;
import mx.aparta.shared.AppConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class PeyProviderTest {
    private static final String LINK = "00000000000000000000000001";
    private static final String TX = "01M3QR8H0RH0XBCKYYD242YXNV";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void usesDocumentedPathsAndRequiresOfficialReceiverEvidence() throws IOException {
        HttpServer fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<JsonNode> posted = new AtomicReference<>();
        String returnUrl = "https://aparta.test/p#synthetic";
        UUID attempt = UUID.randomUUID();
        String detail = """
                {"id":"%s","status":"PAID","paymentMethod":"CODI","currency":"MXN","payableType":"PAYMENT_LINK",
                 "payableId":"%s","amount":602.05,"amountBreakdown":{"base":600.05,"fee":2},"datePaid":1792767600}
                """.formatted(TX, LINK);
        AtomicReference<String> evidence = new AtomicReference<>(detail);
        AtomicReference<String> url = new AtomicReference<>("https://app.pey.mx/payment-link/" + LINK);
        AtomicReference<String> pendingMethods = new AtomicReference<>();
        fixture.createContext("/", request -> {
            String path = request.getRequestURI().getPath();
            switch (path) {
                case "/payment-link/create" -> {
                    posted.set(json.readTree(request.getRequestBody()));
                    answer(request, json.writeValueAsString(java.util.Map.of("id", LINK, "url", url.get())));
                }
                case "/payment-link/" + LINK -> answer(request, pendingMethods.get() != null ? """
                        {"id":"%s","clientReferenceId":"%s","successUrl":"%s","backUrl":"%s",
                         "hasTip":false,"isMultiplePayments":false,"status":"PENDING","amount":600.05,
                         "transactionCount":0,"transactions":[],"paymentMethods":%s}
                        """.formatted(LINK, attempt, returnUrl, returnUrl, pendingMethods.get()) : """
                        {"id":"%s","clientReferenceId":"%s","successUrl":"%s","backUrl":"%s",
                         "hasTip":false,"isMultiplePayments":false,"status":"PAID","amount":600.05,"remainingAmount":0,
                         "transactionCount":1,"transactions":[{"transactionId":"%s","paymentMethod":"CODI",
                         "datePaid":1792767600,"amount":602.05,"amountBreakdown":{"base":600.05,"fee":2}}]}
                        """.formatted(LINK, attempt, returnUrl, returnUrl, TX));
                case "/transaction/" + TX -> answer(request, evidence.get());
                case "/transaction/api-key" -> answer(request, "{\"items\":[" + detail + "]}");
                default -> {
                    request.sendResponseHeaders(404, -1);
                    request.close();
                }
            }
        });
        fixture.start();
        try {
            String endpoint = "http://127.0.0.1:" + fixture.getAddress().getPort();
            String secret = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
            AppConfig config = new AppConfig("local", endpoint, secret, false, "", "", "[]",
                    "", "", endpoint, secret, "", "", 0, 0, 600);
            String key = config.paymentKeyReference();
            String receiver = config.linkReceiver("");
            PeyProvider provider = new PeyProvider(config,
                    Clock.fixed(Instant.parse("2026-10-23T15:00:00Z"), ZoneOffset.UTC), json, "");
            var command = new PaymentProvider.Create(attempt, 60_005, receiver, "Prueba", returnUrl);
            PaymentProvider.Created created = provider.create(command);
            assertThat(created.reference()).isEqualTo(LINK);
            assertThat(created.recipient()).isEqualTo("Prueba");
            assertThat(created.checkoutUrl()).isEqualTo(url.get());
            assertThat(posted.get().path("amount").asText()).isEqualTo("600.05");
            assertThat(posted.get().has("bankAccountId")).isFalse();
            assertThat(posted.get().has("apiKeyId")).isFalse();
            assertThat(posted.get().path("clientReferenceId").asText()).isEqualTo(attempt.toString());
            assertThat(posted.get().path("hasTip").asText()).isEqualTo("false");
            assertThat(posted.get().path("isMultiplePayments").asText()).isEqualTo("false");
            var query = new PaymentProvider.Query(attempt, LINK, receiver, 60_005, returnUrl, key);
            pendingMethods.set("[\"CODI\"]");
            assertThat(provider.query(query).notices()).isEmpty();
            pendingMethods.set("[\"CODI\",\"CARD\"]");
            assertThatThrownBy(() -> provider.query(query)).isInstanceOf(PaymentProvider.Discrepancy.class);
            pendingMethods.set(null);
            assertThat(provider.query(query).notices()).singleElement().satisfies(event -> {
                assertThat(event.bankAccount()).isEqualTo(receiver);
                assertThat(event.transaction()).isEqualTo(TX);
                assertThat(event.cents()).isEqualTo(60_005);
            });
            for (String invalid : java.util.List.of(detail.replace("MXN", "USD"), detail.replace("CODI", "CARD"),
                    detail.replace("PAID", "PENDING"), detail.replace("600.05", "600.06"),
                    detail.replace("PAYMENT_LINK", "API_CODI_QR"), detail.replace(LINK, TX),
                    detail.replace("\"fee\":2", "\"tip\":2"))) {
                evidence.set(invalid);
                assertThatThrownBy(() -> provider.query(query)).isInstanceOf(PaymentProvider.Discrepancy.class);
            }
            assertThatThrownBy(() -> provider.query(new PaymentProvider.Query(attempt, LINK, TX, 60_005, returnUrl, key)))
                    .isInstanceOf(PaymentProvider.Discrepancy.class);
            url.set("https://untrusted.invalid/payment-link/" + LINK);
            assertThatThrownBy(() -> provider.create(command)).isInstanceOf(PaymentProvider.Uncertain.class);
        } finally {
            fixture.stop(0);
        }
    }

    private static void answer(HttpExchange request, String payload) throws IOException {
        try {
            if (request.getRequestHeaders().getFirst("Authorization") == null) {
                request.sendResponseHeaders(401, -1);
                return;
            }
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            request.getResponseHeaders().set("Content-Type", "application/json");
            request.sendResponseHeaders(200, bytes.length);
            request.getResponseBody().write(bytes);
        } finally {
            request.close();
        }
    }
}
