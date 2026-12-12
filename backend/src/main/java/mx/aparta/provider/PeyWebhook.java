package mx.aparta.provider;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Clock;
import java.util.Base64;
import mx.aparta.payments.PaymentProvider.Notice;
import mx.aparta.payments.Payments;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import mx.aparta.shared.RequestGuard;
import mx.aparta.shared.Secrets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

@RestController
@ConditionalOnProperty(name = "aparta.mode", havingValue = "pey")
class PeyWebhook {
    private final byte[] key;
    private final String keyId;
    private final Clock clock;
    private final Payments payments;
    private final ObjectReader json;

    PeyWebhook(AppConfig config, Clock clock, Payments payments, ObjectMapper json) {
        key = Base64.getDecoder().decode(config.webhookSecret().substring(6));
        keyId = config.peyApiKeyId();
        this.clock = clock;
        this.payments = payments;
        this.json = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    @PostMapping(path = "/api/webhooks/pey", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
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
        if (!keyId.equals(event.path("apiKeyId").asText())) {
            throw new ApiProblem(HttpStatus.UNAUTHORIZED, "Evento no autenticado.");
        }
        if (!"codi.qr.payment_received".equals(event.path("type").asText())) {
            return;
        }
        String reference = event.path("codiQrId").asText();
        if (!PeyProvider.qrId(reference)) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "Referencia de evento inválida.");
        }
        String transaction = event.path("transactionId").asText();
        String account = event.path("bankAccountId").asText();
        payments.acceptPey(new Notice("pey_webhook", id, reference,
                AppConfig.ulid(transaction) ? transaction : null, AppConfig.ulid(account) ? account : null,
                PeyProvider.cents(event.path("amount")), PeyProvider.time(event.path("datePaid")), Secrets.sha256(body)));
    }
}
