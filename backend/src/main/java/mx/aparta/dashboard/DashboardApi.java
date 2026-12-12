package mx.aparta.dashboard;

import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import mx.aparta.identity.Merchants;
import mx.aparta.orders.OrderStatus;
import mx.aparta.shared.ApiProblem;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DashboardApi {
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("America/Mexico_City");
    private static final int PAGE_SIZE = 20;
    private static final String FILTER = """
            o.merchant_id=:merchant AND (:status='' OR o.status=:status)
            """;
    private final JdbcClient jdbc;
    private final Merchants merchants;

    record Row(UUID id, String description, long totalCents, long advanceCents, long confirmedCents,
               OrderStatus status, Instant createdAt) {}
    record Dashboard(List<Row> orders, long incomeCents, long orderCount, long pendingCount,
                     long settledCount, int page, int pageSize) {}

    DashboardApi(JdbcClient jdbc, Merchants merchants) {
        this.jdbc = jdbc;
        this.merchants = merchants;
    }

    @GetMapping("/api/dashboard")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Dashboard list(Principal principal, @RequestParam(required = false) LocalDate from,
                          @RequestParam(required = false) LocalDate to,
                          @RequestParam(required = false) OrderStatus status,
                          @RequestParam(defaultValue = "0") int page) {
        if (page < 0 || page > 50_000 || (from != null && to != null && to.isBefore(from))
                || invalidDate(from) || invalidDate(to)) {
            throw ApiProblem.invalid("Revisa las fechas y la página del historial.");
        }
        UUID owner = merchants.actor(principal.getName()).id();
        OffsetDateTime start = from == null ? LocalDate.of(1, 1, 1).atStartOfDay(BUSINESS_ZONE).toOffsetDateTime()
                : from.atStartOfDay(BUSINESS_ZONE).toOffsetDateTime();
        OffsetDateTime end = (to == null ? LocalDate.of(9999, 12, 31) : to.plusDays(1))
                .atStartOfDay(BUSINESS_ZONE).toOffsetDateTime();
        String state = status == null ? "" : status.name();
        String orderDate = " AND o.created_at >= :start AND o.created_at < :end ";
        List<Row> orders = jdbc.sql("""
                SELECT o.*, coalesce((SELECT sum(p.amount_cents) FROM payment_attempts p
                    JOIN payment_credits c ON c.attempt_id=p.id WHERE p.order_id=o.id), 0) AS income
                FROM orders o WHERE
                """ + FILTER + orderDate + "ORDER BY o.created_at DESC, o.id DESC LIMIT :max OFFSET :offset")
                .param("merchant", owner).param("status", state).param("start", start).param("end", end)
                .param("max", PAGE_SIZE).param("offset", page * PAGE_SIZE).query((row, index) -> new Row(
                        row.getObject("id", UUID.class), row.getString("description"), row.getLong("total_cents"),
                        row.getLong("advance_cents"), row.getLong("income"), OrderStatus.valueOf(row.getString("status")),
                        row.getObject("created_at", OffsetDateTime.class).toInstant())).list();
        long[] counts = jdbc.sql("""
                SELECT count(*) AS orders, count(*) FILTER (WHERE status IN ('PENDIENTE_ANTICIPO','ANTICIPADO')) AS pending,
                    count(*) FILTER (WHERE status='LIQUIDADO') AS settled FROM orders o WHERE
                """ + FILTER + orderDate).param("merchant", owner).param("status", state).param("start", start).param("end", end)
                .query((row, index) -> new long[] {row.getLong("orders"), row.getLong("pending"), row.getLong("settled")})
                .single();
        long income = jdbc.sql("""
                SELECT coalesce(sum(p.amount_cents), 0) FROM payment_credits c JOIN payment_attempts p ON p.id=c.attempt_id
                    JOIN orders o ON o.id=p.order_id WHERE
                """ + FILTER + " AND c.confirmed_at >= :start AND c.confirmed_at < :end ")
                .param("merchant", owner).param("status", state).param("start", start).param("end", end).query(Long.class).single();
        return new Dashboard(orders, income, counts[0], counts[1], counts[2], page, PAGE_SIZE);
    }

    private static boolean invalidDate(LocalDate value) {
        return value != null && (value.getYear() < 1900 || value.getYear() >= 9999);
    }
}
