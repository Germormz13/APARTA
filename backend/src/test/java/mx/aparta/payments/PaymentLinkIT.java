package mx.aparta.payments;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import mx.aparta.identity.IssuancePolicy;
import mx.aparta.identity.Merchants;
import mx.aparta.orders.Orders;
import mx.aparta.shared.ApiProblem;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
class PaymentLinkIT {
    private static final UUID OWNER = UUID.randomUUID();
    private static final String BANK = "00000000000000000000000001";
    private static final String KEY = "00000000000000000000000002";
    private static final String LINK = "00000000000000000000000003";
    private static final String TX = "00000000000000000000000004";
    private static final String SCHEMA = "pilot_" + UUID.randomUUID().toString().replace("-", "");
    private static final String MERCHANT = """
            [{"id":"%s","login":"piloto","displayName":"Prueba","passwordHash":"%s","bankAccount":"%s"}]
            """.formatted(OWNER, new BCryptPasswordEncoder(12).encode(UUID.randomUUID().toString()), BANK);
    @Autowired Payments payments;
    @Autowired PaymentStore store;
    @Autowired LinkInbox inbox;
    @Autowired Orders orders;
    @Autowired Merchants merchants;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate tx;
    @MockitoBean(name = "peyProvider") PaymentProvider provider;
    @MockitoSpyBean IssuancePolicy issuance;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry props) {
        String url = System.getenv().getOrDefault("APARTA_TEST_DB_URL", "jdbc:postgresql://127.0.0.1:5432/aparta_test");
        props.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        props.add("spring.flyway.schemas", () -> SCHEMA);
        props.add("spring.datasource.username", () -> System.getenv().getOrDefault("APARTA_TEST_DB_USER", "aparta"));
        props.add("spring.datasource.password", () -> System.getenv().getOrDefault("APARTA_TEST_DB_PASSWORD", ""));
        props.add("aparta.mode", () -> "pey");
        props.add("aparta.base-url", () -> "https://aparta.test");
        props.add("aparta.secure-cookie", () -> "true");
        props.add("aparta.session-secret", PaymentLinkIT::secret);
        props.add("aparta.privacy-url", () -> "https://aparta.test/privacidad");
        props.add("aparta.terms-url", () -> "https://aparta.test/terminos");
        props.add("aparta.pey-api-credential", PaymentLinkIT::secret);
        props.add("aparta.pey-api-key-id", () -> KEY);
        props.add("aparta.webhook-secret", () -> "whsec_" + secret());
        props.add("aparta.pey-min-cents", () -> "1");
        props.add("aparta.pey-max-cents", () -> "100000");
        props.add("aparta.merchants", () -> MERCHANT);
        props.add("PEY_VERIFIED_RECEIVER_BINDING", () -> KEY + "/" + BANK);
        props.add("APARTA_PAYMENTS_ISSUANCE_ENABLED", () -> "true");
        props.add("APARTA_LINK_SWEEP_MS", () -> "3600000");
    }

    private static String secret() {
        return Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    }

    @Test
    void recoversLostResponseAndCreditsOnceDuringPause() throws Exception {
        var owner = merchants.actor(OWNER.toString());
        UUID order = orders.create(OWNER, UUID.randomUUID(), "Pedido piloto", 50000, 15000).id();
        UUID key = UUID.randomUUID();
        when(provider.create(any())).thenThrow(new PaymentProvider.Uncertain());
        assertThatThrownBy(() -> payments.issue(owner, order, PaymentType.ANTICIPO, 15000L, key)).isInstanceOf(ApiProblem.class);
        var attempt = store.byOrder(order).getFirst();
        assertThat(attempt.status()).isEqualTo(PaymentStatus.INCIERTO);
        assertThatThrownBy(() -> payments.issue(owner, order, PaymentType.ANTICIPO, null, key)).isInstanceOf(ApiProblem.class);
        assertThatThrownBy(() -> payments.issue(owner, order, PaymentType.ANTICIPO, 15000L, UUID.randomUUID())).isInstanceOf(ApiProblem.class);
        doReturn(false).when(issuance).enabled();
        assertThat(payments.issue(owner, order, PaymentType.ANTICIPO, 15000L, key).id()).isEqualTo(attempt.id());
        verify(provider, times(1)).create(any());

        when(provider.query(any())).thenReturn(new PaymentProvider.Status(false, List.of()));
        inbox.receive("recover", "a".repeat(64), attempt.id(), LINK, null, true);
        inbox.drain();
        assertThat(store.get(attempt.id()).reference()).isEqualTo(LINK);
        var notice = new PaymentProvider.Notice("pey_consulta", attempt.id() + ":" + TX, LINK, TX, BANK, 15000L, Instant.now(), null);
        when(provider.query(any())).thenReturn(new PaymentProvider.Status(false, List.of(notice)));
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            payments.reconcile(owner, order, attempt.id());
            throw new IllegalStateException("Fallo de prueba antes del commit");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(payments.income(order)).isZero();

        inbox.receive("paid-a", "b".repeat(64), attempt.id(), LINK, TX, true);
        inbox.receive("paid-a", "b".repeat(64), attempt.id(), LINK, TX, true);
        inbox.receive("paid-b", "c".repeat(64), attempt.id(), LINK, TX, true);
        CyclicBarrier start = new CyclicBarrier(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var jobs = List.of(inbox::drain, inbox::drain, (Runnable) () -> payments.reconcile(owner, order, attempt.id()));
            var futures = jobs.stream().map(job -> pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                job.run();
                return true;
            })).toList();
            for (var future : futures) assertThat(future.get(20, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(store.get(attempt.id()).status()).isEqualTo(PaymentStatus.CONFIRMADO);
        assertThat(orders.get(order).totalCents() - payments.income(order)).isEqualTo(35000);
        assertThat(jdbc.sql("SELECT count(*) FROM payment_credits WHERE transaction_ref=:tx")
                .param("tx", TX).query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM audit_events WHERE attempt_id=:id AND action='PAGO_ACREDITADO'")
                .param("id", attempt.id()).query(Integer.class).single()).isOne();
        assertThatThrownBy(() -> payments.issue(owner, order, PaymentType.SALDO, null, UUID.randomUUID()))
                .isInstanceOf(ApiProblem.class);
    }
}
