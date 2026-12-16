package mx.aparta.identity;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
class AccountMailConfiguration {
    @Bean
    AccountMailSender accountMailSender(AccountSettings settings, ObjectMapper json, Clock clock) {
        return switch (settings.mailMode()) {
            case DISABLED -> message -> AccountMailSender.Result.FAILED;
            case CAPTURE -> new CaptureAccountMailSender(settings.mailFrom(), settings.mailHost(), settings.mailPort());
            case RESEND -> new ResendAccountMailSender(ResendAccountMailSender.ENDPOINT, json, clock,
                    settings.mailFrom(), settings.resendKey());
        };
    }
}
