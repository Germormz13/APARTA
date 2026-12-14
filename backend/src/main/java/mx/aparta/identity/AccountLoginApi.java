package mx.aparta.identity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import mx.aparta.audit.AccountAudit;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.RequestGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AccountLoginApi {
    private static final Logger LOG = LoggerFactory.getLogger(AccountLoginApi.class);
    private final AccountIdentity identities;
    private final AccountAccess access;
    private final AccountProofs proofs;
    private final AccountAudit audit;
    private final RequestGuard guard;
    private final DaoAuthenticationProvider legacy;

    record Next(boolean mfa) {}

    AccountLoginApi(AccountIdentity identities, AccountAccess access, AccountProofs proofs, AccountAudit audit,
                    RequestGuard guard, Merchants merchants, PasswordEncoder encoder) {
        this.identities = identities;
        this.access = access;
        this.proofs = proofs;
        this.audit = audit;
        this.guard = guard;
        this.legacy = new DaoAuthenticationProvider(merchants);
        legacy.setPasswordEncoder(encoder);
    }

    @PostMapping("/api/auth/login")
    ResponseEntity<Next> login(@RequestParam(defaultValue = "") String username, @RequestParam(defaultValue = "") String password,
                               HttpServletRequest request, HttpServletResponse response) {
        var identity = identities.byLogin(username);
        if (identity == null) {
            return legacy(username, password, request, response);
        }
        if (!guard.allow("self-login:" + request.getRemoteAddr(), 30, 900)) {
            audit.record(identity.id(), null, null, "LIMITE_AUTENTICACION", null, null, "RED", identity.epoch());
            throw AccountProofs.limit();
        }
        if (identity.recoveringUntil() != null && identity.recoveringUntil().isAfter(proofs.now())) {
            throw invalid();
        }
        try {
            identities.verifyPassword(identity, password);
        } catch (ApiProblem failure) {
            if (failure.status() == HttpStatus.UNAUTHORIZED) {
                throw invalid();
            }
            throw failure;
        }
        access.clear(request, response);
        access.put(request, "login", access.ticket(AccountAccess.Purpose.LOGIN, identity.id(), null, identity.epoch()));
        return ResponseEntity.accepted().body(new Next(true));
    }

    private ResponseEntity<Next> legacy(String username, String password, HttpServletRequest request,
                                        HttpServletResponse response) {
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw invalid();
        }
        try {
            var auth = legacy.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(username, password));
            access.authenticateLegacy(request, response, auth);
            LOG.info("event=login actor={} correlation_id={}", auth.getName(), RequestGuard.correlation());
            return ResponseEntity.noContent().build();
        } catch (AuthenticationException failure) {
            throw invalid();
        }
    }

    private static ApiProblem invalid() {
        return new ApiProblem(HttpStatus.UNAUTHORIZED, "Usuario o contraseña inválidos.");
    }
}
