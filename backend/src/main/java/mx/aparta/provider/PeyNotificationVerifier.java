package mx.aparta.provider;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Clock;
import java.util.Base64;
import java.util.UUID;
import mx.aparta.payments.LinkInbox;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import mx.aparta.shared.RequestGuard;
import mx.aparta.shared.Secrets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@org.springframework.stereotype.Component
@ConditionalOnProperty(name = "aparta.mode", havingValue = "pey")
class PeyNotificationVerifier {
    private final byte[] key;
    private final String keyId;
    private final Clock clock;
    private final LinkInbox inbox;
    private final ObjectReader json;

    PeyNotificationVerifier(AppConfig config, Clock clock, LinkInbox inbox, ObjectMapper json) {
        key = Base64.getDecoder().decode(config.webhookSecret().substring(6));
        keyId = config.peyApiKeyId();
        this.clock = clock;
        this.inbox = inbox;
        this.json = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    void receive(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(RequestGuard.BODY_LIMIT + 1);
        if (body.length > RequestGuard.BODY_LIMIT) {
            throw new ApiProblem(HttpStatus.PAYLOAD_TOO_LARGE, "Tamaño de evento inválido.");
        }
        String id = request.getHeader("webhook-id");
        if (!StandardSignature.valid(key, id, request.getHeader("webhook-timestamp"),
                request.getHeader("webhook-signature"), body, clock.instant())) {
            throw new ApiProblem(HttpStatus.UNAUTHORIZED, "Evento no autenticado.");
        }
        JsonNode event;
        try {
            event = json.readTree(body);
        } catch (JacksonException failure) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "Formato de evento inválido.");
        }
        if (event == null || !event.isObject() || !keyId.equals(event.path("apiKeyId").asText())) {
            throw new ApiProblem(HttpStatus.UNAUTHORIZED, "Evento no autenticado.");
        }
        if (!"payment_link.status_updated".equals(event.path("type").asText())) {
            return;
        }
        String reference = event.path("paymentLinkId").asText();
        String client = event.path("clientReferenceId").asText();
        if (!AppConfig.ulid(reference) || !client.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "Referencia de evento inválida.");
        }
        String state = event.path("status").asText();
        JsonNode items = event.path("transactions");
        boolean paid = "paid".equals(state);
        String expected = paid && items.isArray() && items.size() == 1
                ? items.get(0).path("transactionId").asText() : null;
        boolean consistent = paid ? AppConfig.ulid(expected)
                : ("pending".equals(state) || "processing".equals(state)) && items.isArray() && items.isEmpty();
        inbox.receive(id, Secrets.sha256(body), UUID.fromString(client), reference,
                consistent ? expected : null, consistent);
    }
}
