package mx.aparta.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import mx.aparta.identity.AccountProofs.Destination;
import mx.aparta.identity.AccountProofs.Purpose;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@SpringBootTest
class AccountProofsIT {
    private static final String KEY = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    private static final String SESSION = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    @Autowired AccountProofs proofs;
    @MockitoBean AccountNotices notices;
    @MockitoSpyBean Clock clock;

    @DynamicPropertySource
    static void runtime(DynamicPropertyRegistry props) {
        props.add("spring.datasource.url", () -> System.getenv().getOrDefault("APARTA_TEST_DB_URL",
                "jdbc:postgresql://127.0.0.1:5432/aparta_test"));
        props.add("spring.datasource.username", () -> System.getenv().getOrDefault("APARTA_TEST_DB_USER", "aparta"));
        props.add("spring.datasource.password", () -> System.getenv().getOrDefault("APARTA_TEST_DB_PASSWORD", ""));
        props.add("aparta.mode", () -> "local");
        props.add("aparta.session-secret", () -> SESSION);
        props.add("aparta.test-password", () -> UUID.randomUUID().toString());
        props.add("aparta.second-test-password", () -> UUID.randomUUID().toString());
        props.add("APARTA_ACCOUNT_SECRET", () -> KEY);
        props.add("APARTA_MAIL_MODE", () -> "capture");
    }

    @Test
    void cp02ResendExpiryAndOneUse() {
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Destination target = new Destination(UUID.randomUUID(), Purpose.SIGNUP, UUID.randomUUID() + "@aparta.test");
        String ip = UUID.randomUUID().toString();
        at(start);
        assertThat(proofs.send(target, ip)).isTrue();
        at(start.plusSeconds(59));
        assertThat(proofs.send(target, ip)).isFalse();
        at(start.plusSeconds(60));
        assertThat(proofs.send(target, ip)).isTrue();
        var codes = ArgumentCaptor.forClass(String.class);
        verify(notices, times(2)).deliver(eq(target.email()), eq(target.flow()), eq("SIGNUP"), codes.capture(), any());
        String old = codes.getAllValues().getFirst();
        String current = codes.getValue();
        assertThat(proofs.verify(target, old)).isFalse();
        at(start.plusSeconds(660));
        assertThat(proofs.verify(target, current)).isFalse();
        assertThat(proofs.send(target, ip)).isTrue();
        var third = ArgumentCaptor.forClass(String.class);
        verify(notices, times(3)).deliver(eq(target.email()), eq(target.flow()), eq("SIGNUP"), third.capture(), any());
        assertThat(proofs.send(target, ip)).isFalse();
        Destination wrongPurpose = new Destination(target.flow(), Purpose.RECOVERY, target.email());
        assertThat(proofs.verify(wrongPurpose, third.getValue())).isFalse();
        assertThat(proofs.verify(target, third.getValue())).isTrue();
        assertThat(proofs.verify(target, third.getValue())).isFalse();
    }

    @Test
    void cp02FiveFailuresExhaustTheChallenge() {
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Destination target = new Destination(UUID.randomUUID(), Purpose.SIGNUP, UUID.randomUUID() + "@aparta.test");
        String ip = UUID.randomUUID().toString();
        at(start);
        assertThat(proofs.send(target, ip)).isTrue();
        var correct = ArgumentCaptor.forClass(String.class);
        verify(notices).deliver(eq(target.email()), eq(target.flow()), eq("SIGNUP"), correct.capture(), any());
        String wrong = "00000000".equals(correct.getValue()) ? "11111111" : "00000000";
        for (int i = 0; i < 5; i++) {
            assertThat(proofs.verify(target, wrong)).isFalse();
        }
        at(start.plusSeconds(60));
        assertThat(proofs.verify(target, correct.getValue())).isFalse();
        assertThat(proofs.send(target, ip)).isFalse();
    }

    @Test
    void cp05LimitsTheSameIpAcrossRecipients() {
        Instant start = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        String ip = UUID.randomUUID().toString();
        at(start);
        for (int i = 0; i < 20; i++) {
            Destination destination = new Destination(UUID.randomUUID(), Purpose.SIGNUP, UUID.randomUUID() + "@aparta.test");
            assertThat(proofs.send(destination, ip)).isTrue();
        }
        var next = new Destination(UUID.randomUUID(), Purpose.SIGNUP, UUID.randomUUID() + "@aparta.test");
        assertThat(proofs.send(next, ip)).isFalse();
        at(start.plusSeconds(3600));
        assertThat(proofs.send(next, ip)).isTrue();
    }

    private void at(Instant instant) {
        doReturn(instant).when(clock).instant();
    }
}
