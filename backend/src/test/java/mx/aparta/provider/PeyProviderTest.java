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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import mx.aparta.payments.PaymentProvider;
import mx.aparta.shared.AppConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class PeyProviderTest {
    private static final String BANK = "01JBAVWE4NS5TGXHWGMX3KH23Q";
    private static final String QR = "35a13c183a";
    private static final String TX = "01M3QR8H0RH0XBCKYYD242YXNV";
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void usesDocumentedPathsAndRequiresOfficialReceiverEvidence() throws IOException {
        HttpServer fixture = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<JsonNode> posted = new AtomicReference<>();
        AtomicReference<String> receiverResponse = new AtomicReference<>("{\"items\":[]}");
        fixture.createContext("/", request -> {
            String path = request.getRequestURI().getPath();
            switch (path) {
                case "/bank-account/" + BANK -> answer(request, """
                        {"id":"%s","name":"Comercio sintético","codiStatus":"ACTIVE"}""".formatted(BANK));
                case "/codi/qr" -> {
                    posted.set(json.readTree(request.getRequestBody()));
                    answer(request, """
                            {"id":"%s","qrString":"QR-DE-PRUEBA"}""".formatted(QR));
                }
                case "/transaction/codi/qr/" + QR -> answer(request, """
                        {"items":[{"id":"%s","status":"PAID","paymentMethod":"CODI","currency":"MXN",
                        "amount":600.05,"datePaid":1792767600}],"nextToken":null}""".formatted(TX));
                case "/transaction/bank-account/" + BANK -> answer(request, receiverResponse.get());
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
            PeyProvider provider = new PeyProvider(new AppConfig("local", endpoint, secret, false, "", "", "[]",
                    "", "", endpoint, secret, "", "", 0, 0, 600),
                    Clock.fixed(Instant.parse("2026-10-23T15:00:00Z"), ZoneOffset.UTC), json);
            UUID attempt = UUID.randomUUID();
            PaymentProvider.Created created = provider.create(new PaymentProvider.Create(attempt, 60_005, BANK, "Prueba"));
            assertThat(created.reference()).isEqualTo(QR);
            assertThat(created.recipient()).isEqualTo("Comercio sintético");
            assertThat(posted.get().path("amount").asText()).isEqualTo("600.05");
            assertThat(posted.get().path("bankAccountId").asText()).isEqualTo(BANK);
            assertThat(posted.get().path("metadata").path("apartaAttempt").asText()).isEqualTo(attempt.toString());
            PaymentProvider.Query query = new PaymentProvider.Query(QR, BANK);
            assertThat(provider.query(query)).isEqualTo(new PaymentProvider.Status(false, List.of()));
            receiverResponse.set("""
                    {"items":[{"id":"%s","status":"PAID","paymentMethod":"CODI","currency":"MXN",
                    "payableType":"API_CODI_QR","payableId":"%s","amount":600.05}],"nextToken":null}""".formatted(TX, QR));
            assertThat(provider.query(query).notices()).singleElement().satisfies(event -> {
                assertThat(event.bankAccount()).isEqualTo(BANK);
                assertThat(event.transaction()).isEqualTo(TX);
                assertThat(event.cents()).isEqualTo(60_005);
            });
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
