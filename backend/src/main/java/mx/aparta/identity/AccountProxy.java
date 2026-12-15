package mx.aparta.identity;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.web.util.matcher.IpAddressMatcher;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
final class AccountProxy extends OncePerRequestFilter {
    private final List<IpAddressMatcher> trustedIngress;

    AccountProxy(AccountSettings settings, @Value("${APARTA_TRUSTED_PROXY_CIDRS:}") String cidrs) {
        trustedIngress = settings.cloud() && !cidrs.isBlank()
                ? Arrays.stream(cidrs.split(",", -1)).map(String::strip).map(AccountProxy::matcher).toList()
                : List.of();
    }

    private static IpAddressMatcher matcher(String cidr) {
        try {
            int slash = cidr.indexOf('/');
            if (slash < 0) {
                return new IpAddressMatcher(literal(cidr).getHostAddress());
            }
            int prefix = Integer.parseInt(cidr.substring(slash + 1));
            if (prefix > 0) {
                return new IpAddressMatcher(literal(cidr.substring(0, slash)).getHostAddress() + "/" + prefix);
            }
        } catch (IllegalArgumentException ignored) {
            // Do not echo network configuration in startup errors.
        }
        throw new IllegalStateException("Configuración inválida en APARTA_TRUSTED_PROXY_CIDRS.");
    }

    private static InetAddress literal(String address) {
        try {
            if (address.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) {
                String[] octets = address.split("\\.");
                byte[] bytes = new byte[4];
                for (int i = 0; i < bytes.length; i++) {
                    int octet = Integer.parseInt(octets[i]);
                    if (octet > 255) {
                        throw new IllegalArgumentException("Dirección IP inválida.");
                    }
                    bytes[i] = (byte) octet;
                }
                return InetAddress.getByAddress(bytes);
            }
            // A colon can only reach Java's IPv6 literal parser.
            if (address.contains(":") && address.matches("[0-9a-fA-F:.]{2,45}")) {
                return InetAddress.getByName(address);
            }
        } catch (UnknownHostException ignored) {
            // The address was not a valid literal.
        }
        throw new IllegalArgumentException("Dirección IP inválida.");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String client = clientIp(request);
        if (client == null) {
            chain.doFilter(request, response);
            return;
        }
        chain.doFilter(new HttpServletRequestWrapper(request) {
            @Override
            public String getRemoteAddr() {
                return client;
            }
        }, response);
    }

    private String clientIp(HttpServletRequest request) {
        if (trustedIngress.stream().noneMatch(proxy -> proxy.matches(request.getRemoteAddr()))) {
            return null;
        }
        // Render's public edge authenticates this header. Private peers must be outside trustedIngress.
        var values = request.getHeaders("CF-Connecting-IP");
        if (!values.hasMoreElements()) {
            return null;
        }
        String value = values.nextElement();
        if (!values.hasMoreElements()) {
            try {
                return literal(value.strip()).getHostAddress();
            } catch (IllegalArgumentException ignored) {
                // Fall back to the direct peer for an invalid or ambiguous address.
            }
        }
        return null;
    }
}
