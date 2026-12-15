package mx.aparta.identity;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import mx.aparta.audit.AccountAudit;
import mx.aparta.identity.AccountProofs.Destination;
import mx.aparta.identity.AccountProofs.Purpose;
import mx.aparta.receivers.ReceiverRecords;
import mx.aparta.shared.ApiProblem;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountIdentity {
    public record Identity(UUID id, String login, String name, String hash, String emailCiphertext,
                           long epoch, OffsetDateTime bankBlockedUntil, String notice, OffsetDateTime recoveringUntil) {}
    record Signup(UUID id, String login, String name, String email, String emailKey,
                  OffsetDateTime verified, String notice, OffsetDateTime consentedAt, OffsetDateTime expires) {}
    public record Enrollment(UUID id, long epoch, List<String> recoveryCodes) {}

    private final JdbcClient jdbc;
    private final AccountCrypto crypto;
    private final AccountSettings settings;
    private final AccountProofs proofs;
    private final AccountAudit audit;
    private final AccountNotices notices;
    private final ReceiverRecords receivers;
    private final AccountIdentifiers identifiers;

    AccountIdentity(JdbcClient jdbc, AccountCrypto crypto, AccountSettings settings, AccountProofs proofs,
                    AccountAudit audit, AccountNotices notices, ReceiverRecords receivers, AccountIdentifiers identifiers) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.settings = settings;
        this.proofs = proofs;
        this.audit = audit;
        this.notices = notices;
        this.receivers = receivers;
        this.identifiers = identifiers;
    }

    @Transactional
    public UUID start(String login, String name, String email, String notice, boolean consent, String ip, UUID replaced) {
        settings.requireRegistration();
        String user = AccountCrypto.username(login);
        String label = AccountCrypto.label(name, 120, "Escribe un nombre comercial válido.");
        String contact = AccountCrypto.email(email);
        settings.requireNotice(notice, consent);
        UUID id = UUID.randomUUID();
        OffsetDateTime now = proofs.now();
        String emailKey = crypto.digest("email-index", contact);
        identifiers.lock("email", emailKey);
        identifiers.lock("login", user);
        if (replaced != null) {
            jdbc.sql("DELETE FROM account_signups WHERE id=:id").param("id", replaced).update();
            proofs.remove(replaced);
        }
        identifiers.removeExpired(user, emailKey);
        int reserved = jdbc.sql("""
                INSERT INTO account_signups (id,login,display_name,email_ciphertext,email_key,notice_version,consented_at,expires_at)
                SELECT :id,:login,:name,:email,:key,:notice,:now,:expires
                WHERE NOT EXISTS (SELECT 1 FROM merchants WHERE login=:login)
                    AND NOT EXISTS (SELECT 1 FROM account_profiles WHERE email_key=:key)
                ON CONFLICT DO NOTHING
                """).param("id", id).param("login", user).param("name", label).param("email", crypto.protect(id, "email", contact))
                .param("key", emailKey).param("notice", notice)
                .param("now", now).param("expires", now.plusHours(24)).update();
        if (reserved == 1) {
            if (proofs.send(new Destination(id, Purpose.SIGNUP, contact), ip)) {
                audit.record(id, null, id, "REGISTRO_INICIADO", null, "PENDIENTE_CORREO", null, 0L);
            } else {
                jdbc.sql("DELETE FROM account_signups WHERE id=:id").param("id", id).update();
                proofs.remove(id);
            }
        }
        return id;
    }

    Destination signupContact(UUID id) {
        settings.requireRegistration();
        Signup signup = signup(id, false);
        if (signup == null) {
            return null;
        }
        settings.requireNotice(signup.notice(), true);
        return new Destination(id, Purpose.SIGNUP, crypto.reveal(id, "email", signup.email()));
    }

    @Transactional
    public void cancelSignup(UUID id) {
        jdbc.sql("DELETE FROM account_signups WHERE id=:id").param("id", id).update();
        proofs.remove(id);
    }

    boolean signupVerified(UUID id) {
        Signup signup = signup(id, false);
        return signup != null && signup.verified() != null;
    }

    @Transactional
    public boolean verifySignup(UUID id, String code) {
        settings.requireRegistration();
        Signup signup = signup(id, true);
        if (signup == null || signup.verified() != null) {
            return false;
        }
        settings.requireNotice(signup.notice(), true);
        if (!proofs.verify(new Destination(id, Purpose.SIGNUP, crypto.reveal(id, "email", signup.email())), code)) {
            return false;
        }
        jdbc.sql("UPDATE account_signups SET email_verified_at=:now WHERE id=:id")
                .param("id", id).param("now", proofs.now()).update();
        audit.record(id, null, id, "CORREO_VERIFICADO", "PENDIENTE_CORREO", "PENDIENTE_MFA", null, 0L);
        return true;
    }

    Signup pending(UUID id) {
        settings.requireRegistration();
        Signup signup = signup(id, false);
        if (signup == null || signup.verified() == null) {
            throw ApiProblem.conflict("Confirma el correo antes de crear tu passkey.");
        }
        settings.requireNotice(signup.notice(), true);
        return signup;
    }

    @Transactional
    public Enrollment enroll(UUID id, String password, AccountWebAuthn.NewKey key) {
        settings.requireRegistration();
        Signup signup = signup(id, true);
        if (signup == null || signup.verified() == null) {
            throw ApiProblem.conflict("Completa la verificación del correo.");
        }
        settings.requireNotice(signup.notice(), true);
        try {
            jdbc.sql("""
                    INSERT INTO merchants (id,login,display_name,password_hash,enabled,origin)
                    VALUES (:id,:login,:name,:hash,true,'SELF')
                    """).param("id", id).param("login", signup.login()).param("name", signup.name())
                    .param("hash", crypto.hashPassword(password, signup.login())).update();
            jdbc.sql("""
                    INSERT INTO account_profiles (merchant_id,email_ciphertext,email_key,notice_version,
                        email_verified_at,consented_at)
                    VALUES (:id,:email,:key,:notice,:verified,:consented)
                    """).param("id", id).param("email", signup.email()).param("key", signup.emailKey())
                    .param("notice", signup.notice()).param("verified", signup.verified())
                    .param("consented", signup.consentedAt()).update();
            addKey(id, key);
        } catch (DuplicateKeyException conflict) {
            throw ApiProblem.conflict("El registro ya no está disponible para los datos indicados.");
        }
        jdbc.sql("DELETE FROM account_signups WHERE id=:id").param("id", id).update();
        proofs.remove(id);
        audit.record(id, id, id, "CUENTA_ACTIVADA", "PENDIENTE_MFA", "ACTIVA", null, 0L);
        return new Enrollment(id, 0L, generateCodes(id));
    }

    Identity byLogin(String login) {
        return !settings.accounts() ? null : find("m.login=:value", login.strip().toLowerCase(java.util.Locale.ROOT));
    }

    Identity byEmail(String contact) {
        return find("p.email_key=:value", crypto.digest("email-index", contact));
    }

    public Identity require(UUID id) {
        Identity identity = find("m.id=:value", id);
        if (identity == null) {
            throw AccountAccess.unauthorized();
        }
        return identity;
    }

    public Identity lock(UUID id, long epoch) {
        jdbc.sql("SELECT id FROM merchants WHERE id=:id AND enabled AND origin='SELF' FOR NO KEY UPDATE")
                .param("id", id).query(UUID.class).optional().orElseThrow(AccountAccess::unauthorized);
        Identity identity = require(id);
        if (identity.epoch() != epoch) {
            throw AccountAccess.unauthorized();
        }
        return identity;
    }

    void verifyPassword(Identity identity, String password) {
        switch (proofs.password(identity.id().toString(), password, identity.hash())) {
            case THROTTLED -> {
                audit.record(identity.id(), null, null, "LIMITE_AUTENTICACION", null, null, "INTENTOS", identity.epoch());
                throw AccountProofs.limit();
            }
            case REJECTED -> throw AccountAccess.unauthorized();
            case MATCH -> { }
        }
    }

    public String contact(Identity identity) {
        return crypto.reveal(identity.id(), "email", identity.emailCiphertext());
    }

    public static String mask(String contact) {
        return contact.substring(0, 1) + "•••" + contact.substring(contact.indexOf('@'));
    }

    void addKey(UUID id, AccountWebAuthn.NewKey key) {
        try {
            jdbc.sql("""
                    INSERT INTO account_passkeys (credential_id,merchant_id,public_key,counter,backup_eligible,backed_up)
                    VALUES (:credential,:id,:key,:counter,:eligible,:backed)
                    """).param("credential", key.id()).param("id", id).param("key", key.publicKey())
                    .param("counter", key.counter()).param("eligible", key.backupEligible()).param("backed", key.backedUp())
                    .update();
        } catch (DuplicateKeyException failure) {
            throw ApiProblem.conflict("La passkey ya está registrada.");
        }
    }

    List<String> generateCodes(UUID id) {
        jdbc.sql("DELETE FROM account_recovery_codes WHERE merchant_id=:id").param("id", id).update();
        List<String> codes = new ArrayList<>(10);
        for (int i = 0; i < 10; i++) {
            String code = AccountCrypto.randomToken(16);
            jdbc.sql("INSERT INTO account_recovery_codes (merchant_id,digest) VALUES (:id,:digest)")
                    .param("id", id).param("digest", recoveryDigest(id, code)).update();
            codes.add(code);
        }
        return List.copyOf(codes);
    }

    boolean consumeRecoveryCode(UUID id, String code) {
        return code != null && code.matches("[A-Za-z0-9_-]{22}") && jdbc.sql("""
                DELETE FROM account_recovery_codes WHERE merchant_id=:id AND digest=:digest
                """).param("id", id).param("digest", recoveryDigest(id, code)).update() == 1;
    }

    private String recoveryDigest(UUID id, String code) {
        return crypto.digest("recovery-code", id + ":" + code);
    }

    public void invalidate(Identity identity, UUID caseId, boolean bankCooldown, String reason) {
        UUID id = identity.id();
        jdbc.sql("""
                UPDATE account_profiles SET epoch=epoch+1,
                    bank_block_until=CASE WHEN :cooldown THEN greatest(bank_block_until,:until) ELSE bank_block_until END
                    WHERE merchant_id=:id
                """).param("id", id).param("cooldown", bankCooldown).param("until", proofs.now().plusHours(48)).update();
        jdbc.sql("""
                DELETE FROM account_email_proofs WHERE flow_id IN (
                    SELECT id FROM account_changes WHERE merchant_id=:id UNION ALL
                    SELECT id FROM account_recovery_requests WHERE merchant_id=:id)
                """).param("id", id).update();
        jdbc.sql("DELETE FROM account_changes WHERE merchant_id=:id").param("id", id).update();
        jdbc.sql("""
                DELETE FROM account_recovery_requests WHERE merchant_id=:id AND id<>:case AND kind<>'REVIEW'
                """).param("id", id).param("case", caseId).update();
        receivers.revokePending(id, reason);
        audit.record(id, id, caseId, "SESIONES_REVOCADAS", null, "ACTIVA", reason, identity.epoch() + 1);
    }

    public void notice(Identity identity, UUID caseId, String purpose) {
        notices.deliver(contact(identity), caseId, purpose);
    }

    private Signup signup(UUID id, boolean lock) {
        if (id == null) {
            throw AccountAccess.unauthorized();
        }
        String select = """
                SELECT id,login,display_name,email_ciphertext,email_key,email_verified_at,notice_version,consented_at,expires_at
                FROM account_signups WHERE id=:id
                """;
        return jdbc.sql(lock ? select + " FOR UPDATE" : select).param("id", id).query((row, i) ->
                new Signup(row.getObject(1, UUID.class), row.getString(2), row.getString(3), row.getString(4),
                        row.getString(5), row.getObject(6, OffsetDateTime.class), row.getString(7),
                        row.getObject(8, OffsetDateTime.class), row.getObject(9, OffsetDateTime.class)))
                .optional().filter(value -> value.expires().isAfter(proofs.now())).orElse(null);
    }

    private Identity find(String predicate, Object value) {
        return jdbc.sql("""
                SELECT m.id,m.login,m.display_name,m.password_hash,p.email_ciphertext,p.epoch,
                    p.bank_block_until,p.notice_version,p.recovery_until
                FROM account_profiles p JOIN merchants m ON m.id=p.merchant_id
                WHERE m.enabled AND m.origin='SELF' AND
                """ + predicate).param("value", value).query((row, i) -> new Identity(row.getObject(1, UUID.class),
                        row.getString(2), row.getString(3), row.getString(4), row.getString(5), row.getLong(6),
                        row.getObject(7, OffsetDateTime.class), row.getString(8),
                        row.getObject(9, OffsetDateTime.class))).optional().orElse(null);
    }
}
