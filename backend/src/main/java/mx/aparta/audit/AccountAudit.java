package mx.aparta.audit;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import mx.aparta.shared.RequestGuard;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class AccountAudit {
    public record Event(UUID caseId, String action, String from, String to, String reason, Long version,
                        OffsetDateTime at, UUID correlationId) {}

    private final JdbcClient jdbc;

    AccountAudit(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void record(UUID subject, UUID actor, UUID caseId, String action,
                       String from, String to, String reason, Long version) {
        jdbc.sql("""
                INSERT INTO account_events (id, subject_id, actor_id, case_id, action, from_state,
                    to_state, reason, version, correlation_id)
                VALUES (:id,:subject,:actor,:case,:action,:from,:to,:reason,:version,:correlation)
                """).param("id", UUID.randomUUID()).param("subject", subject).param("actor", actor)
                .param("case", caseId).param("action", action).param("from", from).param("to", to)
                .param("reason", reason).param("version", version)
                .param("correlation", RequestGuard.correlation()).update();
    }

    public List<Event> recent(UUID subject) {
        return jdbc.sql("""
                SELECT case_id, action, from_state, to_state, reason, version, occurred_at, correlation_id
                FROM account_events WHERE subject_id=:subject ORDER BY occurred_at DESC,id DESC LIMIT 30
                """).param("subject", subject).query((row, i) -> new Event(row.getObject(1, UUID.class),
                        row.getString(2), row.getString(3), row.getString(4), row.getString(5),
                        row.getObject(6, Long.class), row.getObject(7, OffsetDateTime.class),
                        row.getObject(8, UUID.class))).list();
    }
}
