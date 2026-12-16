package mx.aparta.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import mx.aparta.provider.LocalProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class PaymentFlowIT {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String FIRST = secret();
    private static final String SECOND = secret();
    private static final AtomicInteger LOGIN_ADDRESS = new AtomicInteger();
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;
    @Autowired Clock clock;
    @Autowired PaymentStore store;
    @Autowired PaymentTransactions transactions;
    @MockitoSpyBean LocalProvider provider;

    @DynamicPropertySource
    static void runtime(DynamicPropertyRegistry props) {
        props.add("spring.datasource.url", () -> System.getenv().getOrDefault("APARTA_TEST_DB_URL",
                "jdbc:postgresql://127.0.0.1:5432/aparta_test"));
        props.add("spring.datasource.username", () -> System.getenv().getOrDefault("APARTA_TEST_DB_USER", "aparta"));
        props.add("spring.datasource.password", () -> System.getenv().getOrDefault("APARTA_TEST_DB_PASSWORD", ""));
        props.add("APARTA_PAYMENTS_ISSUANCE_ENABLED", () -> "true");
        props.add("aparta.mode", () -> "local");
        props.add("aparta.session-secret", PaymentFlowIT::secret);
        props.add("aparta.test-password", () -> FIRST);
        props.add("aparta.second-test-password", () -> SECOND);
    }

    @Test
    void cp01AndCp10OnlyOwnerSeesOrdersAndConfirmedIncome() throws Exception {
        MockHttpSession owner = login("mariana", FIRST);
        MockHttpSession other = login("alex", SECOND);
        long before = dashboard(owner).path("incomeCents").asLong();
        long otherBefore = dashboard(other).path("incomeCents").asLong();
        UUID id = create(owner, UUID.randomUUID(), "Pedido propio", false);
        mvc.perform(get("/api/orders/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/orders/" + id).session(other)).andExpect(status().isNotFound());
        issue(other, id, "ANTICIPO", UUID.randomUUID()).andExpect(status().isNotFound());
        mvc.perform(post("/api/orders/{id}/cancel", id).session(other).with(csrf())).andExpect(status().isNotFound());
        UUID attempt = issueId(owner, id);
        assertThat(dashboard(owner).path("incomeCents").asLong()).isEqualTo(before);
        transactions.confirm("local", notice(attempt, "owner", UUID.randomUUID().toString(), 60_000, null));
        assertThat(dashboard(owner).path("incomeCents").asLong()).isEqualTo(before + 60_000);
        assertThat(dashboard(other).path("incomeCents").asLong()).isEqualTo(otherBefore);
        assertThat(dashboard(other).toString()).doesNotContain(id.toString());
        mvc.perform(get("/api/dashboard").session(other).param("from", "2026-12-12").param("to", "2026-12-11"))
                .andExpect(status().isUnprocessableEntity());
        mvc.perform(post("/api/auth/logout").session(other).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(get("/api/session")).andExpect(status().isUnauthorized());
    }

    @Test
    void cp02AndCp03OrderLinkAndPublicPrivacy() throws Exception {
        MockHttpSession owner = login("mariana", FIRST);
        UUID key = UUID.randomUUID();
        UUID id = create(owner, key, "Pastel de prueba", true);
        assertThat(create(owner, key, "Pastel de prueba", true)).isEqualTo(id);
        order(owner, key, "Otro concepto", false).andExpect(status().isConflict());
        mvc.perform(post("/api/orders").session(owner).header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content(orderBody("Sin CSRF", false)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/orders/" + id).session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.order.advanceCents").value(60_000))
                .andExpect(jsonPath("$.order.balanceCents").value(120_000));
        issue(owner, id, "SALDO", UUID.randomUUID()).andExpect(status().isConflict());
        UUID paymentKey = UUID.randomUUID();
        JsonNode payment = body(issue(owner, id, "ANTICIPO", paymentKey).andExpect(status().isCreated()));
        assertThat(body(issue(owner, id, "ANTICIPO", paymentKey).andExpect(status().isCreated())).path("id"))
                .isEqualTo(payment.path("id"));
        issue(owner, id, "ANTICIPO", UUID.randomUUID()).andExpect(status().isConflict());
        String publicPath = path(payment);
        mvc.perform(get(publicPath)).andExpect(status().isOk())
                .andExpect(jsonPath("$.amountCents").value(60_000))
                .andExpect(jsonPath("$.recipient").value("Taller Mariana (prueba)"))
                .andExpect(jsonPath("$.receipt").isEmpty())
                .andExpect(jsonPath("$.account").doesNotExist())
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(store.get(UUID.fromString(payment.path("id").asText())).reference()).startsWith("test-");
        String savedHash = jdbc.sql("SELECT public_token_hash FROM payment_attempts WHERE id=:id")
                .param("id", UUID.fromString(payment.path("id").asText())).query(String.class).single();
        assertThat(savedHash).hasSize(64).isNotEqualTo(publicPath.substring(publicPath.lastIndexOf('/') + 1));
        mvc.perform(get("/api/public/otra")).andExpect(status().isNotFound());
        mvc.perform(post("/api/orders/{id}/cancel", id).session(owner).with(csrf())).andExpect(status().isConflict());
    }

    @Test
    void cp05ConcurrentEventsAndLedgerAreIdempotent() throws Exception {
        MockHttpSession owner = login("mariana", FIRST);
        UUID orderId = create(owner, UUID.randomUUID(), "Prueba concurrente", false);
        UUID key = UUID.randomUUID();
        ExecutorService workers = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> issues = new java.util.ArrayList<>();
            for (int index = 0; index < 6; index++) {
                issues.add(workers.submit(() -> {
                    start.await();
                    return issue(owner, orderId, "ANTICIPO", key).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (Future<Integer> request : issues) assertThat(request.get(20, TimeUnit.SECONDS)).isEqualTo(201);
            assertThat(store.byOrder(orderId)).hasSize(1);
            UUID id = store.byOrder(orderId).getFirst().id();
            String transaction = UUID.randomUUID().toString();
            CountDownLatch delivery = new CountDownLatch(1);
            List<Future<?>> callbacks = new java.util.ArrayList<>();
            for (int index = 0; index < 8; index++) {
                int deliveryNumber = index;
                callbacks.add(workers.submit(() -> {
                    delivery.await();
                    transactions.confirm("local", notice(id, "event-" + deliveryNumber % 2, transaction, 60_000, null));
                    return null;
                }));
            }
            delivery.countDown();
            for (Future<?> callback : callbacks) callback.get(20, TimeUnit.SECONDS);
            assertThat(store.credits(orderId)).isEqualTo(60_000);
            assertThat(eventCount(id)).isEqualTo(2);
            assertThat(store.get(id).status()).isEqualTo(PaymentStatus.CONFIRMADO);
            assertThatThrownBy(() -> jdbc.sql("UPDATE audit_events SET action='CAMBIO' WHERE order_id=:order")
                    .param("order", orderId).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThatThrownBy(() -> jdbc.sql("DELETE FROM payment_credits WHERE attempt_id=:id")
                    .param("id", id).update()).isInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void cp06MismatchAndAdditionalTransferStayOutOfIncome() throws Exception {
        MockHttpSession owner = login("mariana", FIRST);
        UUID orderId = create(owner, UUID.randomUUID(), "Importe distinto", false);
        UUID wrong = issueId(owner, orderId);
        transactions.confirm("local", notice(wrong, "wrong-amount", UUID.randomUUID().toString(), 59_999, null));
        assertThat(store.credits(orderId)).isZero();
        assertThat(store.get(wrong).status()).isEqualTo(PaymentStatus.REVISION);
        issue(owner, orderId, "ANTICIPO", UUID.randomUUID()).andExpect(status().isConflict());
        UUID other = create(owner, UUID.randomUUID(), "Destinatario distinto", false);
        UUID wrongAccount = issueId(owner, other);
        transactions.confirm("local", notice(wrongAccount, "wrong-receiver", UUID.randomUUID().toString(), 60_000, "otra-cuenta"));
        assertThat(store.credits(other)).isZero();
        assertThat(store.get(wrongAccount).review()).isTrue();
        UUID successOrder = create(owner, UUID.randomUUID(), "Segundo pago externo", false);
        UUID correct = issueId(owner, successOrder);
        transactions.confirm("local", notice(correct, "correct", UUID.randomUUID().toString(), 60_000, null));
        transactions.confirm("local", notice(correct, "second", UUID.randomUUID().toString(), 60_000, null));
        assertThat(store.get(correct).status()).isEqualTo(PaymentStatus.CONFIRMADO);
        assertThat(store.get(correct).review()).isTrue();
        assertThat(store.credits(successOrder)).isEqualTo(60_000);
        mvc.perform(post("/api/webhooks/pey").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void cp07TimeoutBlocksRetryAndLatePaymentIsPreserved() throws Exception {
        MockHttpSession owner = login("mariana", FIRST);
        UUID uncertainOrder = create(owner, UUID.randomUUID(), "Timeout", false);
        doThrow(new PaymentProvider.Uncertain()).when(provider).create(any());
        issue(owner, uncertainOrder, "ANTICIPO", UUID.randomUUID()).andExpect(status().isServiceUnavailable());
        assertThat(store.byOrder(uncertainOrder).getFirst().status()).isEqualTo(PaymentStatus.INCIERTO);
        issue(owner, uncertainOrder, "ANTICIPO", UUID.randomUUID()).andExpect(status().isConflict());
        mvc.perform(post("/api/orders/{id}/cancel", uncertainOrder).session(owner).with(csrf())).andExpect(status().isConflict());
        org.mockito.Mockito.reset(provider);
        UUID failedOrder = create(owner, UUID.randomUUID(), "Rechazo definitivo", false);
        doThrow(new PaymentProvider.Rejected()).when(provider).create(any());
        issue(owner, failedOrder, "ANTICIPO", UUID.randomUUID()).andExpect(status().isServiceUnavailable());
        assertThat(store.byOrder(failedOrder).getFirst().status()).isEqualTo(PaymentStatus.FALLIDO);
        org.mockito.Mockito.reset(provider);
        assertThat(issueId(owner, failedOrder)).isNotNull();

        UUID order = create(owner, UUID.randomUUID(), "QR vencido", false);
        JsonNode payment = body(issue(owner, order, "ANTICIPO", UUID.randomUUID()).andExpect(status().isCreated()));
        UUID paymentId = UUID.fromString(payment.path("id").asText());
        jdbc.sql("UPDATE payment_attempts SET pay_until=:past WHERE id=:id")
                .param("past", OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(1)).param("id", paymentId).update();
        mvc.perform(get(path(payment))).andExpect(status().isGone());
        mvc.perform(post("/api/orders/{id}/payments/{attempt}/reconcile", order, paymentId).session(owner).with(csrf()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("EXPIRADO"));
        mvc.perform(post("/api/orders/{id}/cancel", order).session(owner).with(csrf())).andExpect(status().isNoContent());
        transactions.confirm("local", notice(paymentId, "late", UUID.randomUUID().toString(), 60_000, null));
        assertThat(store.get(paymentId).status()).isEqualTo(PaymentStatus.REVISION);
        assertThat(store.credits(order)).isZero();
        assertThat(eventCount(paymentId)).isEqualTo(1);
    }

    @Test
    void cp08BothReceiptsAndSettlement() throws Exception {
        MockHttpSession owner = login("alex", SECOND);
        UUID order = create(owner, UUID.randomUUID(), "Entrega controlada", false);
        for (String type : List.of("ANTICIPO", "SALDO")) {
            JsonNode charge = body(issue(owner, order, type, UUID.randomUUID()).andExpect(status().isCreated()));
            mvc.perform(post(path(charge) + "/simular").with(csrf())).andExpect(status().isNoContent());
            mvc.perform(post(path(charge) + "/simular").with(csrf())).andExpect(status().isNoContent());
            mvc.perform(get(path(charge))).andExpect(status().isOk()).andExpect(jsonPath("$.receipt.reference").isString())
                    .andExpect(jsonPath("$.receipt.amountCents").value(60_000))
                    .andExpect(jsonPath("$.receipt.providerReference").isEmpty());
        }
        mvc.perform(get("/api/orders/" + order).session(owner)).andExpect(status().isOk())
                .andExpect(jsonPath("$.order.status").value("LIQUIDADO")).andExpect(jsonPath("$.order.balanceCents").value(0))
                .andExpect(jsonPath("$.payments[0].receipt.providerReference").isString());
        issue(owner, order, "SALDO", UUID.randomUUID()).andExpect(status().isConflict());
    }

    @Test
    void limitsLoginAndProtectsSession() throws Exception {
        for (int n = 0; n < 12; n++) {
            mvc.perform(post("/api/auth/login").with(csrf()).param("username", "mariana").param("password", "invalida")
                    .with(request -> { request.setRemoteAddr("192.0.2.254"); return request; }))
                    .andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/auth/login").with(csrf()).param("username", "mariana").param("password", FIRST)
                .with(request -> { request.setRemoteAddr("192.0.2.254"); return request; }))
                .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "60"));
    }

    private MockHttpSession login(String name, String password) throws Exception {
        return (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf()).param("username", name)
                .param("password", password).with(request -> {
                    request.setRemoteAddr("192.0.2." + LOGIN_ADDRESS.incrementAndGet());
                    return request;
                })).andExpect(status().isNoContent()).andReturn().getRequest().getSession(false);
    }

    private JsonNode dashboard(MockHttpSession owner) throws Exception {
        return body(mvc.perform(get("/api/dashboard").session(owner)).andExpect(status().isOk()));
    }

    private UUID create(MockHttpSession owner, UUID key, String title, boolean percentage) throws Exception {
        return UUID.fromString(body(order(owner, key, title, percentage).andExpect(status().isCreated())).path("id").asText());
    }

    private ResultActions order(MockHttpSession owner, UUID key, String title, boolean percentage) throws Exception {
        return mvc.perform(post("/api/orders").session(owner).with(csrf()).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(orderBody(title, percentage)));
    }

    private String orderBody(String title, boolean percentage) {
        var document = json.createObjectNode().put("description", title).put("totalCents", 120_000);
        return document.put(percentage ? "advancePercent" : "advanceCents", percentage ? 50 : 60_000).toString();
    }

    private UUID issueId(MockHttpSession owner, UUID order) throws Exception {
        return UUID.fromString(body(issue(owner, order, "ANTICIPO", UUID.randomUUID())
                .andExpect(status().isCreated())).path("id").asText());
    }

    private ResultActions issue(MockHttpSession owner, UUID order, String kind, UUID key) throws Exception {
        return mvc.perform(post("/api/orders/{order}/payments", order).session(owner).with(csrf())
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(json.createObjectNode().put("type", kind).toString()));
    }

    private JsonNode body(ResultActions request) throws Exception {
        return json.readTree(request.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String path(JsonNode payment) {
        return "/api/public/" + payment.path("shareUrl").asText().split("#", 2)[1];
    }

    private PaymentProvider.Notice notice(UUID id, String key, String transaction, long amount, String account) {
        PaymentStore.Attempt attempt = store.get(id);
        return new PaymentProvider.Notice("fixture", id + ":" + key, attempt.reference(), transaction,
                account == null ? attempt.account() : account, amount, clock.instant(), null);
    }

    private long eventCount(UUID id) {
        return jdbc.sql("SELECT count(*) FROM payment_events WHERE attempt_id=:id").param("id", id).query(Long.class).single();
    }

    private static String secret() {
        return Base64.getEncoder().encodeToString(RANDOM.generateSeed(32));
    }
}
