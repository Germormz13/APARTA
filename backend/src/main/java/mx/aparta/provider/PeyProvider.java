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
    private final String receiverBinding;
    private final ObjectMapper json;
    private final ObjectReader reader;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    PeyProvider(AppConfig config, Clock clock, ObjectMapper json,
                @org.springframework.beans.factory.annotation.Value("${PEY_VERIFIED_RECEIVER_BINDING:}") String receiverBinding) {
        this.receiverBinding = receiverBinding;
        this.config = config;
        this.clock = clock;
        this.json = json;
        this.reader = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    @Override
    public Created create(Create request) {
        if (!bound(config.peyApiKeyId(), request.bankAccount())) {
            throw new Rejected();
        }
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
        JsonNode result = exchange("/payment-link/create", Map.of(
                "amount", BigDecimal.valueOf(request.amountCents(), 2),
                "successUrl", request.returnUrl(), "backUrl", request.returnUrl(),
                "hasTip", false, "isMultiplePayments", false,
                "clientReferenceId", request.attempt().toString()));
        String reference = result.path("id").asText();
        String url = result.path("url").asText();
        if (!AppConfig.ulid(reference) || !("https://app.pey.mx/payment-link/" + reference).equals(url)) {
            throw new Uncertain();
        }
        return new Checkout(reference, url, receiver, clock.instant().plusSeconds(config.paySeconds()));
    }

    @Override
    public Status query(Query request) {
        if (!AppConfig.ulid(request.reference()) || !bound(request.keyId(), request.bankAccount())) {
            throw new Discrepancy();
        }
        JsonNode link = exchange("/payment-link/" + request.reference(), null);
        if (!request.reference().equals(link.path("id").asText())
                || !request.attempt().toString().equals(link.path("clientReferenceId").asText())
                || !Long.valueOf(request.amountCents()).equals(cents(link.path("amount")))
                || !link.path("hasTip").isBoolean() || link.path("hasTip").booleanValue()
                || !link.path("isMultiplePayments").isBoolean() || link.path("isMultiplePayments").booleanValue()
                || !request.returnUrl().equals(link.path("successUrl").asText())
                || !request.returnUrl().equals(link.path("backUrl").asText())) {
            throw new Discrepancy();
        }
        JsonNode items = link.path("transactions");
        String state = link.path("status").asText();
        if (!items.isArray() || !link.path("transactionCount").isIntegralNumber()
                || link.path("transactionCount").asLong() != items.size()) {
            throw new Discrepancy();
        }
        if (items.isEmpty() && !offersCodi(link.path("paymentMethods"))) {
            throw new Discrepancy();
        }
        if (items.isEmpty() && ("PENDING".equals(state) || "PROCESSING".equals(state))) {
            return new Status(false, List.of());
        }
        if (!"PAID".equals(state) || items.size() != 1 || !Long.valueOf(0).equals(cents(link.path("remainingAmount")))) {
            throw new Discrepancy();
        }
        JsonNode item = items.get(0);
        String transaction = item.path("transactionId").asText();
        if (!AppConfig.ulid(transaction) || !matchesAmount(item, request.amountCents())
                || !"CODI".equals(item.path("paymentMethod").asText())) {
            throw new Discrepancy();
        }
        JsonNode detail = exchange("/transaction/" + transaction, null);
        Instant paid = time(detail.path("datePaid"));
        if (!settled(detail, request, transaction) || paid == null || !paid.equals(time(item.path("datePaid")))
                || !receiverMatches(request, transaction)) {
            throw new Discrepancy();
        }
        Notice verified = new Notice("pey_consulta", request.attempt() + ":" + transaction, request.reference(),
                transaction, request.bankAccount(), request.amountCents(), paid, null);
        return new Status(false, List.of(verified));
    }

    private static boolean offersCodi(JsonNode methods) {
        if (methods.isArray()) {
            for (JsonNode method : methods) {
                if ("CODI".equals(method.asText())) return true;
            }
        }
        return false;
    }

    private boolean receiverMatches(Query request, String transaction) {
        String path = "/transaction/api-key";
        for (int page = 0; page < 5; page++) {
            JsonNode response = exchange(path, null);
            JsonNode entries = response.path("items");
            if (!entries.isArray()) {
                return false;
            }
            for (JsonNode entry : entries) {
                if (settled(entry, request, transaction)) {
                    return true;
                }
            }
            if (!response.hasNonNull("nextToken")) {
                break;
            }
            String token = response.path("nextToken").asText();
            if (token.isBlank() || token.length() > 2048) {
                break;
            }
            path = "/transaction/api-key?nextToken=" + java.net.URLEncoder.encode(token, java.nio.charset.StandardCharsets.UTF_8);
        }
        return false;
    }

    private boolean bound(String keyId, String account) {
        return config.peyApiKeyId().equals(keyId) && AppConfig.ulid(account)
                && receiverBinding.equals(keyId + "/" + account);
    }

    private static boolean settled(JsonNode entry, Query request, String transaction) {
        return transaction.equals(entry.path("id").asText()) && request.reference().equals(entry.path("payableId").asText())
                && "PAYMENT_LINK".equals(entry.path("payableType").asText()) && "PAID".equals(entry.path("status").asText())
                && "CODI".equals(entry.path("paymentMethod").asText()) && "MXN".equals(entry.path("currency").asText())
                && matchesAmount(entry, request.amountCents());
    }

    private static boolean matchesAmount(JsonNode item, long amount) {
        JsonNode parts = item.path("amountBreakdown");
        Long fee = parts.has("fee") ? cents(parts.path("fee")) : Long.valueOf(0);
        Long total = cents(item.path("amount"));
        return Long.valueOf(amount).equals(cents(parts.path("base")))
                && (!parts.has("tip") || Long.valueOf(0).equals(cents(parts.path("tip"))))
                && fee != null && fee >= 0 && total != null && total >= amount && total - amount == fee;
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
            if (status == 401 || status == 403 || (body == null && status >= 300 && status < 500
                    && status != 408 && status != 429)) {
                throw new Rejected();
            }
            if (status != 200 || response.body().length > 262_144) {
                throw new Uncertain();
            }
            JsonNode parsed = reader.readTree(response.body());
            if (parsed == null || !parsed.isObject()) throw new Uncertain();
            return parsed;
        } catch (IOException | JacksonException failure) {
            throw new Uncertain();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new Uncertain();
        }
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
