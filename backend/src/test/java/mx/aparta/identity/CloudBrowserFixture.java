package mx.aparta.identity;

import java.net.URI;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import mx.aparta.ApartaApplication;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@TestConfiguration(proxyBeanMethods = false)
public class CloudBrowserFixture {
    public static void main(String[] args) {
        String database = System.getenv("DATABASE_URL");
        if (database == null || !database.matches(
                "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/aparta_cloud_e2e(?:_restore_[a-f0-9]{8})?")) {
            throw new IllegalStateException("La prueba requiere la base local desechable aparta_cloud_e2e.");
        }
        String configPassword = Objects.requireNonNull(System.getenv("APARTA_CLOUD_E2E_CONFIG_PASSWORD"));
        var merchant = Map.of("id", "33a51766-3c15-402a-a830-c1049b56a947", "login", "comercio-config",
                "bankAccount", "00000000000000000000000002",
                "displayName", "Comercio CONFIG sintético", "passwordHash", new BCryptPasswordEncoder(12).encode(configPassword));
        var application = new SpringApplication(ApartaApplication.class, CloudBrowserFixture.class,
                mx.aparta.provider.PeyBrowserFixture.class);
        application.addListeners((ApplicationListener<ApplicationReadyEvent>) ready -> {
            var context = (WebServerApplicationContext) ready.getApplicationContext();
            System.out.println("APARTA_E2E_READY=" + context.getWebServer().getPort());
        });
        application.run("--aparta.merchants=" + JsonMapper.builder().build().writeValueAsString(List.of(merchant)));
    }

    @Bean
    @Primary
    AccountMailSender testMailSender(AccountSettings settings, ObjectMapper json, Clock clock,
                                     @Value("${APARTA_CLOUD_E2E_MAIL_PORT}") int port) {
        return new ResendAccountMailSender(URI.create("http://127.0.0.1:" + port + "/emails"), json, clock,
                settings.mailFrom(), settings.resendKey());
    }
}
