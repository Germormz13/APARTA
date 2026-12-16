package mx.aparta.receivers;

import java.util.UUID;
import mx.aparta.audit.AccountAudit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ReceiverRecords {
    private record Revoked(UUID id, long version, String previous) {}
    private final JdbcClient jdbc;
    private final AccountAudit audit;

    ReceiverRecords(JdbcClient jdbc, AccountAudit audit) {
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public String receiptLabel(UUID merchant, String reference, String fallback) {
        if (reference == null) {
            return fallback;
        }
        return jdbc.sql("""
                SELECT holder_label FROM bank_receivers
                WHERE reference=:reference AND merchant_id=:owner AND state='ACTIVE'
                """).param("reference", reference).param("owner", merchant).query(String.class).optional().orElse(fallback);
    }

    // The caller owns the merchant write lock and runs inside the revocation transaction.
    public void revokePending(UUID merchant, String reason) {
        var candidates = jdbc.sql("""
                SELECT id,version,state FROM bank_receivers WHERE merchant_id=:owner
                AND state IN ('PENDING','REVIEW','UNCERTAIN','WAITING')
                """).param("owner", merchant).query((row, i) ->
                new Revoked(row.getObject(1, UUID.class), row.getLong(2), row.getString(3))).list();
        for (var candidate : candidates) {
            jdbc.sql("DELETE FROM account_email_proofs WHERE flow_id=:id").param("id", candidate.id()).update();
            jdbc.sql("UPDATE bank_receivers SET state='CANCELLED',proposed_mac=NULL WHERE id=:id")
                    .param("id", candidate.id()).update();
            audit.record(merchant, merchant, candidate.id(), "RECEPTOR_CANCELADO", candidate.previous(),
                    "CANCELLED", reason, candidate.version());
        }
    }
}
