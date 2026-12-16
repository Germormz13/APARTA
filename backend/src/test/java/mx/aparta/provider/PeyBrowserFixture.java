package mx.aparta.provider;

import java.time.Clock;
import mx.aparta.payments.PaymentProvider;
import mx.aparta.shared.AppConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.ObjectMapper;

@TestConfiguration(proxyBeanMethods = false)
public class PeyBrowserFixture {
    @Bean
    @Primary
    PaymentProvider loopbackAdapter(AppConfig config, Clock clock, ObjectMapper json,
                                    @Value("${APARTA_CLOUD_E2E_PEY_PORT}") int port,
                                    @Value("${PEY_VERIFIED_RECEIVER_BINDING:}") String binding) {
        String endpoint = "http://127.0.0.1:" + port;
        AppConfig local = new AppConfig("local", endpoint, config.sessionSecret(), false, "", "", "[]",
                "", "", endpoint, config.peyApiCredential(), config.peyApiKeyId(), "", 0, 0, config.paySeconds());
        return new PeyProvider(local, clock, json, binding);
    }
}
