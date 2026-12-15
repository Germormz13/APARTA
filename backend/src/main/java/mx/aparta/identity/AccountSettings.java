package mx.aparta.identity;

import java.net.URI;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Set;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class AccountSettings {
    enum MailMode { DISABLED, CAPTURE, RESEND }

    private static final String LOCAL_NOTICE = "aparta-rc2-local";
    private final boolean registration;
    private final boolean onboarding;
    private final boolean replacements;
    private final byte[] secret;
    private final String origin;
    private final String rpId;
    private final String noticeVersion;
    private final MailMode mailMode;
    private final String mailHost;
    private final int mailPort;
    private final String mailFrom;
    private final String resendKey;

    AccountSettings(AppConfig config, @Value("${APARTA_REGISTRATION_ENABLED:false}") boolean registration,
                    @Value("${APARTA_BANK_ONBOARDING_ENABLED:false}") boolean onboarding,
                    @Value("${APARTA_BANK_CHANGES_ENABLED:false}") boolean replacements,
                    @Value("${APARTA_ACCOUNT_SECRET:}") String secret,
                    @Value("${APARTA_RP_ID:}") String configuredRp,
                    @Value("${APARTA_ORIGIN:}") String configuredOrigin,
                    @Value("${APARTA_MAIL_MODE:disabled}") String mailMode,
                    @Value("${APARTA_MAIL_HOST:127.0.0.1}") String mailHost,
                    @Value("${APARTA_MAIL_PORT:1025}") int mailPort,
                    @Value("${server.address:127.0.0.1}") String bind,
                    @Value("${APARTA_ACCOUNT_NOTICE_VERSION:}") String configuredNotice,
                    @Value("${APARTA_MAIL_FROM:}") String mailFrom,
                    @Value("${RESEND_API_KEY:}") String resendKey) {
        this.mailMode = switch (mailMode) {
            case "disabled" -> MailMode.DISABLED;
            case "capture" -> MailMode.CAPTURE;
            case "resend" -> MailMode.RESEND;
            default -> throw invalid("APARTA_MAIL_MODE");
        };
        if (this.mailMode == MailMode.DISABLED && (registration || onboarding || replacements || !secret.isBlank())) {
            throw invalid("APARTA_MAIL_MODE");
        }
        this.secret = this.mailMode == MailMode.DISABLED ? new byte[0] : key(secret, "APARTA_ACCOUNT_SECRET");
        switch (this.mailMode) {
            case DISABLED -> {
                origin = null;
                rpId = null;
                noticeVersion = null;
            }
            case CAPTURE -> {
                origin = localOrigin(config, configuredOrigin, configuredRp, bind, mailHost, mailPort);
                rpId = "localhost";
                noticeVersion = LOCAL_NOTICE;
            }
            case RESEND -> {
                requireCloud(config, onboarding, replacements);
                origin = cloudOrigin(config.baseUrl(), "APP_BASE_URL");
                if (!origin.equals(cloudOrigin(configuredOrigin, "APARTA_ORIGIN"))) {
                    throw invalid("APARTA_ORIGIN");
                }
                rpId = URI.create(origin).getHost();
                if (!rpId.equals(configuredRp)) {
                    throw invalid("APARTA_RP_ID");
                }
                if (LOCAL_NOTICE.equals(configuredNotice) || !configuredNotice.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,39}")) {
                    throw invalid("APARTA_ACCOUNT_NOTICE_VERSION");
                }
                if (!resendKey.matches("[A-Za-z0-9._~+/=-]+")) {
                    throw invalid("RESEND_API_KEY");
                }
                noticeVersion = configuredNotice;
            }
            default -> throw invalid("APARTA_MAIL_MODE");
        }
        this.mailFrom = cloud() ? senderAddress(mailFrom) : "avisos@aparta.test";
        this.resendKey = cloud() ? resendKey : "";
        this.mailHost = mailHost;
        this.mailPort = mailPort;
        this.registration = registration;
        this.onboarding = onboarding;
        this.replacements = replacements;
    }

    private static String localOrigin(AppConfig config, String origin, String rp, String bind, String mailHost, int mailPort) {
        URI base = URI.create(config.origin());
        boolean loopback = Set.of("127.0.0.1", "::1").contains(bind);
        boolean compose = "0.0.0.0".equals(bind) && "127.0.0.1".equals(base.getHost()) && "correo".equals(mailHost);
        if (!"local".equals(config.mode()) || !(loopback || compose)) {
            throw invalid("APARTA_MAIL_MODE");
        }
        if (!Set.of("127.0.0.1", "localhost", "correo").contains(mailHost)) {
            throw invalid("APARTA_MAIL_HOST");
        }
        if (mailPort < 1 || mailPort > 65535) {
            throw invalid("APARTA_MAIL_PORT");
        }
        if (!rp.isBlank() && !"localhost".equals(rp)) {
            throw invalid("APARTA_RP_ID");
        }
        String expectedOrigin = "http://localhost" + (base.getPort() == -1 ? "" : ":" + base.getPort());
        if (base.getPort() == 0 || base.getPort() > 65535 || (!origin.isBlank() && !expectedOrigin.equals(origin))) {
            throw invalid("APARTA_ORIGIN");
        }
        return expectedOrigin;
    }

    private void requireCloud(AppConfig config, boolean onboarding, boolean replacements) {
        if ("local".equals(config.mode())) {
            throw invalid("APARTA_MODE");
        }
        if (onboarding) {
            throw invalid("APARTA_BANK_ONBOARDING_ENABLED");
        }
        if (replacements) {
            throw invalid("APARTA_BANK_CHANGES_ENABLED");
        }
        if (!config.secureCookie()) {
            throw invalid("SESSION_COOKIE_SECURE");
        }
        if (MessageDigest.isEqual(secret, key(config.sessionSecret(), "SESSION_SECRET"))) {
            throw new IllegalStateException("APARTA_ACCOUNT_SECRET y SESSION_SECRET requieren llaves distintas.");
        }
        if ("pey".equals(config.mode()) && MessageDigest.isEqual(secret, key(config.webhookSecret().substring(6), "WEBHOOK_SECRET"))) {
            throw new IllegalStateException("APARTA_ACCOUNT_SECRET y WEBHOOK_SECRET requieren llaves distintas.");
        }
        requireHttps(config.privacyUrl(), "APARTA_PRIVACY_URL");
        requireHttps(config.termsUrl(), "APARTA_TERMS_URL");
    }

    private static String cloudOrigin(String value, String field) {
        URI uri = requireHttps(value, field);
        String host = uri.getHost();
        int port = uri.getPort();
        String canonical = "https://" + host + (port == -1 ? "" : ":" + port);
        if (!host.matches("(?=.{1,253}$)[a-z0-9.-]+\\.[a-z][a-z0-9-]*") || host.endsWith(".localhost")
                || port == 443 || !canonical.equals(value)) {
            throw invalid(field);
        }
        return canonical;
    }

    private static URI requireHttps(String value, String field) {
        try {
            URI uri = URI.create(value);
            if ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getPort() != 0 && uri.getPort() <= 65535) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Report only the setting name.
        }
        throw invalid(field);
    }

    private static String senderAddress(String value) {
        try {
            return AccountCrypto.email(value);
        } catch (ApiProblem ignored) {
            throw invalid("APARTA_MAIL_FROM");
        }
    }

    private static byte[] key(String value, String field) {
        try {
            byte[] key = Base64.getDecoder().decode(value);
            if (key.length >= 32) {
                return key;
            }
        } catch (IllegalArgumentException ignored) {
            // The supplied key must not be logged.
        }
        throw new IllegalStateException(field + " requiere al menos 32 bytes en Base64.");
    }

    private static IllegalStateException invalid(String field) {
        return new IllegalStateException("Configuración de cuentas inválida en " + field + ".");
    }

    public boolean registration() { return registration; }
    public boolean onboarding() { return onboarding; }
    public boolean replacements() { return replacements; }
    public boolean accounts() { return secret.length != 0; }
    byte[] secret() { return secret.clone(); }
    String origin() { return origin; }
    String rpId() { return rpId; }
    String noticeVersion() { return noticeVersion; }
    boolean capture() { return mailMode == MailMode.CAPTURE; }
    boolean cloud() { return mailMode == MailMode.RESEND; }
    boolean mailAvailable() { return mailMode != MailMode.DISABLED; }
    MailMode mailMode() { return mailMode; }
    String mailHost() { return mailHost; }
    int mailPort() { return mailPort; }
    String mailFrom() { return mailFrom; }
    String resendKey() { return resendKey; }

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

    public void requireNotice(String version, boolean accepted) {
        if (!accepted || noticeVersion == null || !noticeVersion.equals(version)) {
            throw ApiProblem.invalid("Acepta el aviso vigente para continuar.");
        }
    }

    public void requireBank(boolean replacing) {
        if (!(replacing ? replacements : onboarding) || !capture()) {
            throw ApiProblem.missing();
        }
    }
}
