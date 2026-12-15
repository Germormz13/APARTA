package mx.aparta.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import mx.aparta.shared.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@ExtendWith(OutputCaptureExtension.class)
class AccountNoticesIT {
    private static final String ORIGIN = "https://aparta.example";
    private static final String RECIPIENT = "outbox-fixture@aparta.test";
    private static final String CODE = "14824569";
    private static final String ACCOUNT_KEY = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    private static final String SESSION_KEY = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));

    private record Row(int attempts, String status, OffsetDateTime next, String recipient, String code) {}

    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transaction;
    private final List<UUID> flows = new ArrayList<>();
    private final AccountMailSender sender = mock(AccountMailSender.class);
    private final Clock clock = mock(Clock.class);
    private final Instant start = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    private AccountNotices notices;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry props) {
        props.add("spring.datasource.url", () -> System.getenv().getOrDefault("APARTA_TEST_DB_URL",
                "jdbc:postgresql://127.0.0.1:5432/aparta_test"));
        props.add("spring.datasource.username", () -> System.getenv().getOrDefault("APARTA_TEST_DB_USER", "aparta"));
        props.add("spring.datasource.password", () -> System.getenv().getOrDefault("APARTA_TEST_DB_PASSWORD", ""));
        props.add("aparta.mode", () -> "local");
        props.add("aparta.session-secret", () -> SESSION_KEY);
        props.add("aparta.test-password", () -> "Sintética-Nube-" + UUID.randomUUID());
        props.add("aparta.second-test-password", () -> "Sintética-Nube-2-" + UUID.randomUUID());
    }

    @BeforeEach
    void atStart() {
        at(0);
        notices = dispatcher(true);
    }

    @AfterEach
    void removeFixtures() {
        flows.forEach(flow -> jdbc.sql("DELETE FROM account_outbox WHERE flow_id=:flow").param("flow", flow).update());
    }

    @Test
    void retryBackoffStopsAfterFiveAttemptsAndScrubsSecrets(CapturedOutput output) {
        UUID flow = enqueue("SIGNUP");
        when(sender.send(any())).thenReturn(AccountMailSender.Result.RETRY);
        long[] due = {0, 10, 30, 70, 150};
        for (int i = 0; i < due.length; i++) {
            at(due[i]);
            notices.dispatch();
            assertThat(row(flow).attempts()).isEqualTo(i + 1);
            if (i + 1 < due.length) {
                assertThat(row(flow).next()).isEqualTo(time(due[i + 1]));
                notices.dispatch();
                assertThat(row(flow).attempts()).isEqualTo(i + 1);
            }
        }
        assertTerminal(flow, "FAILED", 5);
        assertThat(output.getAll()).contains("event=account_notice_failure").doesNotContain(RECIPIENT, CODE);
    }

    @Test
    void retryAfterBeyondExpiryPurgesCodeAndPermanentFailureStopsImmediately() {
        UUID signup = enqueue("SIGNUP");
        when(sender.send(any())).thenReturn(new AccountMailSender.Result(AccountMailSender.Outcome.RETRY, Duration.ofMinutes(11)));
        notices.dispatch();
        assertTerminal(signup, "EXPIRED", 1);
        UUID recovery = enqueue("RECOVERY");
        when(sender.send(any())).thenReturn(AccountMailSender.Result.FAILED);
        notices.dispatch();
        assertTerminal(recovery, "FAILED", 1);
    }

    @Test
    void acceptanceBeforeRollbackReplaysTheSameOutboxMessage() {
        UUID flow = enqueue("SIGNUP");
        when(sender.send(any())).thenReturn(AccountMailSender.Result.ACCEPTED);
        transaction.executeWithoutResult(status -> {
            notices.dispatch();
            assertTerminal(flow, "DELIVERED", 1);
            status.setRollbackOnly();
        });
        assertThat(row(flow).status()).isEqualTo("PENDING");
        assertThat(row(flow).code()).isNotNull().doesNotContain(CODE);
        notices.dispatch();
        var messages = ArgumentCaptor.forClass(AccountMailSender.Message.class);
        verify(sender, times(2)).send(messages.capture());
        assertThat(messages.getAllValues().getFirst()).isEqualTo(messages.getAllValues().getLast());
        assertTerminal(flow, "DELIVERED", 1);
    }

    @Test
    void aSecondWorkerSkipsTheClaimedRowAndProcessesTheNextOne() throws Exception {
        UUID first = enqueue("SIGNUP");
        at(1);
        UUID second = enqueue("RECOVERY");
        var claim = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(sender.send(any())).thenAnswer(call -> {
            AccountMailSender.Message message = call.getArgument(0);
            if (message.subject().endsWith("SIGNUP")) {
                claim.countDown();
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
            }
            return AccountMailSender.Result.ACCEPTED;
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var firstWorker = workers.submit(notices::dispatch);
            try {
                assertThat(claim.await(10, TimeUnit.SECONDS)).isTrue();
                workers.submit(notices::dispatch).get(10, TimeUnit.SECONDS);
                assertTerminal(second, "DELIVERED", 1);
            } finally {
                release.countDown();
            }
            firstWorker.get(10, TimeUnit.SECONDS);
        }
        assertTerminal(first, "DELIVERED", 1);
        verify(sender, times(2)).send(any());
    }

    @Test
    void pausedDispatcherSendsRecoveryAndLeavesSignupUntilExpiry() {
        UUID signup = enqueue("SIGNUP");
        UUID recovery = enqueue("RECOVERY");
        when(sender.send(any())).thenReturn(AccountMailSender.Result.ACCEPTED);
        dispatcher(false).dispatch();
        assertThat(row(signup).attempts()).isZero();
        assertTerminal(recovery, "DELIVERED", 1);
        at(601);
        notices.dispatch();
        verify(sender).send(any());
    }

    private AccountNotices dispatcher(boolean registration) {
        var config = new AppConfig("disabled", ORIGIN, SESSION_KEY, true, "", "", "[]", ORIGIN + "/privacidad",
                ORIGIN + "/terminos", "", "", "", "", 0, 0, 600);
        var settings = new AccountSettings(config, registration, false, false, ACCOUNT_KEY, "aparta.example", ORIGIN,
                "resend", "", 1025, "127.0.0.1", "aparta-cloud-v1", "avisos@aparta.test", "test-token");
        return new AccountNotices(settings, new AccountCrypto(settings), jdbc, clock, transaction, sender);
    }

    private UUID enqueue(String purpose) {
        UUID flow = UUID.randomUUID();
        flows.add(flow);
        notices.deliver(RECIPIENT, flow, purpose, CODE, OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).plusMinutes(10));
        return flow;
    }

    private Row row(UUID flow) {
        return jdbc.sql("SELECT attempts,status,next_attempt_at,recipient_ciphertext,code_ciphertext FROM account_outbox WHERE flow_id=:flow")
                .param("flow", flow).query((rs, row) -> new Row(rs.getInt(1), rs.getString(2),
                        rs.getObject(3, OffsetDateTime.class), rs.getString(4), rs.getString(5))).single();
    }

    private void assertTerminal(UUID flow, String state, int attempts) {
        var row = row(flow);
        assertThat(row.status()).isEqualTo(state);
        assertThat(row.attempts()).isEqualTo(attempts);
        assertThat(row.code()).isNull();
        assertThat(row.recipient()).isNull();
    }

    private void at(long seconds) {
        when(clock.instant()).thenReturn(time(seconds).toInstant());
    }

    private OffsetDateTime time(long seconds) {
        return OffsetDateTime.ofInstant(start.plusSeconds(seconds), ZoneOffset.UTC);
    }
}
