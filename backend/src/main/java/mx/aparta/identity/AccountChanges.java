package mx.aparta.identity;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import mx.aparta.audit.AccountAudit;
import mx.aparta.identity.AccountAccess.Owner;
import mx.aparta.identity.AccountIdentity.Identity;
import mx.aparta.identity.AccountProofs.Destination;
import mx.aparta.identity.AccountProofs.Purpose;
import mx.aparta.shared.ApiProblem;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class AccountChanges {
    enum Kind { USERNAME, NAME, EMAIL, PASSWORD, FACTOR_ADD, FACTOR_REMOVE, CODES }
    record Proposal(Kind kind, String value, long version) {}
    record Change(UUID id, Kind kind, long version, String masked, OffsetDateTime expiresAt) {}
    record Result(List<String> recoveryCodes, boolean signedOut) {}
    private record Stored(UUID id, Kind kind, String encrypted, long epoch, OffsetDateTime expires) {}

    private final JdbcClient jdbc;
    private final AccountIdentity identities;
    private final AccountCrypto crypto;
    private final AccountProofs proofs;
    private final AccountNotices notices;
    private final AccountWebAuthn webauthn;
    private final AccountAudit audit;
    private final AccountIdentifiers identifiers;

    AccountChanges(JdbcClient jdbc, AccountIdentity identities, AccountCrypto crypto, AccountProofs proofs,
                   AccountNotices notices, AccountWebAuthn webauthn, AccountAudit audit, AccountIdentifiers identifiers) {
        this.jdbc = jdbc;
        this.identities = identities;
        this.crypto = crypto;
        this.proofs = proofs;
        this.notices = notices;
        this.webauthn = webauthn;
        this.audit = audit;
        this.identifiers = identifiers;
    }

    @Transactional
    public Change start(Owner owner, String session, Proposal proposal, UUID requestKey) {
        Identity identity = identities.lock(owner.id(), owner.epoch());
        if (proposal.version() != identity.epoch()) {
            throw ApiProblem.conflict("Actualiza el perfil antes de iniciar el cambio.");
        }
        if (proposal.kind() == null) {
            throw ApiProblem.invalid("Elige el dato que deseas cambiar.");
        }
        String candidate = switch (proposal.kind()) {
            case USERNAME -> AccountCrypto.username(proposal.value());
            case NAME -> AccountCrypto.label(proposal.value(), 120, "Escribe un nombre visible válido.");
            case EMAIL -> AccountCrypto.email(proposal.value());
            case PASSWORD -> crypto.hashPassword(proposal.value(), identity.login());
            case FACTOR_REMOVE -> {
                if (proposal.value() == null || !proposal.value().matches("[A-Za-z0-9_-]{1,1364}")) {
                    throw ApiProblem.invalid("Selecciona una passkey.");
                }
                yield proposal.value();
            }
            case FACTOR_ADD, CODES -> null;
        };
        if (proposal.kind() == Kind.EMAIL && identities.contact(identity).equals(candidate)) {
            throw ApiProblem.invalid("Escribe un correo distinto del vigente.");
        }
        if (proposal.kind() == Kind.FACTOR_ADD && webauthn.factors(owner.id()).size() >= 8) {
            throw ApiProblem.conflict("Ya hay ocho passkeys registradas.");
        }
        jdbc.sql("DELETE FROM account_changes WHERE merchant_id=:owner AND expires_at<=:now")
                .param("owner", owner.id()).param("now", proofs.now()).update();
        UUID previous = jdbc.sql("SELECT id FROM account_changes WHERE merchant_id=:owner AND request_key=:key")
                .param("owner", owner.id()).param("key", requestKey).query(UUID.class).optional().orElse(null);
        if (previous != null) {
            Stored stored = get(owner, session, previous);
            String value = candidate(stored);
            boolean sameValue = stored.kind() == Kind.PASSWORD ? crypto.matches(proposal.value(), value)
                    : java.util.Objects.equals(candidate, value);
            if (stored.kind() != proposal.kind() || !sameValue) {
                throw ApiProblem.conflict("La clave de solicitud corresponde a otro cambio.");
            }
            return view(previous, stored.kind(), stored.epoch(), value, stored.expires());
        }
        UUID id = UUID.randomUUID();
        OffsetDateTime expiry = proofs.now().plusMinutes(20);
        try {
            jdbc.sql("""
                    INSERT INTO account_changes(id,request_key,merchant_id,kind,session_key,candidate,epoch,expires_at)
                    VALUES (:id,:key,:owner,:kind,:session,:candidate,:epoch,:expires)
                    """).param("id", id).param("key", requestKey).param("owner", owner.id()).param("kind", proposal.kind().name())
                    .param("session", session).param("candidate", candidate == null ? null : crypto.protect(id, "change", candidate))
                    .param("epoch", owner.epoch()).param("expires", expiry).update();
        } catch (DuplicateKeyException conflict) {
            throw ApiProblem.conflict("Ya hay un cambio pendiente para este dato.");
        }
        audit.record(owner.id(), owner.id(), id, "CAMBIO_PROPUESTO", null, "PENDING", proposal.kind().name(), owner.epoch());
        return view(id, proposal.kind(), owner.epoch(), candidate, expiry);
    }

    private static Change view(UUID id, Kind kind, long epoch, String candidate, OffsetDateTime expiry) {
        String display = switch (kind) {
            case EMAIL -> AccountIdentity.mask(candidate);
            case NAME, USERNAME -> candidate;
            default -> null;
        };
        return new Change(id, kind, epoch, display, expiry);
    }

    Destination destination(Owner owner, String session, UUID id, Purpose purpose) {
        Stored change = get(owner, session, id);
        if (change.kind() != Kind.EMAIL || (purpose != Purpose.OLD_EMAIL && purpose != Purpose.NEW_EMAIL)) {
            throw ApiProblem.missing();
        }
        String recipient = purpose == Purpose.OLD_EMAIL ? identities.contact(identities.require(owner.id()))
                : candidate(change);
        return new Destination(id, purpose, recipient);
    }

    Kind kind(Owner owner, String session, UUID id) {
        return get(owner, session, id).kind();
    }

    @Transactional
    public Result confirm(Owner owner, String session, UUID id, long version, String verifiedFactor,
                          AccountWebAuthn.NewKey newKey) {
        Identity identity = identities.lock(owner.id(), owner.epoch());
        Stored change = get(owner, session, id);
        if (version != change.epoch()) {
            throw ApiProblem.conflict("La versión del cambio ya no está vigente.");
        }
        String candidate = candidate(change);
        List<String> codes = List.of();
        boolean factorChange = change.kind() == Kind.FACTOR_ADD || change.kind() == Kind.FACTOR_REMOVE;
        boolean revoke = change.kind() != Kind.NAME;
        try {
            switch (change.kind()) {
                case USERNAME -> {
                    identifiers.lock("login", candidate);
                    if (identifiers.usernameReserved(candidate)) {
                        throw ApiProblem.conflict("El usuario indicado ya no está disponible.");
                    }
                    jdbc.sql("UPDATE merchants SET login=:value WHERE id=:id")
                            .param("value", candidate).param("id", owner.id()).update();
                }
                case NAME -> jdbc.sql("UPDATE merchants SET display_name=:value WHERE id=:id")
                        .param("value", candidate).param("id", owner.id()).update();
                case PASSWORD -> jdbc.sql("UPDATE merchants SET password_hash=:value WHERE id=:id")
                        .param("value", candidate).param("id", owner.id()).update();
                case EMAIL -> replaceEmail(identity, id, candidate);
                case FACTOR_ADD -> {
                    if (newKey == null || webauthn.factors(owner.id()).size() >= 8) {
                        throw ApiProblem.conflict("Completa el registro de una passkey alternativa.");
                    }
                    identities.addKey(owner.id(), newKey);
                }
                case FACTOR_REMOVE -> webauthn.remove(owner.id(), candidate, verifiedFactor);
                case CODES -> codes = identities.generateCodes(owner.id());
            }
        } catch (DuplicateKeyException conflict) {
            throw ApiProblem.conflict("El dato indicado ya no está disponible.");
        }
        if (revoke) {
            identities.invalidate(identity, id, factorChange, change.kind().name());
        } else {
            jdbc.sql("DELETE FROM account_changes WHERE id=:id").param("id", id).update();
        }
        proofs.remove(id);
        identities.notice(identity, id, "CAMBIO_CONFIRMADO");
        audit.record(owner.id(), owner.id(), id, "CAMBIO_CONFIRMADO", "PENDING", "COMPLETE", change.kind().name(), version);
        return new Result(codes, revoke);
    }

    @Transactional
    public void cancel(Owner owner, String session, UUID id, long version) {
        identities.lock(owner.id(), owner.epoch());
        Stored change = get(owner, session, id);
        if (version != change.epoch()) {
            throw ApiProblem.conflict("La versión del cambio ya no está vigente.");
        }
        jdbc.sql("DELETE FROM account_changes WHERE id=:id").param("id", id).update();
        proofs.remove(id);
        audit.record(owner.id(), owner.id(), id, "CAMBIO_CANCELADO", "PENDING", "CANCELLED", change.kind().name(), version);
    }

    private void replaceEmail(Identity identity, UUID id, String email) {
        proofs.require(new Destination(id, Purpose.OLD_EMAIL, identities.contact(identity)));
        proofs.require(new Destination(id, Purpose.NEW_EMAIL, email));
        String key = crypto.digest("email-index", email);
        identifiers.lock("email", key);
        if (identifiers.emailReserved(key)) {
            throw ApiProblem.conflict("El correo indicado ya no está disponible.");
        }
        jdbc.sql("""
                UPDATE account_profiles SET email_ciphertext=:cipher,email_key=:key,email_verified_at=:now WHERE merchant_id=:id
                """).param("id", identity.id()).param("cipher", crypto.protect(identity.id(), "email", email))
                .param("key", key).param("now", proofs.now()).update();
        notices.deliver(email, id, "CONTACTO_CONFIRMADO", null);
    }

    private String candidate(Stored change) {
        return change.encrypted() == null ? null : crypto.reveal(change.id(), "change", change.encrypted());
    }

    private Stored get(Owner owner, String session, UUID id) {
        return jdbc.sql("""
                SELECT id,kind,candidate,epoch,expires_at FROM account_changes
                WHERE id=:id AND merchant_id=:owner AND session_key=:session AND epoch=:epoch AND expires_at>:now
                """).param("id", id).param("owner", owner.id()).param("session", session).param("epoch", owner.epoch())
                .param("now", proofs.now()).query((row, i) -> new Stored(row.getObject(1, UUID.class),
                        Kind.valueOf(row.getString(2)), row.getString(3), row.getLong(4), row.getObject(5, OffsetDateTime.class)))
                .optional().orElseThrow(ApiProblem::missing);
    }
}
