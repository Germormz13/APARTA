package mx.aparta.identity;

import java.security.Principal;
import mx.aparta.shared.AppConfig;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SessionApi {
    private final Merchants merchants;
    private final AppConfig config;

    SessionApi(Merchants merchants, AppConfig config) {
        this.merchants = merchants;
        this.config = config;
    }

    record Session(String name) {}
    record PublicConfig(String mode, String privacyUrl, String termsUrl) {}
    record Csrf(String headerName, String token) {}

    @GetMapping("/api/session")
    Session current(Principal principal) {
        return new Session(merchants.actor(principal.getName()).name());
    }

    @GetMapping("/api/auth/csrf")
    Csrf csrf(CsrfToken token) {
        return new Csrf(token.getHeaderName(), token.getToken());
    }

    @GetMapping("/api/config")
    PublicConfig settings() {
        return new PublicConfig(config.mode(), config.privacyUrl(), config.termsUrl());
    }
}
