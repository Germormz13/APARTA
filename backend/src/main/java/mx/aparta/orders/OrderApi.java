package mx.aparta.orders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import mx.aparta.audit.AuditLog;
import mx.aparta.identity.Merchants;
import mx.aparta.orders.Orders.Order;
import mx.aparta.payments.PaymentType;
import mx.aparta.payments.Payments;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderApi {
    private final Orders orders;
    private final Merchants merchants;
    private final Payments payments;
    private final AuditLog audit;

    record NewOrder(@NotBlank @Size(max = 120) String description, @NotNull Long totalCents, Long advanceCents,
                    @Digits(integer = 3, fraction = 2) BigDecimal advancePercent) {}
    record OrderView(UUID id, String description, long totalCents, long advanceCents, long confirmedCents,
                     long balanceCents, OrderStatus status, Instant createdAt) {}
    record Detail(OrderView order, List<Payments.View> payments, List<AuditLog.Entry> audit) {}
    record Charge(@NotNull PaymentType type, Long amountCents) {}

    public OrderApi(Orders orders, Merchants merchants, Payments payments, AuditLog audit) {
        this.orders = orders;
        this.merchants = merchants;
        this.payments = payments;
        this.audit = audit;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    OrderView create(Principal principal, @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody NewOrder request) {
        long advance = Advance.calculate(request.totalCents(), request.advanceCents(), request.advancePercent());
        Order order = orders.create(merchants.actor(principal.getName()).id(), key, request.description(), request.totalCents(), advance);
        return view(order, payments.income(order.id()));
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(Principal principal, @PathVariable UUID id) {
        Order order = orders.owned(merchants.actor(principal.getName()).id(), id);
        return new Detail(view(order, payments.income(id)), payments.forOrder(id), audit.byOrder(id));
    }

    @PostMapping("/{id}/payments")
    @ResponseStatus(HttpStatus.CREATED)
    Payments.View payment(Principal principal, @PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
                          @Valid @RequestBody Charge charge) {
        return payments.issue(merchants.actor(principal.getName()), id, charge.type(), charge.amountCents(), key);
    }

    @PostMapping("/{id}/payments/{attempt}/reconcile")
    Payments.View reconcile(Principal principal, @PathVariable UUID id, @PathVariable UUID attempt) {
        return payments.reconcile(merchants.actor(principal.getName()), id, attempt);
    }

    @PostMapping("/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(Principal principal, @PathVariable UUID id) {
        payments.cancel(merchants.actor(principal.getName()).id(), id);
    }

    private OrderView view(Order order, long confirmed) {
        return new OrderView(order.id(), order.description(), order.totalCents(), order.advanceCents(), confirmed,
                order.totalCents() - confirmed, order.status(), order.createdAt());
    }
}
