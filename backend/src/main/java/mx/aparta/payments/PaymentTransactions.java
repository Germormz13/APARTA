package mx.aparta.payments;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import mx.aparta.audit.AuditLog;
import mx.aparta.identity.Merchants;
import mx.aparta.identity.IssuancePolicy;
import mx.aparta.identity.Merchants.Actor;
import mx.aparta.orders.OrderStatus;
import mx.aparta.orders.Orders;
import mx.aparta.orders.Orders.Order;
import mx.aparta.payments.PaymentProvider.Created;
import mx.aparta.payments.PaymentProvider.Notice;
import mx.aparta.payments.PaymentStore.Attempt;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import mx.aparta.shared.RequestGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class PaymentTransactions {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentTransactions.class);
    private final Orders orders;
    private final PaymentStore store;
    private final PayLinks links;
    private final AppConfig config;
    private final Clock clock;
    private final RequestGuard limits;
    private final AuditLog audit;
    private final Merchants merchants;

    private final IssuancePolicy issuance;

    record Reservation(Attempt attempt, boolean send) {}

    PaymentTransactions(Orders orders, PaymentStore store, PayLinks links, AppConfig config, Clock clock,
                        RequestGuard limits, AuditLog audit, Merchants merchants, IssuancePolicy issuance) {
        this.issuance = issuance;
        this.orders = orders;
        this.store = store;
        this.links = links;
        this.config = config;
        this.clock = clock;
        this.limits = limits;
        this.audit = audit;
        this.merchants = merchants;
    }

    @Transactional
    public Reservation reserve(Actor requester, UUID orderId, PaymentType type, Long requested, UUID key) {
        Actor actor = merchants.lockActor(requester.id());
        Order order = orders.lockOwned(actor.id(), orderId);
        issuance.requireEligible(actor);
        Attempt previous = store.byKey(orderId, key).orElse(null);
        if (previous != null) {
            if (previous.type() != type || !Objects.equals(requested, previous.requested())) {
                throw ApiProblem.conflict("La clave de solicitud ya corresponde a otro cobro.");
            }
            return new Reservation(previous, false);
        }
        if (!issuance.enabled()) {
            throw ApiProblem.unavailable();
        }
        if (actor.bankAccount() == null) {
            throw ApiProblem.conflict("Vincula un receptor vigente en Mi cuenta para generar cobros.");
        }
        if (store.unresolved(orderId, false)) {
            throw ApiProblem.conflict("Hay una discrepancia pendiente de revisión.");
        }
        long balance = order.totalCents() - store.credits(orderId);
        long amount = amount(order, type, balance);
        if (requested != null && requested != amount) {
            throw ApiProblem.invalid("El importe debe coincidir con el cálculo del pedido.");
        }
        if (store.active(orderId, type).isPresent()) {
            throw ApiProblem.conflict("El cobro está por verificarse. Consulta su estado antes de volver a intentar.");
        }
        if ("pey".equals(config.mode()) && (amount < config.peyMinCents() || amount > config.peyMaxCents())) {
            throw ApiProblem.invalid("El cobro está fuera del rango habilitado para CoDi.");
        }
        if (!limits.allow("charge:" + actor.id(), 12)) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "Espera un minuto antes de solicitar otro cobro.");
        }
        UUID id = UUID.randomUUID();
        Attempt attempt = store.create(id, orderId, key, type, amount, config.mode(), actor.bankAccount(),
                actor.name(), links.hash(id), clock.instant(), requested, config.paymentKeyReference());
        audit.record(actor.id(), orderId, id, "COBRO_SOLICITADO", null, attempt.status().name(), null);
        return new Reservation(attempt, true);
    }

    @Transactional
    public Attempt finish(Attempt original, Created created, PaymentStatus fallback) {
        Order order = orders.lock(original.orderId());
        Attempt current = store.lock(original.id());
        if (current.status() != PaymentStatus.CREANDO && current.status() != PaymentStatus.INCIERTO) {
            return current;
        }
        if (created != null) {
            store.lockReference(created.reference());
        }
        if (created == null && current.reference() != null) {
            return current;
        }
        if (created == null) {
            change(current, fallback, false, order.merchantId(), fallback == PaymentStatus.INCIERTO
                    ? "RESPUESTA_INCIERTA" : "RECHAZO_PROVEEDOR");
        } else if ((current.reference() != null && !current.reference().equals(created.reference()))
                || store.byReference(current.provider(), created.reference()).filter(other -> !other.id().equals(current.id())).isPresent()) {
            change(current, PaymentStatus.REVISION, true, order.merchantId(), "REFERENCIA_REPETIDA");
        } else {
            store.created(current.id(), created);
            audit.record(order.merchantId(), order.id(), current.id(), "ESTADO_COBRO", current.status().name(),
                    created.checkoutUrl() == null ? PaymentStatus.PENDIENTE.name() : PaymentStatus.INCIERTO.name(), null);
        }
        return store.get(current.id());
    }

    @Transactional
    public Attempt expireOrRecover(Attempt original, boolean clear, UUID actor) {
        orders.lock(original.orderId());
        Attempt attempt = store.lock(original.id());
        Instant now = clock.instant();
        if (attempt.status() == PaymentStatus.CREANDO && now.isAfter(attempt.created().plusSeconds(50))) {
            change(attempt, PaymentStatus.INCIERTO, false, actor, "CREACION_INTERRUMPIDA");
        } else if (clear && !"pey".equals(attempt.provider()) && attempt.status() == PaymentStatus.PENDIENTE && attempt.payUntil() != null
                && !now.isBefore(attempt.payUntil().plusSeconds(attempt.provider().equals("pey") ? 120 : 0))) {
            change(attempt, PaymentStatus.EXPIRADO, false, actor, "VIGENCIA_TERMINADA");
        }
        return store.get(attempt.id());
    }

    @Transactional
    public void cancel(UUID actor, UUID id) {
        Order order = orders.lockOwned(actor, id);
        if (order.status() == OrderStatus.CANCELADO) {
            return;
        }
        if (order.status() != OrderStatus.PENDIENTE_ANTICIPO || store.unresolved(id, true)) {
            throw ApiProblem.conflict("Solo se cancela un pedido sin cobros confirmados o por verificar.");
        }
        orders.change(order, OrderStatus.CANCELADO, actor, null, "PEDIDO_CANCELADO");
    }

    @Transactional
    public void review(Attempt original, String reason) {
        Order order = orders.lock(original.orderId());
        Attempt attempt = store.lock(original.id());
        if (!attempt.review()) {
            change(attempt, attempt.status() == PaymentStatus.CONFIRMADO ? PaymentStatus.CONFIRMADO : PaymentStatus.REVISION,
                    true, order.merchantId(), reason);
        }
    }

    @Transactional
    public void applyVerified(Attempt original, String reference, PaymentProvider.Status result) {
        orders.lock(original.orderId());
        Attempt attempt = store.lock(original.id());
        if (attempt.reference() == null && (attempt.status() == PaymentStatus.INCIERTO || attempt.status() == PaymentStatus.CREANDO)) {
            store.lockReference(reference);
            if (store.byReference(attempt.provider(), reference).isPresent()) {
                review(attempt, "REFERENCIA_REPETIDA");
                return;
            }
            store.bindRecovered(attempt, reference, config.paySeconds());
            audit.record(null, attempt.orderId(), attempt.id(), "REFERENCIA_RECUPERADA", attempt.status().name(),
                    PaymentStatus.INCIERTO.name(), null);
        } else if (!reference.equals(attempt.reference())) {
            review(attempt, "REFERENCIA_DISTINTA");
            return;
        }
        if (attempt.status() == PaymentStatus.INCIERTO && attempt.checkoutUrl() != null && !attempt.review()) {
            change(attempt, PaymentStatus.PENDIENTE, false, null, "ENLACE_VERIFICADO");
        }
        for (Notice notice : result.notices()) {
            confirm(attempt.provider(), notice);
        }
        expireOrRecover(attempt, result.clear(), null);
    }

    @Transactional
    public void confirm(String provider, Notice notice) {
        Attempt match = store.byReference(provider, notice.providerRef()).orElse(null);
        if (match == null) {
            if (store.lockEvent(notice)) {
                store.event(null, notice, "REFERENCIA_DESCONOCIDA");
                LOG.warn("event=unknown_payment_reference correlation_id={}", RequestGuard.correlation());
            }
            return;
        }
        Order order = orders.lock(match.orderId());
        if (!store.lockEvent(notice)) {
            return;
        }
        Attempt attempt = store.lock(match.id());
        String outcome = check(attempt, order, notice);
        if (outcome.equals("ACREDITADO") && !store.credit(attempt, notice)) {
            outcome = "TRANSACCION_REUTILIZADA";
        }
        store.event(attempt, notice, outcome);
        if (outcome.equals("ACREDITADO")) {
            change(attempt, PaymentStatus.CONFIRMADO, false, null, null);
            OrderStatus next = store.credits(order.id()) == order.totalCents() ? OrderStatus.LIQUIDADO : OrderStatus.ANTICIPADO;
            orders.change(order, next, null, attempt.id(), "PAGO_ACREDITADO");
        } else if (!outcome.equals("DUPLICADO")) {
            PaymentStatus next = attempt.status() == PaymentStatus.CONFIRMADO ? PaymentStatus.CONFIRMADO : PaymentStatus.REVISION;
            change(attempt, next, true, null, outcome);
        }
    }

    private String check(Attempt attempt, Order order, Notice notice) {
        if (notice.cents() == null || notice.cents() != attempt.amount()
                || !attempt.account().equals(notice.bankAccount()) || notice.transaction() == null || notice.paidAt() == null) {
            return "NO_COINCIDE_COBRO";
        }
        if (attempt.status() == PaymentStatus.CONFIRMADO) {
            return notice.transaction().equals(attempt.transaction()) ? "DUPLICADO" : "PAGO_ADICIONAL";
        }
        if (order.status() == OrderStatus.CANCELADO || attempt.payUntil() == null
                || notice.paidAt().isAfter(attempt.payUntil())
                || notice.paidAt().isBefore(attempt.created().minusSeconds(60))
                || notice.paidAt().isAfter(clock.instant().plusSeconds(30))
                || (attempt.status() != PaymentStatus.PENDIENTE && attempt.status() != PaymentStatus.INCIERTO)) {
            return "PAGO_TARDIO_O_ESTADO_INVALIDO";
        }
        if (attempt.review() || store.unresolved(order.id(), false)) {
            return "REVISION_PENDIENTE";
        }
        if ((attempt.type() == PaymentType.ANTICIPO && order.status() != OrderStatus.PENDIENTE_ANTICIPO)
                || (attempt.type() == PaymentType.SALDO && order.status() != OrderStatus.ANTICIPADO)
                || attempt.amount() > order.totalCents() - store.credits(order.id())) {
            return "EXCEDE_SALDO_O_TIPO_INVALIDO";
        }
        return "ACREDITADO";
    }

    private void change(Attempt attempt, PaymentStatus next, boolean review, UUID actor, String reason) {
        store.status(attempt.id(), next, review);
        audit.record(actor, attempt.orderId(), attempt.id(), "ESTADO_COBRO", attempt.status().name(), next.name(), reason);
        if (review || next == PaymentStatus.INCIERTO) {
            LOG.warn("event=payment_attention attempt={} reason={} correlation_id={}",
                    attempt.id(), reason, RequestGuard.correlation());
        }
    }

    private static long amount(Order order, PaymentType type, long balance) {
        if (type == PaymentType.ANTICIPO && order.status() == OrderStatus.PENDIENTE_ANTICIPO) {
            return order.advanceCents();
        }
        if (type == PaymentType.SALDO && order.status() == OrderStatus.ANTICIPADO && balance > 0) {
            return balance;
        }
        throw ApiProblem.conflict("El estado del pedido no permite emitir ese cobro.");
    }
}
