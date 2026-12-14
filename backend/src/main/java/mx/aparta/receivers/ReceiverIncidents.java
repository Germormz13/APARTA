package mx.aparta.receivers;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import mx.aparta.audit.AccountAudit;
import mx.aparta.identity.AccountAccess;
import mx.aparta.identity.AccountAccess.Owner;
import mx.aparta.identity.AccountIdentity;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.Secrets;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReceiverIncidents {
    public record Case(UUID id, UUID receiverId, String state, OffsetDateTime createdAt) {}
    private record Target(UUID owner, UUID approver, String reference, long version, String state) {}
    private static final String QUERY = """
            SELECT id,receiver_id,state,created_at FROM receiver_incidents
            """;
    private final JdbcClient jdbc;
    private final AccountIdentity identities;
    private final AccountAudit audit;

    ReceiverIncidents(JdbcClient jdbc, AccountIdentity identities, AccountAudit audit) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.audit = audit;
    }

    public List<Case> cases(Owner actor) {
        String filter = switch (actor.duty() == null ? "" : actor.duty()) {
            case "SUPPORT" -> "reporter_id";
            case "APPROVE" -> "approver_id";
            default -> throw AccountAccess.forbidden();
        };
        return jdbc.sql(QUERY + " WHERE " + filter + "=:actor ORDER BY created_at DESC LIMIT 30")
                .param("actor", actor.id()).query(ReceiverIncidents::row).list();
    }

    public void authorizeReport(Owner actor, UUID receiverId) {
        if (!"SUPPORT".equals(actor.duty())) {
            throw AccountAccess.forbidden();
        }
        Target target = target(receiverId);
        if (!"ACTIVE".equals(target.state()) || actor.id().equals(target.owner()) || target.approver() == null) {
            throw ApiProblem.missing();
        }
    }

    @Transactional
    public UUID report(Owner actor, UUID receiverId) {
        authorizeReport(actor, receiverId);
        Target target = target(receiverId);
        identities.lock(target.owner(), identities.require(target.owner()).epoch());
        authorizeReport(actor, receiverId);
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO receiver_incidents (id,receiver_id,reporter_id,approver_id,state)
                    VALUES (:id,:receiver,:actor,:approver,'PENDING')
                    """).param("id", id).param("receiver", receiverId).param("actor", actor.id())
                    .param("approver", target.approver()).update();
        } catch (DuplicateKeyException conflict) {
            throw ApiProblem.conflict("Ya existe una solicitud de pausa para ese receptor.");
        }
        audit.record(target.owner(), actor.id(), id, "PAUSA_SOLICITADA", null, "PENDING", "INCIDENTE", target.version());
        return id;
    }

    public void authorizeDecision(Owner actor, UUID id) {
        get(actor, id);
    }

    public static UUID intent(UUID id, String action) {
        if (!"PAUSE".equals(action) && !"REJECT".equals(action)) {
            throw ApiProblem.invalid("Elige una decisión sobre la pausa.");
        }
        return UUID.nameUUIDFromBytes(Secrets.utf8("pausa:" + id + ":" + action));
    }

    @Transactional
    public void decide(Owner actor, UUID id, String action) {
        Case snapshot = get(actor, id);
        Target previous = target(snapshot.receiverId());
        var account = identities.lock(previous.owner(), identities.require(previous.owner()).epoch());
        Case request = get(actor, id);
        Target target = target(request.receiverId());
        if (!"PENDING".equals(request.state()) || !"ACTIVE".equals(target.state())) {
            throw ApiProblem.conflict("La pausa ya fue resuelta o el receptor dejó de estar vigente.");
        }
        String state = "REJECT".equals(action) ? "REJECTED" : "PAUSED";
        if ("PAUSED".equals(state)) {
            jdbc.sql("""
                    UPDATE bank_receivers SET state='SUSPENDED',decision_reason='INCIDENTE' WHERE id=:id
                    """).param("id", request.receiverId()).update();
            jdbc.sql("UPDATE merchants SET bank_account=NULL WHERE id=:owner AND origin='SELF' AND bank_account=:reference")
                    .param("owner", target.owner()).param("reference", target.reference()).update();
            identities.invalidate(account, id, true, "INCIDENTE");
            identities.notice(account, id, "RECEPTOR_SUSPENDIDO");
        }
        jdbc.sql("UPDATE receiver_incidents SET state=:state WHERE id=:id").param("id", id).param("state", state).update();
        audit.record(target.owner(), actor.id(), id, "PAUSA_DECIDIDA", "PENDING", state, "INCIDENTE", target.version());
    }

    private Case get(Owner actor, UUID id) {
        if (!"APPROVE".equals(actor.duty())) {
            throw AccountAccess.forbidden();
        }
        return jdbc.sql(QUERY + " WHERE id=:id AND approver_id=:actor").param("id", id).param("actor", actor.id())
                .query(ReceiverIncidents::row).optional().orElseThrow(ApiProblem::missing);
    }

    private Target target(UUID id) {
        return jdbc.sql("""
                SELECT merchant_id,approver_id,reference,version,state FROM bank_receivers WHERE id=:id
                """).param("id", id).query((row, i) -> new Target(row.getObject(1, UUID.class),
                        row.getObject(2, UUID.class), row.getString(3), row.getLong(4), row.getString(5)))
                .optional().orElseThrow(ApiProblem::missing);
    }

    private static Case row(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Case(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getString(3),
                row.getObject(4, OffsetDateTime.class));
    }
}
