package mx.aparta.identity;

import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.exception.DataConversionException;
import com.webauthn4j.converter.util.ObjectConverter;
import com.webauthn4j.credential.CredentialRecordImpl;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.AuthenticationRequest;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.RegistrationRequest;
import com.webauthn4j.data.attestation.authenticator.AAGUID;
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData;
import com.webauthn4j.data.attestation.authenticator.COSEKey;
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement;
import com.webauthn4j.data.client.CollectedClientData;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.server.ServerProperty;
import com.webauthn4j.verifier.attestation.statement.none.NoneAttestationStatementVerifier;
import com.webauthn4j.verifier.attestation.trustworthiness.certpath.NullCertPathTrustworthinessVerifier;
import com.webauthn4j.verifier.attestation.trustworthiness.self.NullSelfAttestationTrustworthinessVerifier;
import com.webauthn4j.verifier.exception.VerificationException;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.ByteBuffer;
import java.time.OffsetDateTime;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import mx.aparta.identity.AccountAccess.Ticket;
import mx.aparta.shared.ApiProblem;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.web.webauthn.api.AuthenticatorSelectionCriteria;
import org.springframework.security.web.webauthn.api.Bytes;
import org.springframework.security.web.webauthn.api.ImmutableCredentialRecord;
import org.springframework.security.web.webauthn.api.ImmutablePublicKeyCose;
import org.springframework.security.web.webauthn.api.ImmutablePublicKeyCredentialUserEntity;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialCreationOptions;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialRequestOptions;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialRpEntity;
import org.springframework.security.web.webauthn.api.ResidentKeyRequirement;
import org.springframework.security.web.webauthn.api.UserVerificationRequirement;
import org.springframework.security.web.webauthn.jackson.WebauthnJacksonModule;
import org.springframework.security.web.webauthn.management.ImmutablePublicKeyCredentialCreationOptionsRequest;
import org.springframework.security.web.webauthn.management.ImmutablePublicKeyCredentialRequestOptionsRequest;
import org.springframework.security.web.webauthn.management.MapPublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.MapUserCredentialRepository;
import org.springframework.security.web.webauthn.management.Webauthn4JRelyingPartyOperations;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class AccountWebAuthn {
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final ObjectConverter converter = new ObjectConverter();
    private final WebAuthnManager verifier = new WebAuthnManager(List.of(new NoneAttestationStatementVerifier()),
            new NullCertPathTrustworthinessVerifier(), new NullSelfAttestationTrustworthinessVerifier(), converter);
    private final JsonMapper optionsJson = JsonMapper.builder().addModule(new WebauthnJacksonModule()).build();
    private final AccountSettings settings;
    private final AccountAccess access;
    private final AccountIdentity identities;
    private final JdbcClient jdbc;

    record Options(JsonNode publicKey) {}
    record Credential(String id, String rawId, String type, BrowserResponse response) {}
    record BrowserResponse(String attestationObject, String clientDataJSON, String authenticatorData,
                           String signature, String userHandle) {}
    record NewKey(String id, String publicKey, long counter, boolean backupEligible, boolean backedUp) {}
    record Factor(String id, OffsetDateTime createdAt, OffsetDateTime lastUsedAt) {}
    record Challenge(Ticket ticket, PublicKeyCredentialCreationOptions creation,
                     PublicKeyCredentialRequestOptions assertion) {}
    private record Key(String id, String publicKey, long counter, boolean backupEligible, boolean backedUp) {}

    AccountWebAuthn(AccountSettings settings, AccountAccess access, AccountIdentity identities, JdbcClient jdbc) {
        this.settings = settings;
        this.access = access;
        this.identities = identities;
        this.jdbc = jdbc;
    }

    Options options(HttpServletRequest request, Ticket ticket, String login, boolean create) {
        var users = new MapPublicKeyCredentialUserEntityRepository();
        var credentials = new MapUserCredentialRepository();
        Bytes userId = new Bytes(handle(ticket.subject()));
        users.save(ImmutablePublicKeyCredentialUserEntity.builder().id(userId).name(login)
                .displayName(login).build());
        for (Key key : keys(ticket.subject())) {
            credentials.save(ImmutableCredentialRecord.builder().userEntityUserId(userId)
                    .credentialId(Bytes.fromBase64(key.id())).publicKey(new ImmutablePublicKeyCose(decode(key.publicKey())))
                    .signatureCount(key.counter()).backupEligible(key.backupEligible()).backupState(key.backedUp())
                    .uvInitialized(true).transports(Set.of()).label("APARTA").build());
        }
        if (!create && credentials.findByUserId(userId).isEmpty()) {
            throw AccountAccess.unauthorized();
        }
        var rp = new Webauthn4JRelyingPartyOperations(users, credentials,
                PublicKeyCredentialRpEntity.builder().id(settings.rpId()).name("APARTA").build(), Set.of(settings.origin()));
        rp.setCustomizeCreationOptions(builder -> builder.timeout(Duration.ofMinutes(2))
                .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                        .residentKey(ResidentKeyRequirement.REQUIRED).userVerification(UserVerificationRequirement.REQUIRED).build()));
        rp.setCustomizeRequestOptions(builder -> builder.timeout(Duration.ofMinutes(2)).userVerification(UserVerificationRequirement.REQUIRED));
        var principal = UsernamePasswordAuthenticationToken.authenticated(login, null, List.of());
        if (create) {
            var value = rp.createPublicKeyCredentialCreationOptions(new ImmutablePublicKeyCredentialCreationOptionsRequest(principal));
            access.put(request, "challenge", new Challenge(ticket, value, null));
            return new Options(optionsJson.valueToTree(value));
        }
        var value = rp.createCredentialRequestOptions(new ImmutablePublicKeyCredentialRequestOptionsRequest(principal));
        access.put(request, "challenge", new Challenge(ticket, null, value));
        return new Options(optionsJson.valueToTree(value));
    }

    Challenge take(HttpServletRequest request) {
        Challenge challenge = access.get(request, "challenge", Challenge.class, true);
        if (challenge == null || !access.fresh(challenge.ticket())) {
            throw AccountAccess.unauthorized();
        }
        return challenge;
    }

    NewKey registration(Challenge challenge, Credential credential) {
        try {
            BrowserResponse response = requireCredential(credential);
            var options = challenge.creation();
            var algorithms = options.getPubKeyCredParams().stream().map(parameter ->
                    new com.webauthn4j.data.PublicKeyCredentialParameters(
                            com.webauthn4j.data.PublicKeyCredentialType.PUBLIC_KEY,
                            com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier.create(
                                    parameter.getAlg().getValue()))).toList();
            var data = verifier.verify(new RegistrationRequest(decode(response.attestationObject()),
                    decode(response.clientDataJSON())), new RegistrationParameters(
                    server(options.getChallenge()), algorithms, true, true));
            requireOrigin(data.getCollectedClientData());
            var attestation = data.getAttestationObject();
            var authData = attestation == null ? null : attestation.getAuthenticatorData();
            var attested = authData == null ? null : authData.getAttestedCredentialData();
            if (attested == null || !NoneAttestationStatement.FORMAT.equals(attestation.getFormat())
                    || !Arrays.equals(attested.getCredentialId(), decode(credential.rawId()))) {
                throw AccountAccess.unauthorized();
            }
            byte[] publicKey = converter.getCborConverter().writeValueAsBytes(attested.getCOSEKey());
            return new NewKey(credential.rawId(), BASE64.encodeToString(publicKey), authData.getSignCount(),
                    authData.isFlagBE(), authData.isFlagBS());
        } catch (DataConversionException | VerificationException | IllegalArgumentException invalid) {
            throw AccountAccess.unauthorized();
        }
    }

    @Transactional
    public void assertion(Challenge challenge, Credential credential) {
        Ticket ticket = challenge.ticket();
        identities.lock(ticket.subject(), ticket.epoch());
        try {
            BrowserResponse response = requireCredential(credential);
            Key key = keys(ticket.subject()).stream().filter(value -> value.id().equals(credential.rawId()))
                    .findFirst().orElseThrow(AccountAccess::unauthorized);
            byte[] credentialId = decode(key.id());
            byte[] userHandle = response.userHandle() == null ? null : decode(response.userHandle());
            if (userHandle != null && !Arrays.equals(userHandle, handle(ticket.subject()))) {
                throw AccountAccess.unauthorized();
            }
            COSEKey coseKey = converter.getCborConverter().readValue(decode(key.publicKey()), COSEKey.class);
            var record = new CredentialRecordImpl(new NoneAttestationStatement(), true, key.backupEligible(),
                    key.backedUp(), key.counter(), new AttestedCredentialData(AAGUID.ZERO, credentialId, coseKey),
                    null, null, null, Set.of());
            var parameters = new AuthenticationParameters(server(challenge.assertion().getChallenge()), record,
                    List.of(credentialId), true, true);
            var data = verifier.verify(new AuthenticationRequest(credentialId, userHandle,
                    decode(response.authenticatorData()), decode(response.clientDataJSON()),
                    decode(response.signature())), parameters);
            requireOrigin(data.getCollectedClientData());
            var authData = data.getAuthenticatorData();
            if (authData == null || authData.isFlagBE() != key.backupEligible()) {
                throw AccountAccess.unauthorized();
            }
            jdbc.sql("""
                    UPDATE account_passkeys SET counter=:counter,backed_up=:backed,last_used_at=clock_timestamp()
                    WHERE merchant_id=:owner AND credential_id=:id
                    """).param("counter", authData.getSignCount()).param("backed", authData.isFlagBS())
                    .param("owner", ticket.subject()).param("id", key.id()).update();
        } catch (DataConversionException | VerificationException | IllegalArgumentException invalid) {
            throw AccountAccess.unauthorized();
        }
    }

    private ServerProperty server(Bytes challenge) {
        return ServerProperty.builder().origin(new Origin(settings.origin())).rpId(settings.rpId())
                .challenge(new DefaultChallenge(challenge.getBytes())).build();
    }

    private void requireOrigin(CollectedClientData data) {
        if (data == null || Boolean.TRUE.equals(data.getCrossOrigin()) || data.getTopOrigin() != null
                || !settings.origin().equals(data.getOrigin().toString())) {
            throw AccountAccess.unauthorized();
        }
    }

    private static BrowserResponse requireCredential(Credential value) {
        if (value == null || !"public-key".equals(value.type()) || value.rawId() == null
                || !value.rawId().equals(value.id()) || value.rawId().length() > 1364 || value.response() == null) {
            throw AccountAccess.unauthorized();
        }
        return value.response();
    }

    private static byte[] decode(String value) {
        if (value == null || value.isEmpty()) {
            throw AccountAccess.unauthorized();
        }
        byte[] bytes = Base64.getUrlDecoder().decode(value);
        if (!BASE64.encodeToString(bytes).equals(value)) {
            throw AccountAccess.unauthorized();
        }
        return bytes;
    }

    private static byte[] handle(UUID subject) {
        return ByteBuffer.allocate(16).putLong(subject.getMostSignificantBits()).putLong(subject.getLeastSignificantBits()).array();
    }

    private List<Key> keys(UUID id) {
        return jdbc.sql("""
                SELECT credential_id,public_key,counter,backup_eligible,backed_up
                FROM account_passkeys WHERE merchant_id=:id AND revoked_at IS NULL
                """).param("id", id).query((row, i) -> new Key(row.getString(1), row.getString(2),
                        row.getLong(3), row.getBoolean(4), row.getBoolean(5))).list();
    }

    List<Factor> factors(UUID id) {
        return jdbc.sql("""
                SELECT credential_id,created_at,last_used_at FROM account_passkeys
                WHERE merchant_id=:id AND revoked_at IS NULL ORDER BY created_at
                """).param("id", id).query((row, i) -> new Factor(row.getString(1),
                        row.getObject(2, OffsetDateTime.class), row.getObject(3, OffsetDateTime.class))).list();
    }

    void remove(UUID id, String credential, String authenticatingCredential) {
        if (credential.equals(authenticatingCredential)) {
            throw ApiProblem.conflict("Usa una passkey distinta antes de retirar esta credencial.");
        }
        int deleted = jdbc.sql("""
                UPDATE account_passkeys SET revoked_at=clock_timestamp()
                WHERE merchant_id=:id AND credential_id=:credential AND revoked_at IS NULL
                    AND EXISTS (SELECT 1 FROM account_passkeys WHERE merchant_id=:id AND credential_id=:verified AND revoked_at IS NULL)
                """).param("id", id).param("credential", credential).param("verified", authenticatingCredential).update();
        if (deleted != 1) {
            throw ApiProblem.conflict("Conserva al menos una passkey verificada.");
        }
    }
}
