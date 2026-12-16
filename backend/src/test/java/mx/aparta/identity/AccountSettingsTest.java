package mx.aparta.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.Arrays;
import java.util.Base64;
import mx.aparta.shared.AppConfig;
import org.junit.jupiter.api.Test;

class AccountSettingsTest {
    private static final String ORIGIN = "https://aparta.example";
    private static final String RP = "aparta.example";
    private static final String KEY = key((byte) 1);
    private static final String SESSION = key((byte) 2);
    private static final String NOTICE = "aparta-cloud-v1";

    @Test
    void validHttpsCanPauseRegistrationWithoutDisablingAccountsOrMail() {
        for (boolean open : new boolean[] {true, false}) {
            var settings = cloud(cloudConfig(ORIGIN, SESSION, true), open, false, false, KEY, ORIGIN, RP, NOTICE);
            assertThat(settings.registration()).isEqualTo(open);
            assertThat(settings.accounts()).isTrue();
            assertThat(settings.mailAvailable()).isTrue();
            assertThat(settings.capture()).isFalse();
            assertThat(settings.onboarding()).isFalse();
            assertThat(settings.replacements()).isFalse();
            assertThat(settings.origin()).isEqualTo(ORIGIN);
            assertThat(settings.rpId()).isEqualTo(RP);
            assertThat(settings.noticeVersion()).isEqualTo(NOTICE);
        }
    }

    @Test
    void httpsRequiresExplicitCanonicalOriginAndExactRelyingParty() {
        AppConfig valid = cloudConfig(ORIGIN, SESSION, true);
        for (String rejected : new String[] {"", "http://aparta.example", ORIGIN + "/", ORIGIN + ":443",
                ORIGIN + "?x=1", ORIGIN + "#fragment", "https://user@aparta.example",
                "https://other.aparta.example", "https://aparta.example:99999"}) {
            assertThatIllegalStateException().isThrownBy(() -> cloud(valid, true, false, false, KEY, rejected, RP, NOTICE))
                    .withMessageContaining("APARTA_ORIGIN");
        }
        for (String rejected : new String[] {"", "example", "*.aparta.example", "other.aparta.example", RP + ":443"}) {
            assertThatIllegalStateException().isThrownBy(() -> cloud(valid, true, false, false, KEY, ORIGIN, rejected, NOTICE))
                    .withMessageContaining("APARTA_RP_ID");
        }
        for (String rejected : new String[] {ORIGIN + "/", "http://aparta.example", "https://shop.localhost"}) {
            assertThatIllegalStateException().isThrownBy(() -> cloud(cloudConfig(rejected, SESSION, true), true, false,
                    false, KEY, rejected, RP, NOTICE)).withMessageContaining("APP_BASE_URL");
        }
    }

    @Test
    void cloudRequiresIndependentKeysSecureCookiesLegalLinksAndNoBankFlags() {
        AppConfig valid = cloudConfig(ORIGIN, SESSION, true);
        assertThatIllegalStateException().isThrownBy(() -> cloud(valid, false, true, false, KEY, ORIGIN, RP, NOTICE))
                .withMessageContaining("APARTA_BANK_ONBOARDING_ENABLED");
        assertThatIllegalStateException().isThrownBy(() -> cloud(valid, false, false, true, KEY, ORIGIN, RP, NOTICE))
                .withMessageContaining("APARTA_BANK_CHANGES_ENABLED");
        assertThatIllegalStateException().isThrownBy(() -> cloud(valid, true, false, false, "YQ==", ORIGIN, RP, NOTICE))
                .withMessageContaining("APARTA_ACCOUNT_SECRET").withMessageNotContaining("YQ==");
        assertThatIllegalStateException().isThrownBy(() -> cloud(valid, true, false, false, SESSION, ORIGIN, RP, NOTICE))
                .withMessageContaining("SESSION_SECRET");
        assertThatIllegalStateException().isThrownBy(() -> cloud(cloudConfig(ORIGIN, "", true), true, false,
                false, KEY, ORIGIN, RP, NOTICE)).withMessageContaining("SESSION_SECRET");
        assertThatIllegalStateException().isThrownBy(() -> cloud(cloudConfig(ORIGIN, SESSION, false), true, false,
                false, KEY, ORIGIN, RP, NOTICE)).withMessageContaining("SESSION_COOKIE_SECURE");
        assertThatIllegalStateException().isThrownBy(() -> cloud(valid, true, false, false, KEY, ORIGIN, RP, "aparta-rc2-local"))
                .withMessageContaining("APARTA_ACCOUNT_NOTICE_VERSION");
        var insecureNotice = config("disabled", ORIGIN, SESSION, true, "http://aparta.example/privacidad");
        assertThatIllegalStateException().isThrownBy(() -> cloud(insecureNotice, true, false, false, KEY, ORIGIN, RP, NOTICE))
                .withMessageContaining("APARTA_PRIVACY_URL");
    }

