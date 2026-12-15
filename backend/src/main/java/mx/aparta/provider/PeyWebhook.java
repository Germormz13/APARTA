package mx.aparta.provider;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "aparta.mode", havingValue = "pey")
class PeyWebhook {
    private final PeyNotificationVerifier verifier;

    PeyWebhook(PeyNotificationVerifier verifier) {
        this.verifier = verifier;
    }

    @PostMapping(path = "/api/webhooks/pey", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void receive(HttpServletRequest request) throws IOException {
        verifier.receive(request);
    }
}
