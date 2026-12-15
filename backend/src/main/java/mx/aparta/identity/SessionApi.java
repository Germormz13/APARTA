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
    private final AccountSettings accounts;

    private final IssuancePolicy issuance;

    SessionApi(Merchants merchants, AppConfig config, AccountSettings accounts, IssuancePolicy issuance) {
        this.issuance = issuance;
        this.merchants = merchants;
        this.config = config;
        this.accounts = accounts;
    }

    record Session(String name, boolean registered, boolean canCharge) {}
    record PublicConfig(String mode, String privacyUrl, String termsUrl, boolean registration,
                        boolean secureAccounts, boolean bankOnboarding, boolean bankChanges, String accountNotice,
                        String accountOrigin, boolean accountCapture) {}
    record Csrf(String headerName, String token) {}

    @GetMapping("/api/session")
    Session current(Principal principal) {
        var actor = merchants.actor(principal.getName());
        return new Session(actor.name(),
                principal instanceof org.springframework.security.core.Authentication authentication
                        && authentication.getPrincipal() instanceof AccountAccess.Owner,
                issuance.canIssue(actor));
    }

    @GetMapping("/api/auth/csrf")
    Csrf csrf(CsrfToken token) {
        return new Csrf(token.getHeaderName(), token.getToken());
    }

    @GetMapping("/api/config")
    PublicConfig settings() {
        return new PublicConfig(config.mode(), config.privacyUrl(), config.termsUrl(), accounts.registration(),
                accounts.accounts(), accounts.onboarding() && accounts.capture(), accounts.replacements() && accounts.capture(),
                accounts.noticeVersion(), accounts.origin(), accounts.capture());
    }
}
