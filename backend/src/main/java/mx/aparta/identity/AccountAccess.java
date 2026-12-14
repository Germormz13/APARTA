package mx.aparta.identity;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.security.Principal;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import mx.aparta.shared.ApiProblem;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class AccountAccess {
    private static final String PREFIX = AccountAccess.class.getName() + ".";
    public enum Purpose { ENROLL, LOGIN, CHANGE, BANK, REVIEW, ADD_FACTOR, RECOVER_PASSWORD, RECOVER_FACTOR,
        REPORT_INCIDENT, DECIDE_INCIDENT }
    public record Owner(UUID id, long epoch, Instant mfaAt, String duty) implements Principal {
        @Override
        public String getName() { return id.toString(); }
    }
    public record Ticket(Purpose purpose, UUID subject, UUID target, long epoch, Instant expiry) {}
    record Grant(Ticket ticket, String factor) {}

    private final JdbcClient jdbc;
    private final AccountCrypto crypto;
    private final Clock clock;
    private final HttpSessionSecurityContextRepository contexts = new HttpSessionSecurityContextRepository();
    private final HttpSessionCsrfTokenRepository csrf = new HttpSessionCsrfTokenRepository();

    AccountAccess(JdbcClient jdbc, AccountCrypto crypto, Clock clock) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.clock = clock;
    }

    HttpSessionCsrfTokenRepository csrf() { return csrf; }
    HttpSessionSecurityContextRepository contexts() { return contexts; }

    public Owner owner() {
        var current = SecurityContextHolder.getContext().getAuthentication();
        if (current == null || !(current.getPrincipal() instanceof Owner owner)) {
            throw unauthorized();
        }
        return owner;
    }

    public Owner merchant() {
        Owner owner = owner();
        if (owner.duty() != null) {
            throw forbidden();
        }
        return owner;
    }

    void authenticate(HttpServletRequest request, HttpServletResponse response, UUID id, long epoch) {
        String duty = duty(id);
        Owner owner = new Owner(id, epoch, clock.instant(), duty);
        String role = duty == null ? "ROLE_MERCHANT" : "SUPPORT".equals(duty) ? "ROLE_ACCOUNT_SUPPORT" : "ROLE_ACCOUNT_REVIEW";
        establish(request, response, UsernamePasswordAuthenticationToken.authenticated(owner, null,
                AuthorityUtils.createAuthorityList(role)), 900);
    }

    void authenticateLegacy(HttpServletRequest request, HttpServletResponse response, Authentication authentication) {
        establish(request, response, authentication, 1800);
    }

    private void establish(HttpServletRequest request, HttpServletResponse response, Authentication auth, int idleSeconds) {
        HttpSession session = request.getSession();
        synchronized (org.springframework.web.util.WebUtils.getSessionMutex(session)) {
            java.util.Collections.list(session.getAttributeNames()).stream()
                    .filter(name -> name.startsWith(PREFIX)).forEach(session::removeAttribute);
        }
        request.changeSessionId();
        session.setMaxInactiveInterval(idleSeconds);
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        csrf.saveToken(null, request, response);
    }

    void clear(HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        SecurityContextHolder.clearContext();
        response.setHeader("Cache-Control", "no-store");
    }

    public String session(HttpServletRequest request) {
        return crypto.digest("session", request.getSession().getId());
    }

    Ticket ticket(Purpose purpose, UUID subject, UUID target, long epoch) {
        return new Ticket(purpose, subject, target, epoch, clock.instant().plusSeconds(120));
    }

    boolean fresh(Ticket ticket) {
        return ticket != null && ticket.expiry().isAfter(clock.instant());
    }

    void put(HttpServletRequest request, String key, Object value) {
        HttpSession session = request.getSession();
        session.setAttribute(PREFIX + key, value);
    }

    <T> T get(HttpServletRequest request, String key, Class<T> type, boolean consume) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        synchronized (org.springframework.web.util.WebUtils.getSessionMutex(session)) {
            Object value = session.getAttribute(PREFIX + key);
            if (consume) {
                session.removeAttribute(PREFIX + key);
            }
            return type.isInstance(value) ? type.cast(value) : null;
        }
    }

    public void consumeGrant(HttpServletRequest request, Owner owner, Purpose purpose, UUID target) {
        grant(request, owner.id(), owner.epoch(), purpose, target, true);
    }

    void authorize(HttpServletRequest request, Ticket ticket, String factor) {
        Ticket authorization = new Ticket(ticket.purpose(), ticket.subject(), ticket.target(), ticket.epoch(),
                clock.instant().plusSeconds(300));
        put(request, "grant", new Grant(authorization, factor));
    }

    String grant(HttpServletRequest request, UUID subject, long epoch, Purpose purpose, UUID target, boolean consume) {
        Grant stored = get(request, "grant", Grant.class, consume);
        Ticket ticket = stored == null ? null : stored.ticket();
        if (!fresh(ticket) || ticket.purpose() != purpose || !ticket.subject().equals(subject)
                || ticket.epoch() != epoch || !target.equals(ticket.target())) {
            throw ApiProblem.conflict("Confirma esta solicitud con tu contraseña y passkey.");
        }
        return stored.factor();
    }

    String duty(UUID id) {
        return jdbc.sql("SELECT duty FROM bank_reviewers WHERE merchant_id=:id AND enabled")
                .param("id", id).query(String.class).optional().orElse(null);
    }

    OncePerRequestFilter validator() {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                var current = SecurityContextHolder.getContext().getAuthentication();
                if (current != null && current.getPrincipal() instanceof Owner owner) {
                    boolean valid = owner.mfaAt().plusSeconds(28_800).isAfter(clock.instant()) && jdbc.sql("""
                            SELECT EXISTS (SELECT 1 FROM account_profiles p JOIN merchants m ON m.id=p.merchant_id
                                LEFT JOIN bank_reviewers r ON r.merchant_id=m.id AND r.enabled
                                WHERE m.id=:id AND m.enabled AND p.epoch=:epoch AND r.duty IS NOT DISTINCT FROM :duty
                                    AND (p.recovery_until IS NULL OR p.recovery_until <= clock_timestamp()))
                            """).param("id", owner.id()).param("epoch", owner.epoch()).param("duty", owner.duty())
                            .query(Boolean.class).single();
                    if (!valid) {
                        clear(request, response);
                    }
                }
                chain.doFilter(request, response);
            }
        };
    }

    public static ApiProblem unauthorized() {
        return new ApiProblem(HttpStatus.UNAUTHORIZED, "No se pudo verificar el acceso.");
    }

    public static ApiProblem forbidden() {
        return new ApiProblem(HttpStatus.FORBIDDEN, "La acción no está autorizada para esta cuenta.");
    }
}
