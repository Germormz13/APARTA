package mx.aparta.shared;

import java.net.URI;
import java.util.Base64;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("aparta")
public record AppConfig(String mode, String baseUrl, String sessionSecret, boolean secureCookie,
                        String testPassword, String secondTestPassword, String merchants,
                        String privacyUrl, String termsUrl, String peyApiBaseUrl,
                        String peyApiCredential, String peyApiKeyId, String webhookSecret,
                        long peyMinCents, long peyMaxCents, int paySeconds) {
    public AppConfig {
        URI origin = baseUri(baseUrl);
        boolean localHost = Set.of("127.0.0.1", "localhost", "[::1]").contains(
                origin.getHost() == null ? "" : origin.getHost());
        if (!Set.of("local", "pey", "disabled").contains(mode)) {
            throw new IllegalArgumentException("APARTA_MODE inválido");
        }
        if (origin.getHost() == null || !Set.of("http", "https").contains(origin.getScheme())
                || origin.getUserInfo() != null || origin.getRawQuery() != null || origin.getFragment() != null
                || !Set.of("", "/").contains(origin.getPath())
                || ("local".equals(mode) && !localHost)) {
            throw new IllegalArgumentException("APP_BASE_URL inválido");
        }
        if (paySeconds < 360 || paySeconds > 3600) {
            throw new IllegalArgumentException("APARTA_PAY_SECONDS debe estar entre 360 y 3600");
        }
        if (!"disabled".equals(mode) || !sessionSecret.isBlank()) {
            requireKey(sessionSecret, "SESSION_SECRET");
        }
        if ("pey".equals(mode)) {
            if (!https(baseUrl) || !secureCookie || localHost || !https(privacyUrl) || !https(termsUrl)
                    || peyMinCents < 1 || peyMaxCents < peyMinCents || peyMaxCents > 100_000_000) {
                throw new IllegalArgumentException("Revisa APP_BASE_URL, SESSION_COOKIE_SECURE, APARTA_PRIVACY_URL, "
                        + "APARTA_TERMS_URL y los límites PEY_MIN_CENTS/PEY_MAX_CENTS");
            }
            if (!"https://api.pey.mx".equals(peyApiBaseUrl)) {
                throw new IllegalArgumentException("PEY_API_BASE_URL debe ser https://api.pey.mx");
            }
            if (peyApiCredential.isBlank()) {
                throw new IllegalArgumentException("Falta PEY_API_CREDENTIAL");
            }
            if (!peyApiKeyId.isEmpty() && !ulid(peyApiKeyId)) {
                throw new IllegalArgumentException("PEY_API_KEY_ID requiere el ULID de la credencial de pey");
            }
            if (java.security.MessageDigest.isEqual(decodeWebhookKey(webhookSecret),
                    Base64.getDecoder().decode(sessionSecret))) {
                throw new IllegalArgumentException("WEBHOOK_SECRET y SESSION_SECRET requieren llaves distintas");
            }
        }
    }

    public String origin() {
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }

    // V3 reserves 26 characters for the credential reference. Keep legacy references readable.
    public String paymentKeyReference() {
        if (!peyApiKeyId.isEmpty() || peyApiCredential.isEmpty()) return peyApiKeyId;
        return "k:" + Secrets.sha256(Secrets.utf8(peyApiCredential)).substring(0, 24);
    }

    public String linkReceiver(String binding) {
        if (binding.isEmpty()) return "pey-link:" + paymentKeyReference();
        String prefix = peyApiKeyId + "/";
        if (!ulid(peyApiKeyId) || !binding.startsWith(prefix) || !ulid(binding.substring(prefix.length()))) {
            throw new IllegalArgumentException("Revisa la vinculación heredada PEY_VERIFIED_RECEIVER_BINDING");
        }
        return binding.substring(prefix.length());
    }

    public static boolean ulid(String value) {
        return value != null && value.matches("[0-7][0-9A-HJKMNP-TV-Z]{25}");
    }

    public byte[] webhookSigningKey() {
        return decodeWebhookKey(webhookSecret);
    }

    private static byte[] decodeWebhookKey(String value) {
        if (value != null && value.startsWith("whsec_")) {
            try {
                byte[] key = Base64.getDecoder().decode(value.substring(6));
                if (key.length >= 24 && key.length <= 64) {
                    return key;
                }
            } catch (IllegalArgumentException ignored) {
                // Report the required format without including secret material.
            }
        }
        throw new IllegalArgumentException("WEBHOOK_SECRET requiere whsec_ y entre 24 y 64 bytes en Base64");
    }

    private static URI baseUri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException ignored) {
            throw new IllegalArgumentException("APP_BASE_URL inválido");
        }
    }

    private static boolean https(String value) {
        if (value.isBlank()) {
            return false;
        }
        URI uri = URI.create(value);
        return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
    }

    private static void requireKey(String value, String name) {
        try {
            if (Base64.getDecoder().decode(value).length >= 32) {
                return;
            }
        } catch (IllegalArgumentException ignored) {
            // Report the field name without the supplied value.
        }
        throw new IllegalArgumentException(name + " requiere al menos 32 bytes codificados en Base64");
    }
}
