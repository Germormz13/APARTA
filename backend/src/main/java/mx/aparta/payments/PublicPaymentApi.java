package mx.aparta.payments;

import org.springframework.http.HttpStatus;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PublicPaymentApi {
    private final Payments payments;

    PublicPaymentApi(Payments payments) {
        this.payments = payments;
    }

    @GetMapping("/api/public/{token}")
    Payments.PublicView view(@PathVariable String token) {
        return payments.publicView(token);
    }
}

@RestController
@ConditionalOnProperty(name = "aparta.mode", havingValue = "local")
class SimulatedPaymentApi {
    private final Payments payments;

    SimulatedPaymentApi(Payments payments) {
        this.payments = payments;
    }

    @PostMapping("/api/public/{token}/simular")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void simulate(@PathVariable String token) {
        payments.simulate(token);
    }
}
