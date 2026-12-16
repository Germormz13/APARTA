package mx.aparta.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ResendAccountMailSenderTest {
    private static final String SENT = "{\"id\":\"880e8400-e29b-41d4-a716-446655440000\"}";
    private final JsonMapper json = JsonMapper.builder().build();
    private final Clock clock = Clock.fixed(Instant.parse("2030-01-01T00:00:00Z"), ZoneOffset.UTC);
    private final AccountMailSender.Message message = new AccountMailSender.Message(
            UUID.randomUUID(), "comercio@aparta.test", "APARTA | SIGNUP", "Código 12345678");
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private ResendAccountMailSender sender;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(requests);
        server.start();
        sender = new ResendAccountMailSender(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/emails"),
                json, clock, "avisos@aparta.test", "test-token");
    }

    @AfterEach
    void stop() {
        server.stop(0);
        requests.shutdownNow();
    }

    @Test
    void retryableResponsesKeepTheExactRequestAndHonorBothRetryAfterFormats() {
        record Request(String key, String method, String auth, JsonNode body) {}
        List<Request> received = new CopyOnWriteArrayList<>();
        AtomicInteger index = new AtomicInteger();
        server.createContext("/emails", exchange -> {
            try (exchange) {
                received.add(new Request(exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                        exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("Authorization"),
                        json.readTree(exchange.getRequestBody())));
                switch (index.getAndIncrement()) {
                    case 0 -> reply(exchange, 408, "", null);
                    case 1 -> reply(exchange, 429, "", "35");
                    case 2 -> reply(exchange, 503, "", "Tue, 01 Jan 2030 00:01:00 GMT");
                    case 3 -> reply(exchange, 409, "{\"name\":\"concurrent_idempotent_requests\"}", null);
                    default -> reply(exchange, 200, SENT, null);
                }
            }
        });
        assertThat(sender.send(message)).isEqualTo(AccountMailSender.Result.RETRY);
        assertThat(sender.send(message)).isEqualTo(new AccountMailSender.Result(AccountMailSender.Outcome.RETRY, Duration.ofSeconds(35)));
        assertThat(sender.send(message)).isEqualTo(new AccountMailSender.Result(AccountMailSender.Outcome.RETRY, Duration.ofSeconds(60)));
        assertThat(sender.send(message)).isEqualTo(AccountMailSender.Result.RETRY);
        assertThat(sender.send(message)).isEqualTo(AccountMailSender.Result.ACCEPTED);
        assertThat(received).hasSize(5).containsOnly(new Request("aparta/" + message.id(), "POST", "Bearer test-token",
                json.readTree("""
                         {"from":"avisos@aparta.test","to":["comercio@aparta.test"],"subject":"APARTA | SIGNUP","text":"Código 12345678"}
                        """)));
    }

    @Test
    void invalidSuccessUnauthorizedAndRedirectAreTerminal() {
        AtomicInteger calls = new AtomicInteger();
        AtomicInteger redirected = new AtomicInteger();
        server.createContext("/emails", exchange -> {
            try (exchange) {
                switch (calls.getAndIncrement()) {
                    case 0 -> reply(exchange, 401, "{\"message\":\"synthetic-secret\"}", null);
                    case 1 -> reply(exchange, 200, "{\"id\":\"1-2-3-4-5\"}", null);
                    case 2 -> reply(exchange, 200, "", null);
                    case 3 -> reply(exchange, 409, "{\"name\":\"invalid_idempotent_request\"}", null);
                    default -> {
                        exchange.getResponseHeaders().set("Location", "/other");
                        reply(exchange, 307, "", null);
                    }
                }
            }
        });
        server.createContext("/other", exchange -> {
            try (exchange) {
                redirected.incrementAndGet();
                reply(exchange, 200, SENT, null);
            }
        });
        for (int i = 0; i < 5; i++) {
            assertThat(sender.send(message)).isEqualTo(AccountMailSender.Result.FAILED);
        }
        assertThat(redirected.get()).isZero();
    }

    @Test
    void timeoutIncludesReadingTheResponseBody() {
        server.createContext("/emails", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                TimeUnit.SECONDS.sleep(20);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        Instant start = Instant.now();
        assertThat(sender.send(message)).isEqualTo(AccountMailSender.Result.RETRY);
        assertThat(Duration.between(start, Instant.now())).isLessThan(Duration.ofSeconds(12));
    }

    private static void reply(HttpExchange exchange, int status, String body, String retryAfter) throws IOException {
        if (retryAfter != null) {
            exchange.getResponseHeaders().set("Retry-After", retryAfter);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
    }
}
