package mx.aparta.audit;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import mx.aparta.shared.RequestGuard;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AuditLog {
    private final JdbcClient jdbc;

    public record Entry(Instant at, String action, String from, String to, String reason, UUID correlationId) {}

    public AuditLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(UUID actor, UUID order, UUID attempt, String action, String from, String to, String reason) {
        jdbc.sql("""
                INSERT INTO audit_events (id, actor_id, order_id, attempt_id, action,
                    from_state, to_state, reason, correlation_id)
                VALUES (:id, :actor, :order, :attempt, :action, :from, :to, :reason, :correlation)
                """).param("id", UUID.randomUUID()).param("actor", actor).param("order", order)
                .param("attempt", attempt).param("action", action).param("from", from)
                .param("to", to).param("reason", reason).param("correlation", RequestGuard.correlation()).update();
    }

    public List<Entry> byOrder(UUID order) {
        return jdbc.sql("""
                SELECT occurred_at, action, from_state, to_state, reason, correlation_id
                FROM audit_events WHERE order_id=:order ORDER BY occurred_at DESC, id DESC LIMIT 100
                """).param("order", order).query((row, index) -> new Entry(
                row.getObject("occurred_at", OffsetDateTime.class).toInstant(), row.getString("action"),
                row.getString("from_state"), row.getString("to_state"), row.getString("reason"),
                row.getObject("correlation_id", UUID.class))).list();
    }
}
