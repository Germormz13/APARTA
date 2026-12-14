package mx.aparta.identity;

import java.net.URI;
import java.util.Base64;
import java.util.Set;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class AccountSettings {
    public static final String NOTICE = "aparta-rc2-local";
    private final boolean registration;
    private final boolean onboarding;
    private final boolean replacements;
    private final byte[] secret;
    private final String origin;
    private final String rpId;
    private final String mailHost;
    private final int mailPort;
    private final boolean capture;

    AccountSettings(AppConfig config, @Value("${APARTA_REGISTRATION_ENABLED:false}") boolean registration,
                    @Value("${APARTA_BANK_ONBOARDING_ENABLED:false}") boolean onboarding,
                    @Value("${APARTA_BANK_CHANGES_ENABLED:false}") boolean replacements,
                    @Value("${APARTA_ACCOUNT_SECRET:}") String secret,
                    @Value("${APARTA_RP_ID:localhost}") String configuredRp,
                    @Value("${APARTA_ORIGIN:}") String configuredOrigin,
                    @Value("${APARTA_MAIL_MODE:disabled}") String mailMode,
                    @Value("${APARTA_MAIL_HOST:127.0.0.1}") String mailHost,
                    @Value("${APARTA_MAIL_PORT:1025}") int mailPort,
                    @Value("${server.address:127.0.0.1}") String bind) {
        URI base = URI.create(config.origin());
        boolean isolated = "local".equals(config.mode()) && (Set.of("127.0.0.1", "::1").contains(bind)
                || ("0.0.0.0".equals(bind) && "127.0.0.1".equals(base.getHost()) && "correo".equals(mailHost)));
        boolean enabled = registration || onboarding || replacements;
        this.capture = "capture".equals(mailMode);
        this.origin = configuredOrigin.isBlank() ? "http://localhost" + (base.getPort() == -1 ? "" : ":" + base.getPort())
                : configuredOrigin;
        this.rpId = URI.create(origin).getHost();
        if ((!isolated && (!secret.isBlank() || enabled || capture))
                || ((enabled || capture) && (secret.isBlank() || !capture))) {
            throw new IllegalStateException("El registro requiere un entorno sintético aislado y llaves separadas.");
        }
        if (!secret.isBlank() && (!origin.matches("http://localhost(?::[0-9]{1,5})?")
                || !"localhost".equals(configuredRp) || URI.create(origin).getPort() != base.getPort())) {
            throw new IllegalStateException("Usa APARTA_ORIGIN en localhost con el mismo puerto y APARTA_RP_ID=localhost.");
        }
        if (!Set.of("disabled", "capture").contains(mailMode) || (capture
                && (!Set.of("127.0.0.1", "localhost", "correo").contains(mailHost) || mailPort < 1 || mailPort > 65535))) {
            throw new IllegalStateException("El correo del piloto requiere un buzón de captura local.");
        }
        this.mailHost = mailHost;
        this.mailPort = mailPort;
        this.registration = registration;
        this.onboarding = onboarding;
        this.replacements = replacements;
        this.secret = key(secret);
    }

    private static byte[] key(String value) {
        if (value.isBlank()) {
            return new byte[0];
        }
        try {
            byte[] key = Base64.getDecoder().decode(value);
            if (key.length >= 32) {
                return key;
            }
        } catch (IllegalArgumentException ignored) {
            // The supplied key must not be logged.
        }
        throw new IllegalStateException("Las llaves de cuentas requieren al menos 32 bytes en Base64.");
    }

    public boolean registration() { return registration; }
    public boolean onboarding() { return onboarding; }
    public boolean replacements() { return replacements; }
    public boolean accounts() { return secret.length != 0; }
    byte[] secret() { return secret.clone(); }
    String origin() { return origin; }
    String rpId() { return rpId; }
    boolean capture() { return capture; }
    String mailHost() { return mailHost; }
    int mailPort() { return mailPort; }

    void requireAccounts() {
        if (!accounts()) {
            throw ApiProblem.missing();
        }
    }

    void requireRegistration() {
        if (!registration) {
            throw ApiProblem.missing();
        }
    }

    public void requireBank(boolean replacing) {
        if (!(replacing ? replacements : onboarding) || !capture) {
            throw ApiProblem.missing();
        }
    }
}
