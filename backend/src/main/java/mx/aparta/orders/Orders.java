package mx.aparta.orders;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import mx.aparta.audit.AuditLog;
import mx.aparta.shared.ApiProblem;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class Orders {
    private final JdbcClient jdbc;
    private final AuditLog audit;

    public record Order(UUID id, UUID merchantId, String description, long totalCents,
                        long advanceCents, OrderStatus status, Instant createdAt) {}

    public Orders(JdbcClient jdbc, AuditLog audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    @Transactional
    public Order create(UUID actor, UUID key, String description, long total, long advance) {
        String concept = description.strip();
        if (concept.isEmpty() || concept.chars().anyMatch(Character::isISOControl)) {
            throw ApiProblem.invalid("Escribe un concepto válido sin saltos de línea.");
        }
        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO orders (id, merchant_id, request_key, description, total_cents, advance_cents, status)
                VALUES (:id,:merchant,:key,:concept,:total,:advance,'PENDIENTE_ANTICIPO')
                ON CONFLICT (merchant_id, request_key) DO NOTHING
                """).param("id", id).param("merchant", actor).param("key", key).param("concept", concept)
                .param("total", total).param("advance", advance).update();
        Order result = jdbc.sql("SELECT * FROM orders WHERE merchant_id=:merchant AND request_key=:key")
                .param("merchant", actor).param("key", key).query(Orders::map).single();
        if (result.totalCents() != total || result.advanceCents() != advance || !result.description().equals(concept)) {
            throw ApiProblem.conflict("La clave de solicitud ya corresponde a otro pedido.");
        }
        if (inserted == 1) {
            audit.record(actor, id, null, "PEDIDO_CREADO", null, result.status().name(), null);
        }
        return result;
    }

    public Order owned(UUID actor, UUID id) {
        return owned(actor, id, false);
    }

    public Order lockOwned(UUID actor, UUID id) {
        return owned(actor, id, true);
    }

    private Order owned(UUID actor, UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM orders WHERE id=:id AND merchant_id=:merchant" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).param("merchant", actor).query(Orders::map).optional().orElseThrow(ApiProblem::missing);
    }

    public Order get(UUID id) {
        return find(id, false).orElseThrow(ApiProblem::missing);
    }

    public Order lock(UUID id) {
        return find(id, true).orElseThrow(ApiProblem::missing);
    }

    private Optional<Order> find(UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM orders WHERE id=:id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(Orders::map).optional();
    }

    public void change(Order order, OrderStatus next, UUID actor, UUID attempt, String action) {
        jdbc.sql("UPDATE orders SET status=:status, version=version+1 WHERE id=:id")
                .param("status", next.name()).param("id", order.id()).update();
        audit.record(actor, order.id(), attempt, action, order.status().name(), next.name(), null);
    }

    private static Order map(ResultSet row, int index) throws SQLException {
        return new Order(row.getObject("id", UUID.class), row.getObject("merchant_id", UUID.class),
                row.getString("description"), row.getLong("total_cents"), row.getLong("advance_cents"),
                OrderStatus.valueOf(row.getString("status")), row.getObject("created_at", OffsetDateTime.class).toInstant());
    }
}
