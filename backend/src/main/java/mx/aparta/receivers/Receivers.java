package mx.aparta.receivers;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mx.aparta.audit.AccountAudit;
import mx.aparta.identity.AccountAccess;
import mx.aparta.identity.AccountAccess.Owner;
import mx.aparta.identity.AccountCrypto;
import mx.aparta.identity.AccountIdentity;
import mx.aparta.identity.AccountIdentity.Identity;
import mx.aparta.identity.AccountProofs;
import mx.aparta.identity.AccountSettings;
import mx.aparta.receivers.ReceiverProvider.Activation;
import mx.aparta.receivers.ReceiverProvider.Proposal;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.Secrets;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Receivers {
    private static final Map<String, String> LOCAL_BANKS = Map.of("000", "Banco de prueba APARTA", "999", "Cooperativa de prueba");
    public record Request(String bankCode, String alias, String holder, String entity, String clabe, String notice, boolean consent) {}
    public record View(UUID id, long version, String state, String entity, String bank, String lastFour, boolean providerActive,
                       boolean ownershipVerified, OffsetDateTime eligibleAt, String assignedDuty, String reason) {}
    public record Summary(View active, View candidate, View lastClosed, boolean replacing) {}
    public record Decision(long version, String action, UUID evidenceId, String reason) {}
    private static final List<String> REJECTION_REASONS =
            List.of("DATOS_DISCREPANTES", "EVIDENCIA_INSUFICIENTE", "SIN_TITULARIDAD");

    public static UUID reviewIntent(UUID id, Decision decision) {
        if (decision == null || decision.action() == null || !List.of("REJECT", "VERIFY", "APPROVE").contains(decision.action())
                || ("REJECT".equals(decision.action()) && !REJECTION_REASONS.contains(decision.reason() == null ? "" : decision.reason()))
                || (!"REJECT".equals(decision.action()) && decision.reason() != null)) {
            throw ApiProblem.invalid("Selecciona una decisión válida.");
        }
        return UUID.nameUUIDFromBytes(Secrets.utf8(id + ":" + decision.version() + ":" + decision.action()
                + ":" + decision.evidenceId() + ":" + decision.reason()));
    }
    private record Receiver(UUID id, UUID owner, long version, long epoch, String state, String entity, String lastFour,
                            String mac, String session, String codeRef, String notice, boolean codi, UUID replay,
                            UUID reviewer, UUID approver, UUID evidence, OffsetDateTime eligibleAt, OffsetDateTime expiry,
                            String bank, String reason) {}
    private static final String CANDIDATE = "('PENDING','REVIEW','UNCERTAIN','WAITING')";
    private static final String SELECT = """
            SELECT id,merchant_id,version,epoch,state,entity,last_four,proposed_mac,session_key,reference,notice_version,
                codi_active,submitted_key,reviewer_id,approver_id,evidence_id,eligible_at,expires_at,
                bank_code,decision_reason FROM bank_receivers
            """;
    private final JdbcClient jdbc;
    private final AccountIdentity identities;
    private final AccountProofs proofs;
    private final AccountCrypto crypto;
    private final AccountSettings settings;
    private final AccountAudit audit;
    private final ReceiverProvider provider;

    Receivers(JdbcClient jdbc, AccountIdentity identities, AccountProofs proofs, AccountCrypto crypto,
              AccountSettings settings, AccountAudit audit, ReceiverProvider provider) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.proofs = proofs;
        this.crypto = crypto;
        this.settings = settings;
        this.audit = audit;
        this.provider = provider;
    }

    @Transactional
    public View propose(Owner actor, String session, Request request, UUID key) {
        Identity identity = identities.lock(actor.id(), actor.epoch());
        permitBank(identity);
        Proposal proposal = validate(request);
        var previous = jdbc.sql(SELECT + " WHERE merchant_id=:owner AND request_key=:key")
                .param("owner", actor.id()).param("key", key).query(Receivers::map).optional().orElse(null);
        if (previous != null) {
            if (!previous.session().equals(session) || previous.epoch() != actor.epoch()
                    || !crypto.matchesDigest(previous.mac(), mac(actor.id(), previous.id(), proposal))) {
                throw ApiProblem.conflict("La clave de solicitud corresponde a otros datos.");
            }
            return view(previous, null);
        }
        UUID id = UUID.randomUUID();
        try {
            long version = jdbc.sql("""
                    INSERT INTO bank_receivers (id,merchant_id,request_key,epoch,state,proposed_mac,bank_fingerprint,
                        bank_code,entity,last_four,session_key,notice_version,consented_at,expires_at)
                    VALUES (:id,:owner,:key,:epoch,'PENDING',:mac,:fingerprint,:bank,:entity,:last,:session,:notice,:now,:expires)
                    RETURNING version
                    """).param("id", id).param("owner", actor.id()).param("key", key).param("epoch", actor.epoch())
                    .param("mac", mac(actor.id(), id, proposal)).param("fingerprint", crypto.digest("clabe", proposal.clabe()))
                    .param("bank", proposal.bankCode()).param("entity", proposal.entity())
                    .param("last", proposal.clabe().substring(14)).param("session", session)
                    .param("notice", request.notice()).param("now", proofs.now()).param("expires", proofs.now().plusHours(2))
                    .query(Long.class).single();
            audit.record(actor.id(), actor.id(), id, "RECEPTOR_PROPUESTO", null, "PENDING", "CONSENTIMIENTO", version);
        } catch (DuplicateKeyException conflict) {
            throw ApiProblem.conflict("Ya hay una solicitud abierta o la cuenta indicada está vinculada.");
        }
        return view(get(id), null);
    }

    public void authorizeBank(Owner actor, String session, UUID id) {
        Identity identity = identities.require(actor.id());
        permitBank(identity);
        pending(identity, session, id);
    }

    @Transactional
    public View submit(Owner actor, String session, UUID id, long version, UUID key, Request request, Runnable confirm) {
        Identity identity = identities.lock(actor.id(), actor.epoch());
        Receiver receiver = owner(id, actor.id());
        Proposal proposal = validate(request);
        boolean sameProposal = receiver.version() == version && receiver.notice().equals(request.notice())
                && crypto.matchesDigest(receiver.mac(), mac(actor.id(), id, proposal));
        if (key.equals(receiver.replay()) && version == receiver.version() && receiver.session().equals(session)) {
            if (!sameProposal) {
                throw ApiProblem.conflict("La clave de envío corresponde a otros datos.");
            }
            return view(receiver, null);
        }
        permitBank(identity);
        pending(identity, session, id);
        if (!sameProposal) {
            throw ApiProblem.conflict("Los datos no coinciden con la propuesta. Cancela el caso y verifica uno nuevo.");
        }
        confirm.run();
        UUID reviewer = reviewer("REVIEW", actor.id());
        UUID approver = reviewer("APPROVE", actor.id());
        ReceiverProvider.Result result = provider.enroll(id, proposal);
        String next = result.activation() == Activation.UNCERTAIN ? "UNCERTAIN" : "REVIEW";
        jdbc.sql("""
                UPDATE bank_receivers SET reference=:reference,holder_label=:label,codi_active=:active,
                    state=:state,reviewer_id=:reviewer,approver_id=:approver,submitted_key=:key,expires_at=:end
                WHERE id=:id
                """).param("id", id).param("reference", result.reference()).param("label", result.verifiedPublicLabel())
                .param("active", result.activation() == Activation.ACTIVE).param("state", next)
                .param("reviewer", reviewer).param("approver", approver).param("key", key)
                .param("end", proofs.now().plusDays(7)).update();
        proofs.remove(id);
        identities.notice(identity, id, "RECEPTOR_EN_TRAMITE");
        audit.record(actor.id(), actor.id(), id, "RECEPTOR_PRESENTADO", "PENDING", next, result.activation().name(), version);
        return view(get(id), null);
    }

    public Summary summary(UUID merchant) {
        List<Receiver> values = jdbc.sql(SELECT + " WHERE merchant_id=:owner AND (state='ACTIVE' OR state IN " + CANDIDATE + ")")
                .param("owner", merchant).query(Receivers::map).list();
        View current = values.stream().filter(value -> "ACTIVE".equals(value.state())).findFirst()
                .map(value -> view(value, null)).orElse(null);
        View candidate = values.stream().filter(value -> !"ACTIVE".equals(value.state())).findFirst()
                .map(value -> view(value, null)).orElse(null);
        View lastClosed = jdbc.sql(SELECT + """
                WHERE merchant_id=:owner AND state IN ('REJECTED','CANCELLED','EXPIRED','SUSPENDED')
                ORDER BY version DESC LIMIT 1
                """).param("owner", merchant).query(Receivers::map).optional().map(value -> view(value, null)).orElse(null);
        return new Summary(current, candidate, lastClosed, current != null || hadReceiver(merchant));
    }

    @Transactional
    public View read(Owner actor, UUID id) {
        Receiver receiver = get(id);
        if (actor.duty() == null) {
            if (!receiver.owner().equals(actor.id())) {
                throw ApiProblem.missing();
            }
        } else {
            assertReviewer(actor, receiver);
            audit.record(receiver.owner(), actor.id(), id, "REVISION_CONSULTADA", null, receiver.state(), actor.duty(), receiver.version());
        }
        return view(receiver, actor.duty());
    }

    @Transactional
    public List<View> reviews(Owner actor) {
        if (actor.duty() == null) {
            throw AccountAccess.forbidden();
        }
        List<Receiver> cases = jdbc.sql(SELECT + """
                WHERE state IN ('REVIEW','UNCERTAIN','WAITING')
                    AND ((:duty='REVIEW' AND reviewer_id=:actor) OR (:duty='APPROVE' AND approver_id=:actor))
                ORDER BY version DESC LIMIT 30
                """).param("duty", actor.duty()).param("actor", actor.id()).query(Receivers::map).list();
        for (Receiver receiver : cases) {
            audit.record(receiver.owner(), actor.id(), receiver.id(), "REVISION_CONSULTADA", null, receiver.state(),
                    actor.duty(), receiver.version());
        }
        return cases.stream().map(value -> view(value, actor.duty())).toList();
    }

    public void authorizeReview(Owner actor, UUID id) {
        assertReviewer(actor, get(id));
    }

    @Transactional
    public void decide(Owner actor, UUID id, Decision decision) {
        Receiver first = get(id);
        assertReviewer(actor, first);
        Identity identity = identities.lock(first.owner(), first.epoch());
        Receiver receiver = get(id);
        assertReviewer(actor, receiver);
        permitBank(identity);
        if (receiver.version() != decision.version() || !receiver.expiry().isAfter(proofs.now())
                || !"REVIEW".equals(receiver.state())) {
            throw ApiProblem.conflict("El caso ya no está disponible para esta decisión.");
        }
        if ("REJECT".equals(decision.action())) {
            transition(receiver, actor.id(), "REJECTED", decision.reason());
            identities.notice(identity, id, "RECEPTOR_RECHAZADO");
        } else if ("VERIFY".equals(decision.action()) && "REVIEW".equals(actor.duty())
                && receiver.evidence() == null && decision.evidenceId() != null && receiver.codeRef() != null) {
            int claimed = jdbc.sql("""
                    UPDATE bank_ownership_fixtures SET claimed_at=:now
                    WHERE id=:evidence AND receiver_id=:case AND reference=:reference AND claimed_at IS NULL
                    """).param("now", proofs.now()).param("evidence", decision.evidenceId()).param("case", id)
                    .param("reference", receiver.codeRef()).update();
            if (claimed != 1) {
                throw ApiProblem.conflict("La evidencia sintética no corresponde a este receptor.");
            }
            jdbc.sql("UPDATE bank_receivers SET ownership_verified_at=:now,evidence_id=:evidence WHERE id=:id")
                    .param("id", id).param("now", proofs.now()).param("evidence", decision.evidenceId()).update();
            audit.record(receiver.owner(), actor.id(), id, "TITULARIDAD_VERIFICADA", "REVIEW", "REVIEW",
                    "EVIDENCIA_SINTETICA", receiver.version());
        } else if ("APPROVE".equals(decision.action()) && "APPROVE".equals(actor.duty())
                && receiver.codi() && receiver.evidence() != null && decision.evidenceId() == null) {
            OffsetDateTime now = proofs.now();
            boolean replacing = hadReceiver(receiver.owner());
            jdbc.sql("UPDATE bank_receivers SET approved_at=:now,eligible_at=:eligible,state='WAITING' WHERE id=:id")
                    .param("id", id).param("now", now).param("eligible", replacing ? now.plusHours(24) : now).update();
            identities.notice(identity, id, "RECEPTOR_APROBADO");
            audit.record(receiver.owner(), actor.id(), id, "RECEPTOR_APROBADO", "REVIEW", "WAITING",
                    "DOBLE_CONTROL", receiver.version());
            if (!replacing) {
                promote(identity, get(id), actor.id());
            }
        } else {
            throw ApiProblem.conflict("El caso requiere la verificación y aprobación correspondientes.");
        }
    }

    @Transactional
    public void cancel(Owner actor, UUID id, long version) {
        Identity identity = identities.lock(actor.id(), actor.epoch());
        Receiver receiver = owner(id, actor.id());
        if (receiver.version() != version || !List.of("PENDING", "REVIEW", "UNCERTAIN", "WAITING").contains(receiver.state())) {
            throw ApiProblem.conflict("El receptor ya no se puede cancelar.");
        }
        transition(receiver, actor.id(), "CANCELLED", "DESISTIMIENTO");
        proofs.remove(id);
        identities.notice(identity, id, "RECEPTOR_CANCELADO");
    }

    @Transactional
    public void promoteReady(UUID id) {
        Receiver snapshot = get(id);
        Identity identity = identities.lock(snapshot.owner(), snapshot.epoch());
        Receiver target = get(id);
        if (("WAITING".equals(target.state()) && !target.expiry().isAfter(proofs.now()))
                || (List.of("PENDING", "REVIEW", "UNCERTAIN").contains(target.state()) && !target.expiry().isAfter(proofs.now()))) {
            transition(target, null, "EXPIRED", "PLAZO_AGOTADO");
            proofs.remove(id);
            return;
        }
        if ("WAITING".equals(target.state()) && target.eligibleAt() != null && !target.eligibleAt().isAfter(proofs.now())
                && (hadReceiver(identity.id()) ? settings.replacements() : settings.onboarding())) {
            promote(identity, target, null);
        }
    }

    List<UUID> due() {
        return jdbc.sql("""
                SELECT id FROM bank_receivers
                WHERE (state='WAITING' AND eligible_at<=:now)
                    OR (state IN ('PENDING','REVIEW','UNCERTAIN') AND expires_at<=:now)
                ORDER BY version LIMIT 100
                """).param("now", proofs.now()).query(UUID.class).list();
    }

    private void promote(Identity identity, Receiver receiver, UUID actor) {
        if (!receiver.codi() || receiver.evidence() == null || receiver.codeRef() == null
                || identity.epoch() != receiver.epoch() || blocked(identity)) {
            return;
        }
        List<UUID> replaced = jdbc.sql("""
                UPDATE bank_receivers SET state='REPLACED' WHERE merchant_id=:owner AND state='ACTIVE' RETURNING id
                """).param("owner", receiver.owner()).query(UUID.class).list();
        jdbc.sql("UPDATE merchants SET bank_account=:bank WHERE id=:id AND origin='SELF'")
                .param("bank", receiver.codeRef()).param("id", receiver.owner()).update();
        transition(receiver, actor, "ACTIVE", "VERIFICADO");
        for (UUID id : replaced) {
            Receiver old = get(id);
            audit.record(receiver.owner(), actor, id, "RECEPTOR_REEMPLAZADO", "ACTIVE", "REPLACED", null, old.version());
        }
        identities.notice(identity, receiver.id(), "RECEPTOR_VIGENTE");
    }

    private void transition(Receiver receiver, UUID actor, String next, String reason) {
        jdbc.sql("UPDATE bank_receivers SET state=:next,decision_reason=:reason WHERE id=:id")
                .param("id", receiver.id()).param("next", next).param("reason", reason).update();
        audit.record(receiver.owner(), actor, receiver.id(), "ESTADO_RECEPTOR", receiver.state(), next, reason, receiver.version());
    }

    private boolean hadReceiver(UUID merchant) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM bank_receivers WHERE merchant_id=:id
                    AND state IN ('ACTIVE','REPLACED','SUSPENDED'))
                """)
                .param("id", merchant).query(Boolean.class).single();
    }

    private void permitBank(Identity identity) {
        settings.requireBank(hadReceiver(identity.id()));
        if (blocked(identity)) {
            throw ApiProblem.conflict("El cambio bancario se encuentra en espera de seguridad.");
        }
    }

    private boolean blocked(Identity identity) {
        return identity.bankBlockedUntil() != null && identity.bankBlockedUntil().isAfter(proofs.now());
    }

    private UUID reviewer(String duty, UUID owner) {
        return jdbc.sql("""
                SELECT r.merchant_id FROM bank_reviewers r JOIN merchants m ON m.id=r.merchant_id
                WHERE r.enabled AND m.enabled AND r.duty=:duty AND r.merchant_id<>:owner ORDER BY r.merchant_id LIMIT 1
                """).param("owner", owner).param("duty", duty).query(UUID.class).optional()
                .orElseThrow(() -> ApiProblem.conflict("No hay dos funciones de revisión asignables al caso."));
    }

    private void assertReviewer(Owner actor, Receiver receiver) {
        if (!("REVIEW".equals(actor.duty()) || "APPROVE".equals(actor.duty())) || actor.id().equals(receiver.owner())) {
            throw AccountAccess.forbidden();
        }
        UUID assignee = "REVIEW".equals(actor.duty()) ? receiver.reviewer() : receiver.approver();
        if (!actor.id().equals(assignee)) {
            throw ApiProblem.missing();
        }
    }

    private Receiver pending(Identity identity, String session, UUID id) {
        Receiver receiver = owner(id, identity.id());
        if (!"PENDING".equals(receiver.state()) || !receiver.session().equals(session) || receiver.epoch() != identity.epoch()
                || !receiver.expiry().isAfter(proofs.now())) {
            throw ApiProblem.conflict("La propuesta ya no está disponible en esta sesión.");
        }
        return receiver;
    }

    private Receiver owner(UUID id, UUID merchant) {
        Receiver receiver = get(id);
        if (!receiver.owner().equals(merchant)) {
            throw ApiProblem.missing();
        }
        return receiver;
    }

    private Receiver get(UUID id) {
        return jdbc.sql(SELECT + " WHERE id=:id").param("id", id).query(Receivers::map).optional().orElseThrow(ApiProblem::missing);
    }

    private static Proposal validate(Request request) {
        if (request == null) {
            throw ApiProblem.invalid("Indica los datos de la propuesta.");
        }
        AccountIdentity.requireNotice(request.notice(), request.consent());
        String alias = AccountCrypto.label(request.alias(), 80, "Escribe un alias de cuenta válido.");
        String holder = AccountCrypto.label(request.holder(), 120, "Escribe el titular sintético.");
        if (!"PERSON".equals(request.entity()) && !"BUSINESS".equals(request.entity())) {
            throw ApiProblem.invalid("Selecciona el tipo de titular.");
        }
        String clabe = request.clabe();
        String bank = request.bankCode();
        if (bank == null || !LOCAL_BANKS.containsKey(bank) || clabe == null || !clabe.matches("[0-9]{18}")
                || !clabe.startsWith(bank) || !validCheckDigit(clabe)) {
            throw ApiProblem.invalid("Usa una CLABE sintética de 18 dígitos que corresponda al banco y tenga verificador válido.");
        }
        return new Proposal(bank, alias, holder, request.entity(), clabe);
    }

    private static boolean validCheckDigit(String clabe) {
        int[] weights = {3, 7, 1};
        int sum = 0;
        for (int i = 0; i < 17; i++) {
            sum += (clabe.charAt(i) - '0') * weights[i % weights.length] % 10;
        }
        return (10 - sum % 10) % 10 == clabe.charAt(17) - '0';
    }

    private String mac(UUID owner, UUID id, Proposal proposal) {
        return crypto.digest("bank-proposal", owner + "\n" + id + "\n" + proposal.entity() + "\n"
                + proposal.alias() + "\n" + proposal.holder() + "\n" + proposal.clabe());
    }

    private static View view(Receiver receiver, String duty) {
        return new View(receiver.id(), receiver.version(), receiver.state(), receiver.entity(), LOCAL_BANKS.get(receiver.bank()),
                receiver.lastFour(), receiver.codi(), receiver.evidence() != null, receiver.eligibleAt(), duty, receiver.reason());
    }

    private static Receiver map(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        return new Receiver(row.getObject(1, UUID.class), row.getObject(2, UUID.class), row.getLong(3), row.getLong(4),
                row.getString(5), row.getString(6), row.getString(7), row.getString(8), row.getString(9), row.getString(10),
                row.getString(11), row.getBoolean(12), row.getObject(13, UUID.class), row.getObject(14, UUID.class),
                row.getObject(15, UUID.class), row.getObject(16, UUID.class), row.getObject(17, OffsetDateTime.class),
                row.getObject(18, OffsetDateTime.class), row.getString(19), row.getString(20));
    }
}