    @Test
    void captureStillRequiresIsolatedComposeOrLoopbackWhileConfigOnlyNeedsNoMail() {
        var local = config("local", "http://127.0.0.1:8080", SESSION, false, "");
        var capture = new AccountSettings(local, true, true, true, KEY, "localhost", "http://localhost:8080",
                "capture", "correo", 1025, "0.0.0.0", "", "", "");
        assertThat(capture.capture()).isTrue();
        assertThat(capture.noticeVersion()).isEqualTo("aparta-rc2-local");
        assertThat(capture.origin()).isEqualTo("http://localhost:8080");
        assertThatIllegalStateException().isThrownBy(() -> new AccountSettings(local, true, false, false, KEY,
                "localhost", "", "capture", "smtp.example", 1025, "0.0.0.0", "", "", ""));
        assertThatIllegalStateException().isThrownBy(() -> new AccountSettings(local, true, false, false, KEY,
                "localhost", "http://localhost:8181", "capture", "correo", 1025, "0.0.0.0", "", "", ""))
                .withMessageContaining("APARTA_ORIGIN");
        assertThatIllegalStateException().isThrownBy(() -> new AccountSettings(cloudConfig(ORIGIN, SESSION, true),
                true, false, false, "", "", "", "disabled", "", 1025, "0.0.0.0", "", "", ""))
                .withMessageContaining("APARTA_MAIL_MODE");
        var disabled = new AccountSettings(cloudConfig(ORIGIN, SESSION, true), false, false, false, "", "",
                "", "disabled", "", 1025, "0.0.0.0", "", "", "");
        assertThat(disabled.registration()).isFalse();
        assertThat(disabled.accounts()).isFalse();
        assertThat(disabled.mailAvailable()).isFalse();
    }

    @Test
    void cloudEvenWhenPausedRequiresAValidSenderAndBearer() {
        AppConfig valid = cloudConfig(ORIGIN, SESSION, true);
        assertThatIllegalStateException().isThrownBy(() -> new AccountSettings(valid, false, false, false, KEY, RP,
                ORIGIN, "resend", "", 1025, "0.0.0.0", NOTICE, "bad sender", "test-token"))
                .withMessageContaining("APARTA_MAIL_FROM").withMessageNotContaining("bad sender");
        assertThatIllegalStateException().isThrownBy(() -> new AccountSettings(valid, false, false, false, KEY, RP,
                ORIGIN, "resend", "", 1025, "0.0.0.0", NOTICE, "avisos@aparta.example", ""))
                .withMessageContaining("RESEND_API_KEY");
    }

