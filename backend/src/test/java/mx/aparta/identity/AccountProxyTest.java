package mx.aparta.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AccountProxyTest {
    @Test
    void trustOnlyASingleLiteralAddressFromConfiguredIngress() throws Exception {
        var settings = mock(AccountSettings.class);
        when(settings.cloud()).thenReturn(true);
        var filter = new AccountProxy(settings, "192.0.2.0/28,2001:db8::/64");
        check(filter, "192.0.2.10", "203.0.113.50", "203.0.113.50");
        check(filter, "192.0.2.10", "2001:db8:1::3", "2001:db8:1:0:0:0:0:3");
        check(filter, "192.0.2.10", "203.0.113.50, 203.0.113.51", "192.0.2.10");
        check(filter, "192.0.2.10", "edge.aparta.test", "192.0.2.10");
        check(filter, "192.0.2.10", "999.0.0.1", "192.0.2.10");
        check(filter, "192.0.2.50", "203.0.113.50", "192.0.2.50");
        check(new AccountProxy(settings, ""), "192.0.2.10", "203.0.113.50", "192.0.2.10");
        assertThatIllegalStateException().isThrownBy(() -> new AccountProxy(settings, "0.0.0.0/0"))
                .withMessageContaining("APARTA_TRUSTED_PROXY_CIDRS").withMessageNotContaining("0.0.0.0");
    }

    private static void check(AccountProxy filter, String peer, String header, String expected) throws Exception {
        var request = new MockHttpServletRequest("POST", "/api/registration");
        request.setRemoteAddr(peer);
        request.addHeader("CF-Connecting-IP", header);
        request.addHeader("X-Forwarded-For", "203.0.113.3");
        request.addHeader("X-Forwarded-Host", "otro.aparta.test");
        request.addHeader("X-Forwarded-Proto", "https");
        filter.doFilter(request, new MockHttpServletResponse(), (incoming, response) -> {
            assertThat(incoming.getRemoteAddr()).isEqualTo(expected);
            assertThat(((HttpServletRequest) incoming).getServerName()).isEqualTo(request.getServerName());
            assertThat(incoming.getScheme()).isEqualTo("http");
        });
    }
}
