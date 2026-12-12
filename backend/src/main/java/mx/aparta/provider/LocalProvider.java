package mx.aparta.provider;

import java.time.Clock;
import java.util.List;
import mx.aparta.payments.PaymentProvider;
import mx.aparta.shared.AppConfig;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "aparta.mode", havingValue = "local")
public class LocalProvider implements PaymentProvider {
    private final AppConfig config;
    private final Clock clock;

    public LocalProvider(AppConfig config, Clock clock) {
        this.config = config;
        this.clock = clock;
    }

    @Override
    public Created create(Create request) {
        return new Created("test-" + request.attempt(), null, request.recipient(), clock.instant().plusSeconds(config.paySeconds()));
    }

    @Override
    public Status query(Query request) {
        return new Status(true, List.of());
    }
}
