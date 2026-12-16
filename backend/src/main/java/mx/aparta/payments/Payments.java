package mx.aparta.payments;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import mx.aparta.identity.Merchants.Actor;
import mx.aparta.orders.Orders;
import mx.aparta.payments.PaymentProvider.Notice;
import mx.aparta.payments.PaymentStore.Attempt;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import mx.aparta.shared.RequestGuard;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Payments {
    private final PaymentStore store;
    private final PaymentTransactions transactions;
    private final ObjectProvider<PaymentProvider> gateway;
    private final Orders orders;
    private final PayLinks links;
    private final Clock clock;
    private final AppConfig config;
    private final RequestGuard limits;

    public record Receipt(UUID reference, String providerReference, long amountCents, Instant paidAt) {}
    public record View(UUID id, PaymentType type, long amountCents, PaymentStatus status, String shareUrl,
                       Instant createdAt, Instant expiresAt, boolean reviewRequired, Receipt receipt) {}
    public record PublicView(PaymentType type, String description, String recipient, long amountCents,
                             PaymentStatus status, Instant expiresAt, String qr, String checkoutUrl, UUID reference, boolean simulated, Receipt receipt) {}

    public Payments(PaymentStore store, PaymentTransactions transactions, ObjectProvider<PaymentProvider> gateway,
                    Orders orders, PayLinks links, Clock clock, AppConfig config, RequestGuard limits) {
        this.store = store;
        this.transactions = transactions;
        this.gateway = gateway;
        this.orders = orders;
        this.links = links;
        this.clock = clock;
        this.config = config;
        this.limits = limits;
    }

    public View issue(Actor actor, UUID order, PaymentType type, Long requested, UUID key) {
        PaymentTransactions.Reservation reservation = transactions.reserve(actor, order, type, requested, key);
        Attempt attempt = reservation.attempt();
        if (!reservation.send()) {
            return view(transactions.expireOrRecover(attempt, false, actor.id()));
        }
        PaymentProvider.Created created;
        try {
            created = provider().create(new PaymentProvider.Create(
                    attempt.id(), attempt.amount(), attempt.account(), attempt.recipient(), links.url(attempt.id())));
        } catch (PaymentProvider.Rejected failure) {
            transactions.finish(attempt, null, PaymentStatus.FALLIDO);
            throw ApiProblem.unavailable();
        } catch (PaymentProvider.Uncertain failure) {
            transactions.finish(attempt, null, PaymentStatus.INCIERTO);
            throw new ApiProblem(HttpStatus.SERVICE_UNAVAILABLE,
                    "El resultado del cobro es incierto. Consulta su estado antes de volver a solicitarlo.");
        }
        Attempt saved = transactions.finish(attempt, created, PaymentStatus.INCIERTO);
        if (saved.status() == PaymentStatus.INCIERTO && saved.checkoutUrl() != null) {
            try {
                verify(saved, saved.reference(), null);
            } catch (PaymentProvider.Uncertain unavailable) {
                // The reference is durable. The reconciliation worker retries the read.
                return view(saved);
            }
            return view(store.get(saved.id()));
        }
        return view(saved);
    }

    public View reconcile(Actor actor, UUID orderId, UUID attemptId) {
        orders.owned(actor.id(), orderId);
        Attempt attempt = store.get(attemptId);
        if (!attempt.orderId().equals(orderId)) {
            throw ApiProblem.missing();
        }
        if (!limits.allow("reconcile:" + actor.id(), 8)) {
            throw new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "Espera un minuto antes de volver a consultar.");
        }
        if (attempt.reference() == null) {
            return view(transactions.expireOrRecover(attempt, false, actor.id()));
        }
        try {
            verify(attempt, attempt.reference(), null);
        } catch (PaymentProvider.Uncertain failure) {
            throw ApiProblem.unavailable();
        }
        return view(store.get(attempt.id()));
    }

    void verify(Attempt attempt, String reference, String expectedTransaction) {
        if (attempt.reference() != null && !attempt.reference().equals(reference)) {
            transactions.review(attempt, "REFERENCIA_DISTINTA");
            return;
        }
        try {
            PaymentProvider.Status result = provider().query(queryFor(attempt, reference));
            if (expectedTransaction != null) {
                if (result.notices().isEmpty()) throw new PaymentProvider.Uncertain();
                if (result.notices().stream().noneMatch(notice -> expectedTransaction.equals(notice.transaction()))) {
                    throw new PaymentProvider.Discrepancy();
                }
            }
            transactions.applyVerified(attempt, reference, result);
        } catch (PaymentProvider.Discrepancy | PaymentProvider.Rejected discrepancy) {
            transactions.review(attempt, "EVIDENCIA_INCOMPLETA");
        }
    }

    PaymentProvider.Query queryFor(Attempt attempt, String reference) {
        return new PaymentProvider.Query(attempt.id(), reference, attempt.account(), attempt.amount(), links.url(attempt.id()), attempt.keyId());
    }

    public void cancel(UUID actor, UUID order) {
        transactions.cancel(actor, order);
    }

    public List<View> forOrder(UUID order) {
        return store.byOrder(order).stream().map(this::view).toList();
    }

    public long income(UUID order) {
        return store.credits(order);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PublicView publicView(String token) {
        Attempt attempt = accessible(token);
        boolean local = "local".equals(attempt.provider());
        return new PublicView(attempt.type(), local ? orders.get(attempt.orderId()).description() : null, local ? attempt.recipient() : null, attempt.amount(),
                attempt.status(), attempt.payUntil(), attempt.status() == PaymentStatus.PENDIENTE ? attempt.qr() : null,
                attempt.status() == PaymentStatus.PENDIENTE ? attempt.checkoutUrl() : null, attempt.id(), local, receipt(attempt, false));
    }

    public void simulate(String token) {
        if (!"local".equals(config.mode())) {
            throw ApiProblem.missing();
        }
        Attempt attempt = accessible(token);
        if (attempt.status() == PaymentStatus.CONFIRMADO) {
            return;
        }
        if (!"local".equals(attempt.provider()) || attempt.status() != PaymentStatus.PENDIENTE) {
            throw ApiProblem.conflict("La prueba requiere un cobro pendiente.");
        }
        String reference = "test-txn-" + attempt.id();
        transactions.confirm("local", new Notice("local", reference, attempt.reference(), reference,
                attempt.account(), attempt.amount(), clock.instant(), null));
    }

    private Attempt accessible(String token) {
        Attempt attempt = store.byToken(links.hash(token));
        Instant now = clock.instant();
        if (attempt.publicUntil().compareTo(now) <= 0 || attempt.status() == PaymentStatus.EXPIRADO
                || attempt.status() == PaymentStatus.FALLIDO
                || (attempt.status() == PaymentStatus.PENDIENTE && attempt.payUntil().compareTo(now) <= 0)) {
            throw new ApiProblem(HttpStatus.GONE, "El enlace venció. Solicita otro al comercio.");
        }
        if (attempt.reference() == null) {
            throw ApiProblem.missing();
        }
        return attempt;
    }

    private View view(Attempt attempt) {
        Instant now = clock.instant();
        boolean share = attempt.publicUntil().isAfter(now) && (attempt.status() == PaymentStatus.CONFIRMADO
                || (attempt.status() == PaymentStatus.PENDIENTE && attempt.payUntil().isAfter(now)));
        return new View(attempt.id(), attempt.type(), attempt.amount(), attempt.status(),
                share ? links.url(attempt.id()) : null, attempt.created(), attempt.payUntil(), attempt.review(), receipt(attempt, true));
    }

    private Receipt receipt(Attempt attempt, boolean owner) {
        if (attempt.confirmed() == null) {
            return null;
        }
        return new Receipt(attempt.id(), owner ? attempt.transaction() : null, attempt.amount(), attempt.confirmed());
    }

    private PaymentProvider provider() {
        PaymentProvider provider = gateway.getIfAvailable();
        if (provider == null) {
            throw ApiProblem.unavailable();
        }
        return provider;
    }
}
