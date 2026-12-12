package mx.aparta.provider;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import mx.aparta.payments.PaymentProvider;
import mx.aparta.shared.AppConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@Component
@ConditionalOnProperty(name = "aparta.mode", havingValue = "pey")
class PeyProvider implements PaymentProvider {
    private final AppConfig config;
    private final Clock clock;
    private final ObjectMapper json;
    private final ObjectReader reader;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    PeyProvider(AppConfig config, Clock clock, ObjectMapper json) {
        this.config = config;
        this.clock = clock;
        this.json = json;
        this.reader = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    @Override
    public Created create(Create request) {
        JsonNode account;
        try {
            account = exchange("/bank-account/" + request.bankAccount(), null);
        } catch (Uncertain failure) {
            // The request to create a charge has not been made.
            throw new Rejected();
        }
        String receiver = account.path("name").asText();
        if (!request.bankAccount().equals(account.path("id").asText())
                || !"ACTIVE".equals(account.path("codiStatus").asText())
                || receiver.isBlank() || receiver.length() > 120 || receiver.chars().anyMatch(Character::isISOControl)) {
            throw new Rejected();
        }
        JsonNode result = exchange("/codi/qr", Map.of(
                "amount", BigDecimal.valueOf(request.amountCents(), 2),
                "concept", "APARTA " + request.attempt().toString().substring(0, 8),
                "expiration", config.paySeconds(),
                "generateImage", false,
                "bankAccountId", request.bankAccount(),
                "metadata", Map.of("apartaAttempt", request.attempt().toString())));
        String reference = result.path("id").asText();
        String qr = result.path("qrString").asText();
        if (!qrId(reference) || qr.isBlank() || qr.length() > 2048) {
            throw new Uncertain();
        }
        return new Created(reference, qr, receiver, clock.instant().plusSeconds(config.paySeconds()));
    }

    @Override
    public Status query(Query request) {
        JsonNode result = exchange("/transaction/codi/qr/" + request.reference(), null);
        JsonNode items = result.path("items");
        if (!items.isArray()) {
            throw new Uncertain();
        }
        List<Notice> notices = new ArrayList<>();
        boolean clear = !result.hasNonNull("nextToken");
        JsonNode bankItems = null;
        for (JsonNode item : items) {
            String transaction = item.path("id").asText();
            if (!"PAID".equals(item.path("status").asText()) || !AppConfig.ulid(transaction)
                    || !"CODI".equals(item.path("paymentMethod").asText()) || !"MXN".equals(item.path("currency").asText())) {
                clear = false;
                continue;
            }
            if (bankItems == null) {
                bankItems = exchange("/transaction/bank-account/" + request.bankAccount(), null).path("items");
            }
            Long cents = cents(item.path("amount"));
            Instant paidAt = time(item.path("datePaid"));
            if (cents == null || paidAt == null || !bankMatches(bankItems, request, transaction, cents)) {
                // Give the official webhook or the next lookup time to settle the missing evidence.
                clear = false;
                continue;
            }
            notices.add(new Notice("pey_consulta", "txn:" + transaction, request.reference(),
                    transaction, request.bankAccount(), cents, paidAt, null));
        }
        notices.sort(Comparator.comparing(Notice::paidAt).thenComparing(Notice::transaction));
        return new Status(clear && items.isEmpty(), List.copyOf(notices));
    }

    private static boolean bankMatches(JsonNode items, Query request, String transaction, Long amount) {
        if (!items.isArray()) {
            return false;
        }
        for (JsonNode entry : items) {
            if (transaction.equals(entry.path("id").asText())
                    && request.reference().equals(entry.path("payableId").asText())
                    && "API_CODI_QR".equals(entry.path("payableType").asText())
                    && "PAID".equals(entry.path("status").asText()) && "CODI".equals(entry.path("paymentMethod").asText())
                    && "MXN".equals(entry.path("currency").asText())
                    && amount.equals(cents(entry.path("amount")))) {
                return true;
            }
        }
        return false;
    }

    private JsonNode exchange(String path, Map<String, Object> body) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(config.peyApiBaseUrl() + path))
                    .timeout(Duration.ofSeconds(10)).header("Authorization", "Bearer " + config.peyApiCredential())
                    .header("Accept", "application/json");
            if (body == null) {
                request.GET();
            } else {
                request.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            }
            HttpResponse<byte[]> response = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = response.statusCode();
            if (status == 400 || status == 401 || status == 403 || status == 404 || status == 429) {
                throw new Rejected();
            }
            if (status < 200 || status >= 300 || response.body().length > 32_768) {
                throw new Uncertain();
            }
            return reader.readTree(response.body());
        } catch (IOException | JacksonException failure) {
            throw new Uncertain();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new Uncertain();
        }
    }

    static boolean qrId(String value) {
        return value.matches("[A-Za-z0-9]{10}");
    }

    static Long cents(JsonNode node) {
        if (!node.isNumber()) {
            return null;
        }
        try {
            BigDecimal value = node.decimalValue();
            if (Math.abs((long) value.scale()) > 20 || value.precision() > 24) {
                return null;
            }
            return value.movePointRight(2).longValueExact();
        } catch (ArithmeticException failure) {
            return null;
        }
    }

    static Instant time(JsonNode node) {
        long seconds = node.isIntegralNumber() && node.canConvertToLong() ? node.longValue() : 0;
        return seconds > 0 && seconds < 4_102_444_800L ? Instant.ofEpochSecond(seconds) : null;
    }
}
