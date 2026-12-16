package mx.aparta.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import mx.aparta.audit.AccountAudit;
import mx.aparta.identity.AccountAccess.Owner;
import mx.aparta.identity.AccountAccess.Purpose;
import mx.aparta.identity.AccountAccess.Ticket;
import mx.aparta.identity.AccountProofs.Destination;
import mx.aparta.receivers.Receivers;
import mx.aparta.receivers.ReceiverIncidents;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.RequestGuard;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class AccountApi {
    record Signup(String username, String name, String email, String notice, boolean consent) {}
    record Registration(UUID flow, boolean verified) {}
    private record SignupSession(UUID flow, UUID requestKey, String fingerprint) {}
    record RegistrationCode(UUID flow, String code) {}
    record Finish(UUID flow, String password, AccountWebAuthn.Credential credential) {}
    record Password(UUID id, String password) {}
    record Mail(AccountProofs.Purpose purpose, UUID target, String code) {}
    record Option(Purpose purpose, UUID target, String password, Receivers.Decision decision) {}
    record Verified(List<String> recoveryCodes) {}
    record NewRecovery(String email, AccountRecovery.Kind kind) {}
    record RecoveryStarted(UUID id) {}
    record RecoveryProof(UUID id, String password, String recoveryCode) {}
    record Confirmation(long version) {}
    record Profile(UUID id, String username, String name, String email, String duty, String notice,
                   long version,
                   OffsetDateTime bankBlockedUntil, List<AccountWebAuthn.Factor> factors,
                   Receivers.Summary bank, List<AccountAudit.Event> activity) {}

    private final AccountAccess access;
    private final AccountSettings settings;
    private final AccountIdentity identities;
    private final AccountProofs proofs;
    private final AccountWebAuthn passkeys;
    private final AccountChanges changes;
    private final AccountRecovery recovery;
    private final Receivers receivers;
    private final ReceiverIncidents incidents;
    private final AccountAudit audit;
    private final RequestGuard limits;
    private final AccountCrypto crypto;

    AccountApi(AccountAccess access, AccountSettings settings, AccountIdentity identities, AccountProofs proofs,
               AccountWebAuthn passkeys, AccountChanges changes, AccountRecovery recovery, Receivers receivers, ReceiverIncidents incidents,
               AccountAudit audit, RequestGuard limits, AccountCrypto crypto) {
        this.access = access;
        this.settings = settings;
        this.identities = identities;
        this.proofs = proofs;
        this.passkeys = passkeys;
        this.changes = changes;
        this.recovery = recovery;
        this.receivers = receivers;
        this.incidents = incidents;
        this.audit = audit;
        this.limits = limits;
        this.crypto = crypto;
    }

    @PostMapping("/registration")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Registration register(@RequestBody Signup input, @RequestHeader("Idempotency-Key") UUID key,
                          HttpServletRequest request) {
        requireAnonymous();
        limit(request, "signup", 12);
        settings.requireRegistration();
        String fingerprint = crypto.digest("signup-request", input.username() + "\n" + input.name() + "\n" + input.email()
                + "\n" + input.notice() + "\n" + input.consent());
        synchronized (org.springframework.web.util.WebUtils.getSessionMutex(request.getSession())) {
            var previous = access.get(request, "signup", SignupSession.class, false);
            if (previous != null && previous.requestKey().equals(key)) {
                if (!crypto.matchesDigest(previous.fingerprint(), fingerprint)) {
                    throw ApiProblem.conflict("La clave de solicitud corresponde a otros datos.");
                }
                return new Registration(previous.flow(), identities.signupVerified(previous.flow()));
            }
            try {
                UUID flow = identities.start(input.username(), input.name(), input.email(), input.notice(), input.consent(),
                        request.getRemoteAddr(), previous == null ? null : previous.flow());
                access.put(request, "signup", new SignupSession(flow, key, fingerprint));
                access.put(request, "challenge", null);
                return new Registration(flow, false);
            } catch (ApiProblem failure) {
                if (failure.status() == HttpStatus.UNPROCESSABLE_ENTITY) {
                    throw new ApiProblem(HttpStatus.BAD_REQUEST, failure.getMessage());
                }
                throw failure;
            }
        }
    }

    @GetMapping("/registration")
    Registration resume(HttpServletRequest request) {
        requireAnonymous();
        settings.requireRegistration();
        UUID flow = signupFlow(request);
        return new Registration(flow, identities.signupVerified(flow));
    }

    @PostMapping("/registration/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancelRegistration(HttpServletRequest request) {
        requireAnonymous();
        identities.cancelSignup(signupFlow(request));
        access.put(request, "signup", null);
        access.put(request, "challenge", null);
    }

    @PostMapping("/registration/verify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verifyRegistration(@RequestBody RegistrationCode input, HttpServletRequest request) {
        requireAnonymous();
        limit(request, "verify-email", 30);
        UUID flow = signupFlow(request);
        if (!flow.equals(input.flow()) || !identities.verifySignup(flow, input.code())) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "El código no coincide, venció o ya se utilizó.");
        }
    }

    @PostMapping("/registration/finish")
    @ResponseStatus(HttpStatus.CREATED)
    Verified finishRegistration(@RequestBody Finish input, HttpServletRequest request, HttpServletResponse response) {
        requireAnonymous();
        settings.requireRegistration();
        UUID flow = signupFlow(request);
        AccountWebAuthn.Challenge challenge = passkeys.take(request);
        if (challenge.ticket().purpose() != Purpose.ENROLL || !flow.equals(input.flow()) || !flow.equals(challenge.ticket().target())) {
            throw AccountAccess.unauthorized();
        }
        var enrollment = identities.enroll(flow, input.password(), passkeys.registration(challenge, input.credential()));
        access.authenticate(request, response, enrollment.id(), enrollment.epoch());
        return new Verified(enrollment.recoveryCodes());
    }

    @PostMapping("/account/email/challenges")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void email(@RequestBody Mail input, HttpServletRequest request) {
        limit(request, "send", 15);
        Destination destination = destination(input, request);
        if (destination != null && !proofs.send(destination, request.getRemoteAddr())
                && input.purpose() != AccountProofs.Purpose.SIGNUP) {
            throw AccountProofs.limit();
        }
    }

    @PostMapping("/account/email/verifications")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void verifyEmail(@RequestBody Mail input, HttpServletRequest request) {
        limit(request, "verify-email", 30);
        Destination destination = destination(input, request);
        if (input.purpose() == AccountProofs.Purpose.SIGNUP || destination == null || !proofs.verify(destination, input.code())) {
            throw ApiProblem.invalid("El código no coincide, venció o ya se utilizó.");
        }
    }

    @PostMapping("/mfa/options")
    AccountWebAuthn.Options options(@RequestBody Option input, HttpServletRequest request) {
        settings.requireAccounts();
        if (input.purpose() == null) {
            throw ApiProblem.invalid("Indica el propósito de la comprobación.");
        }
        limit(request, "webauthn", 35);
        return switch (input.purpose()) {
            case ENROLL -> {
                requireAnonymous();
                var signup = identities.pending(signupFlow(request));
                yield passkeys.options(request, access.ticket(Purpose.ENROLL, signup.id(), signup.id(), 0L), signup.login(), true);
            }
            case LOGIN -> {
                requireAnonymous();
                Ticket ticket = access.get(request, "login", Ticket.class, false);
                if (!access.fresh(ticket)) {
                    throw AccountAccess.unauthorized();
                }
                yield passkeys.options(request, ticket, identities.require(ticket.subject()).login(), false);
            }
            case RECOVER_PASSWORD, RECOVER_FACTOR -> recoveryOptions(request, input.purpose(), input.target());
            case BANK, CHANGE, REVIEW, ADD_FACTOR, REPORT_INCIDENT, DECIDE_INCIDENT -> changeOptions(request, input);
        };
    }

    @PostMapping("/mfa/verify")
    ResponseEntity<Verified> verify(@RequestBody AccountWebAuthn.Credential credential, HttpServletRequest request,
                    HttpServletResponse response) {
        limit(request, "webauthn-verify", 35);
        AccountWebAuthn.Challenge challenge = passkeys.take(request);
        Ticket ticket = challenge.ticket();
        switch (ticket.purpose()) {
            case ENROLL -> throw AccountAccess.unauthorized();
            case LOGIN -> {
                requireAnonymous();
                Ticket login = access.get(request, "login", Ticket.class, true);
                if (!ticket.equals(login)) {
                    throw AccountAccess.unauthorized();
                }
                passkeys.assertion(challenge, credential);
                audit.record(ticket.subject(), ticket.subject(), null, "ACCESO_MFA", null, "ACTIVA", null, ticket.epoch());
                access.authenticate(request, response, ticket.subject(), ticket.epoch());
            }
            case RECOVER_PASSWORD -> {
                requireAnonymous();
                sameTemporary(request, "recovery", ticket.target());
                recovery.eligible(ticket.target(), AccountRecovery.Kind.PASSWORD, "PENDING");
                passkeys.assertion(challenge, credential);
                access.authorize(request, ticket, credential.rawId());
            }
            case RECOVER_FACTOR -> {
                requireAnonymous();
                sameTemporary(request, "recovery", ticket.target());
                List<String> codes = recovery.factor(ticket.target(), passkeys.registration(challenge, credential));
                access.clear(request, response);
                return ResponseEntity.ok(new Verified(codes));
            }
            case ADD_FACTOR -> {
                Owner actor = requireActor(ticket);
                var result = changes.confirm(actor, access.session(request), ticket.target(), ticket.epoch(),
                        null, passkeys.registration(challenge, credential));
                access.clear(request, response);
                return result.recoveryCodes().isEmpty() ? ResponseEntity.noContent().build()
                        : ResponseEntity.ok(new Verified(result.recoveryCodes()));
            }
            case BANK, CHANGE, REVIEW, REPORT_INCIDENT, DECIDE_INCIDENT -> {
                requireActor(ticket);
                passkeys.assertion(challenge, credential);
                access.authorize(request, ticket, credential.rawId());
            }
        }
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/account")
    Profile profile() {
        Owner actor = access.owner();
        var identity = identities.require(actor.id());
        return new Profile(actor.id(), identity.login(), identity.name(), AccountIdentity.mask(identities.contact(identity)),
                actor.duty(), identity.notice(), identity.epoch(), identity.bankBlockedUntil(), passkeys.factors(actor.id()),
                actor.duty() == null ? receivers.summary(actor.id()) : null, audit.recent(actor.id()));
    }

    @PostMapping("/account/changes")
    @ResponseStatus(HttpStatus.ACCEPTED)
    AccountChanges.Change change(@RequestBody AccountChanges.Proposal proposal,
                                 @RequestHeader("Idempotency-Key") UUID key, HttpServletRequest request) {
        return changes.start(access.owner(), access.session(request), proposal, key);
    }

    @PostMapping("/account/changes/{id}/confirm")
    ResponseEntity<AccountChanges.Result> confirm(@PathVariable UUID id, @RequestBody Confirmation input, HttpServletRequest request,
                                  HttpServletResponse response) {
        Owner actor = access.owner();
        String factor = access.grant(request, actor.id(), actor.epoch(), Purpose.CHANGE, id, true);
        AccountChanges.Result result = changes.confirm(actor, access.session(request), id, input.version(), factor, null);
        if (result.signedOut()) {
            access.clear(request, response);
        }
        return result.recoveryCodes().isEmpty() ? ResponseEntity.noContent().build() : ResponseEntity.ok(result);
    }

    @PostMapping("/account/changes/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable UUID id, @RequestBody Confirmation input, HttpServletRequest request) {
        changes.cancel(access.owner(), access.session(request), id, input.version());
    }

    @PostMapping("/recovery/start")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RecoveryStarted recover(@RequestBody NewRecovery input, HttpServletRequest request) {
        requireAnonymous();
        limit(request, "recovery", 8);
        UUID id = recovery.start(input.email(), input.kind(), request.getRemoteAddr());
        access.put(request, "recovery", id);
        return new RecoveryStarted(id);
    }

    @PostMapping("/recovery/proof")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recoveryProof(@RequestBody RecoveryProof input, HttpServletRequest request) {
        requireAnonymous();
        UUID id = requireTarget(input.id());
        sameTemporary(request, "recovery", id);
        recovery.verifyFactorPassword(id, input.password());
        recovery.verifyRecoveryCode(id, input.recoveryCode());
    }

    @PostMapping("/recovery/finish")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void recoverPassword(@RequestBody Password input, HttpServletRequest request,
                         HttpServletResponse response) {
        requireAnonymous();
        UUID id = requireTarget(input.id());
        sameTemporary(request, "recovery", id);
        var flow = recovery.eligible(id, AccountRecovery.Kind.PASSWORD, "PENDING");
        access.grant(request, flow.merchant(), flow.epoch(), Purpose.RECOVER_PASSWORD, id, true);
        recovery.password(id, input.password());
        access.clear(request, response);
    }

    private Destination destination(Mail mail, HttpServletRequest request) {
        if (mail.purpose() == null) {
            throw ApiProblem.invalid("Indica la verificación solicitada.");
        }
        return switch (mail.purpose()) {
            case SIGNUP -> identities.signupContact(signupFlow(request));
            case RECOVERY -> {
                requireAnonymous();
                yield recovery.destination(temporary(request, "recovery"));
            }
            case OLD_EMAIL, NEW_EMAIL -> changes.destination(access.owner(), access.session(request),
                    requireTarget(mail.target()), mail.purpose());
        };
    }

    private AccountWebAuthn.Options recoveryOptions(HttpServletRequest request, Purpose purpose, UUID target) {
        requireAnonymous();
        sameTemporary(request, "recovery", requireTarget(target));
        boolean lostFactor = purpose == Purpose.RECOVER_FACTOR;
        AccountRecovery.Recovery flow = recovery.eligible(target, lostFactor ? AccountRecovery.Kind.FACTOR
                : AccountRecovery.Kind.PASSWORD, lostFactor ? "VERIFIED" : "PENDING");
        return passkeys.options(request, access.ticket(purpose, flow.merchant(), target, flow.epoch()),
                identities.require(flow.merchant()).login(), lostFactor);
    }

    private AccountWebAuthn.Options changeOptions(HttpServletRequest request, Option input) {
        UUID target = requireTarget(input.target());
        Owner actor = access.owner();
        var identity = identities.require(actor.id());
        String session = access.session(request);
        switch (input.purpose()) {
            case BANK -> receivers.authorizeBank(access.merchant(), session, target);
            case CHANGE -> changes.kind(actor, session, target);
            case REVIEW -> {
                receivers.authorizeReview(actor, target);
                target = Receivers.reviewIntent(target, input.decision());
            }
            case REPORT_INCIDENT -> incidents.authorizeReport(actor, target);
            case DECIDE_INCIDENT -> {
                incidents.authorizeDecision(actor, target);
                target = ReceiverIncidents.intent(target, input.decision() == null ? null : input.decision().action());
            }
            case ADD_FACTOR -> {
                if (changes.kind(actor, session, target) != AccountChanges.Kind.FACTOR_ADD) {
                    throw ApiProblem.missing();
                }
                access.consumeGrant(request, actor, Purpose.CHANGE, target);
                return passkeys.options(request, access.ticket(Purpose.ADD_FACTOR, actor.id(), target, actor.epoch()),
                        identity.login(), true);
            }
            default -> throw ApiProblem.missing();
        }
        access.put(request, "grant", null);
        identities.verifyPassword(identity, input.password());
        return passkeys.options(request, access.ticket(input.purpose(), actor.id(), target, actor.epoch()), identity.login(), false);
    }

    private Owner requireActor(Ticket ticket) {
        Owner actor = access.owner();
        if (!actor.id().equals(ticket.subject()) || actor.epoch() != ticket.epoch()) {
            throw AccountAccess.unauthorized();
        }
        return actor;
    }

    private UUID temporary(HttpServletRequest request, String key) {
        UUID id = access.get(request, key, UUID.class, false);
        if (id == null) {
            throw AccountAccess.unauthorized();
        }
        return id;
    }

    private UUID signupFlow(HttpServletRequest request) {
        SignupSession flow = access.get(request, "signup", SignupSession.class, false);
        if (flow == null) {
            throw ApiProblem.missing();
        }
        return flow.flow();
    }

    private void sameTemporary(HttpServletRequest request, String key, UUID target) {
        if (!temporary(request, key).equals(target)) {
            throw AccountAccess.unauthorized();
        }
    }

    private UUID requireTarget(UUID id) {
        if (id == null) {
            throw ApiProblem.invalid("Selecciona la solicitud que quieres confirmar.");
        }
        return id;
    }

    private void limit(HttpServletRequest request, String key, int attempts) {
        if (!limits.allow("account:" + key + ":" + request.getRemoteAddr(), attempts)) {
            throw AccountProofs.limit();
        }
    }

    private void requireAnonymous() {
        var current = SecurityContextHolder.getContext().getAuthentication();
        if (current != null && current.isAuthenticated()
                && !(current instanceof org.springframework.security.authentication.AnonymousAuthenticationToken)) {
            throw ApiProblem.conflict("Cierra tu sesión antes de continuar con otro acceso.");
        }
    }
}
