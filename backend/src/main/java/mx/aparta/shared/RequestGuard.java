package mx.aparta.shared;

import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestGuard extends OncePerRequestFilter {
    public static final int BODY_LIMIT = 32_768;
    private static final ThreadLocal<UUID> REQUEST_ID = new ThreadLocal<>();
    private static final int MAX_BUCKETS = 15_000;
    private final Clock clock;
    private final ObjectMapper json;
    private final Map<String, Bucket> buckets = new HashMap<>();
    private long nextCleanup;

    public RequestGuard(Clock clock, ObjectMapper json) {
        this.clock = clock;
        this.json = json;
    }

    public static UUID correlation() {
        UUID id = REQUEST_ID.get();
        return id == null ? UUID.randomUUID() : id;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!request.getRequestURI().startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }
        UUID id = UUID.randomUUID();
        REQUEST_ID.set(id);
        try {
            response.setHeader("X-Request-Id", id.toString());
            response.setHeader("Cache-Control", "no-store");
            String path = request.getRequestURI();
            if (request.getContentLengthLong() > BODY_LIMIT) {
                reject(response, 413, "La solicitud supera el tamaño permitido.");
            } else if (path.equals("/api/auth/login") && request.getMethod().equals("POST")) {
                if (!allow("login:" + request.getRemoteAddr(), 12)) {
                    reject(response, 429, "Demasiados intentos. Espera un minuto.");
                } else if (!validCredentialsShape(request)) {
                    reject(response, 401, "Usuario o contraseña inválidos.");
                } else {
                    chain.doFilter(request, response);
                }
            } else if (path.startsWith("/api/public/") && !allow("public:" + request.getRemoteAddr(), 120)) {
                reject(response, 429, "Demasiadas consultas. Espera un minuto.");
            } else if (path.startsWith("/api/account/") && request.getMethod().equals("POST")
                    && !allow("account:post:" + request.getRemoteAddr(), 160)) {
                reject(response, 429, "Demasiadas solicitudes. Espera un minuto.");
            } else {
                chain.doFilter(request, response);
            }
        } finally {
            REQUEST_ID.remove();
        }
    }

    private static boolean validCredentialsShape(HttpServletRequest request) {
        String user = request.getParameter("username");
        String password = request.getParameter("password");
        return user != null && !user.isBlank() && user.length() <= 120 && password != null && !password.isEmpty()
                && password.getBytes(StandardCharsets.UTF_8).length <= 512;
    }

    public boolean allow(String key, int maximum) {
        return allow(key, maximum, 60);
    }

    public synchronized boolean allow(String key, int maximum, int seconds) {
        long now = clock.millis();
        if (now >= nextCleanup) {
            buckets.values().removeIf(bucket -> bucket.until <= now);
            nextCleanup = now + 60_000;
        }
        Bucket bucket = buckets.get(key);
        if (bucket == null && buckets.size() >= MAX_BUCKETS) {
            return false;
        }
        if (bucket == null || bucket.until <= now) {
            buckets.put(key, new Bucket(now + seconds * 1000L, 1));
            return true;
        }
        return ++bucket.count <= maximum;
    }

    public void reject(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        if (status == 429) {
            response.setHeader("Retry-After", "60");
        }
        json.writeValue(response.getOutputStream(), new ApiErrors.Body(message, correlation().toString()));
    }

    private static final class Bucket {
        private final long until;
        private int count;

        private Bucket(long until, int count) {
            this.until = until;
            this.count = count;
        }
    }
}