    @Test
    void singleMerchantLinksRequireNeitherProviderIdentifier() {
        var config = new AppConfig("pey", ORIGIN, SESSION, true, "", "", "[]", ORIGIN + "/privacidad",
                ORIGIN + "/terminos", "https://api.pey.mx", "synthetic-credential", "",
                "whsec_" + Base64.getEncoder().encodeToString(new byte[24]), 1, 100, 600);
        var policy = new IssuancePolicy(config, "true", "");
        var merchant = new Merchants.Provisioned(java.util.UUID.randomUUID(), "piloto", "Piloto", "", null);
        policy.checkConfiguredReceiver(java.util.List.of(merchant));
        String receiver = policy.merchantReceiver(null);
        assertThat(config.paymentKeyReference()).hasSize(26).doesNotContain("synthetic");
        assertThat(policy.canIssue(new Merchants.Actor(merchant.id(), "Piloto", receiver, true))).isTrue();
        assertThat(policy.canIssue(new Merchants.Actor(merchant.id(), "SELF", receiver, false))).isFalse();
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(() -> policy.checkConfiguredReceiver(java.util.List.of(merchant, merchant)));
    }

    @Test
    void pilotRegistrationAndIssuanceHaveIndependentSwitches() {
        String keyId = "00000000000000000000000001";
        String receiver = "00000000000000000000000002";
        var config = new AppConfig("pey", ORIGIN, SESSION, true, "", "", "[]", ORIGIN + "/privacidad",
                ORIGIN + "/terminos", "https://api.pey.mx", java.util.UUID.randomUUID().toString(), keyId,
                "whsec_" + Base64.getEncoder().encodeToString(new byte[24]), 1, 100000, 600);
        var self = new Merchants.Actor(java.util.UUID.randomUUID(), "SELF", receiver, false);
        var owner = new Merchants.Actor(java.util.UUID.randomUUID(), "CONFIG", receiver, true);
        var other = new Merchants.Actor(java.util.UUID.randomUUID(), "Otro CONFIG", keyId, true);
        for (var flag : java.util.List.of("true", "false")) {
            var policy = new IssuancePolicy(config, flag, keyId + "/" + receiver);
            assertThat(cloud(config, true, false, false, KEY, ORIGIN, RP, NOTICE).registration()).isTrue();
            assertThat(policy.canIssue(self)).isFalse();
            assertThat(policy.canIssue(other)).isFalse();
            assertThat(policy.canIssue(owner)).isEqualTo(Boolean.parseBoolean(flag));
            var configured = new Merchants.Provisioned(owner.id(), "piloto", "Piloto", "", receiver);
            policy.checkConfiguredReceiver(java.util.List.of(configured));
            if (policy.enabled()) {
                for (var invalid : java.util.List.of(java.util.List.<Merchants.Provisioned>of(),
                        java.util.List.of(configured, configured))) {
                    org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                            .isThrownBy(() -> policy.checkConfiguredReceiver(invalid))
                            .withMessageContaining("APARTA_MERCHANTS_JSON");
                }
            } else {
                policy.checkConfiguredReceiver(java.util.List.of());
            }
        }
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
                new IssuancePolicy(config, "yes", keyId + "/" + receiver));
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
                new IssuancePolicy(config, "true", receiver + "/" + keyId));
    }

    private static AccountSettings cloud(AppConfig config, boolean open, boolean onboarding, boolean changes,
                                         String key, String origin, String rp, String notice) {
        return new AccountSettings(config, open, onboarding, changes, key, rp, origin, "resend",
                "127.0.0.1", 1025, "0.0.0.0", notice, "avisos@aparta.example", "test-token");
    }

    private static AppConfig cloudConfig(String origin, String session, boolean secure) {
        return config("disabled", origin, session, secure, ORIGIN + "/privacidad");
    }

    private static AppConfig config(String mode, String origin, String session, boolean secure, String privacy) {
        return new AppConfig(mode, origin, session, secure, "", "", "[]", privacy, ORIGIN + "/terminos",
                "", "", "", "", 0, 0, 600);
    }

    private static String key(byte marker) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, marker);
        return Base64.getEncoder().encodeToString(bytes);
    }
}
