package mx.aparta.identity;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import mx.aparta.audit.AccountAudit;
import mx.aparta.identity.AccountIdentity.Identity;
import mx.aparta.identity.AccountProofs.Destination;
import mx.aparta.identity.AccountProofs.Purpose;
import mx.aparta.shared.ApiProblem;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class AccountRecovery {
    enum Kind { PASSWORD, FACTOR, REVIEW }
    record Recovery(UUID id, UUID merchant, Kind kind, Long epoch, String status, OffsetDateTime expiry) {}

    private final JdbcClient jdbc;
    private final AccountIdentity identities;
    private final AccountCrypto crypto;
    private final AccountProofs proofs;
    private final AccountAudit audit;
    private final AccountSettings settings;

    AccountRecovery(JdbcClient jdbc, AccountIdentity identities, AccountCrypto crypto, AccountProofs proofs,
                    AccountAudit audit, AccountSettings settings) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.crypto = crypto;
        this.proofs = proofs;
        this.audit = audit;
        this.settings = settings;
    }

    @Transactional
    public UUID start(String email, Kind kind, String ip) {
        settings.requireAccounts();
        if (kind == null) {
            throw ApiProblem.invalid("Elige la credencial que necesitas recuperar.");
        }
        String contact = AccountCrypto.email(email);
        Identity identity = identities.byEmail(contact);
        UUID id = UUID.randomUUID();
        String status = kind == Kind.REVIEW ? "REVIEW" : "PENDING";
        jdbc.sql("""
                INSERT INTO account_recovery_requests(id,merchant_id,kind,epoch,status,expires_at)
                VALUES (:id,:owner,:kind,:epoch,:status,:expires)
                """).param("id", id).param("owner", identity == null ? null : identity.id())
                .param("kind", kind.name()).param("epoch", identity == null ? null : identity.epoch())
                .param("status", status).param("expires", proofs.now().plusMinutes(kind == Kind.REVIEW ? 1440 : 20)).update();
        if (identity != null) {
            if (kind == Kind.PASSWORD) {
                proofs.send(new Destination(id, Purpose.RECOVERY, contact), ip);
            }
            audit.record(identity.id(), null, id, "RECUPERACION_INICIADA", null, status, kind.name(), identity.epoch());
        }
        return id;
    }

    Destination destination(UUID id) {
        Recovery recovery = get(id);
        if (recovery.merchant() == null || recovery.kind() != Kind.PASSWORD || !"PENDING".equals(recovery.status())) {
            return null;
        }
        Identity identity = identities.require(recovery.merchant());
        return identity.epoch() == recovery.epoch()
                ? new Destination(id, Purpose.RECOVERY, identities.contact(identity)) : null;
    }

    Recovery eligible(UUID id, Kind kind, String status) {
        Recovery recovery = get(id);
        if (recovery.merchant() == null || recovery.kind() != kind || !status.equals(recovery.status())) {
            throw AccountAccess.unauthorized();
        }
        Identity identity = identities.require(recovery.merchant());
        if (identity.epoch() != recovery.epoch()) {
            throw AccountAccess.unauthorized();
        }
        if (status.equals("PENDING") && kind == Kind.PASSWORD) {
            proofs.require(new Destination(id, Purpose.RECOVERY, identities.contact(identity)), 5);
        }
        return recovery;
    }

    void verifyFactorPassword(UUID id, String password) {
        Recovery recovery = eligible(id, Kind.FACTOR, "PENDING");
        identities.verifyPassword(identities.require(recovery.merchant()), password);
    }

    @Transactional
    public void verifyRecoveryCode(UUID id, String code) {
        Recovery recovery = eligible(id, Kind.FACTOR, "PENDING");
        Identity identity = identities.lock(recovery.merchant(), recovery.epoch());
        if (!identities.consumeRecoveryCode(identity.id(), code)) {
            throw AccountAccess.unauthorized();
        }
        identities.invalidate(identity, id, true, "RECUPERACION_FACTOR");
        jdbc.sql("UPDATE account_profiles SET recovery_until=:end WHERE merchant_id=:id")
                .param("end", proofs.now().plusMinutes(5)).param("id", identity.id()).update();
        jdbc.sql("UPDATE account_recovery_requests SET status='VERIFIED',epoch=:epoch,expires_at=:end WHERE id=:id")
                .param("epoch", identity.epoch() + 1).param("end", proofs.now().plusMinutes(5)).param("id", id).update();
        identities.notice(identity, id, "RECUPERACION_EN_CURSO");
    }

    @Transactional
    public void password(UUID id, String value) {
        Recovery recovery = eligible(id, Kind.PASSWORD, "PENDING");
        Identity identity = identities.lock(recovery.merchant(), recovery.epoch());
        jdbc.sql("UPDATE merchants SET password_hash=:hash WHERE id=:id")
                .param("hash", crypto.hashPassword(value, identity.login())).param("id", identity.id()).update();
        complete(identity, id, Kind.PASSWORD);
    }

    @Transactional
    public List<String> factor(UUID id, AccountWebAuthn.NewKey key) {
        Recovery recovery = eligible(id, Kind.FACTOR, "VERIFIED");
        Identity identity = identities.lock(recovery.merchant(), recovery.epoch());
        jdbc.sql("UPDATE account_passkeys SET revoked_at=clock_timestamp() WHERE merchant_id=:id AND revoked_at IS NULL")
                .param("id", identity.id()).update();
        identities.addKey(identity.id(), key);
        List<String> codes = identities.generateCodes(identity.id());
        complete(identity, id, Kind.FACTOR);
        return codes;
    }

    private void complete(Identity identity, UUID id, Kind kind) {
        identities.invalidate(identity, id, true, "RECUPERACION_" + kind.name());
        jdbc.sql("UPDATE account_profiles SET recovery_until=NULL WHERE merchant_id=:id").param("id", identity.id()).update();
        jdbc.sql("UPDATE account_recovery_requests SET status='COMPLETE' WHERE id=:id").param("id", id).update();
        identities.notice(identity, id, "RECUPERACION_COMPLETADA");
        audit.record(identity.id(), identity.id(), id, "RECUPERACION_COMPLETADA", null, "COMPLETE", kind.name(), identity.epoch() + 1);
    }

    private Recovery get(UUID id) {
        return jdbc.sql("""
                SELECT id,merchant_id,kind,epoch,status,expires_at FROM account_recovery_requests
                WHERE id=:id AND expires_at>:now
                """).param("id", id).param("now", proofs.now()).query((row, i) ->
                new Recovery(row.getObject(1, UUID.class), row.getObject(2, UUID.class), Kind.valueOf(row.getString(3)),
                        row.getObject(4, Long.class), row.getString(5), row.getObject(6, OffsetDateTime.class)))
                .optional().orElseThrow(ApiProblem::missing);
    }
}
