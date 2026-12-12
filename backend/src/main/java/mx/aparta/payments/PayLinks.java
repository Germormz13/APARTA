package mx.aparta.payments;

import java.util.Base64;
import java.util.UUID;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import mx.aparta.shared.Secrets;
import org.springframework.stereotype.Component;

@Component
class PayLinks {
    private final AppConfig config;
    private final byte[] key;

    PayLinks(AppConfig config) {
        this.config = config;
        key = Base64.getDecoder().decode(config.sessionSecret());
    }

    String hash(UUID attempt) {
        return hash(token(attempt));
    }

    String hash(String token) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) {
            throw ApiProblem.missing();
        }
        return Secrets.sha256(Secrets.utf8(token));
    }

    String url(UUID attempt) {
        return config.origin() + "/p#" + token(attempt);
    }

    private String token(UUID attempt) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Secrets.hmac(key, Secrets.utf8("aparta/pago/v1/" + attempt)));
    }
}
