package mx.aparta.identity;

import mx.aparta.identity.Merchants.Actor;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
public final class IssuancePolicy {
    private final String mode;
    private final boolean enabled;
    private final String receiver;
    private final boolean singleMerchant;

    IssuancePolicy(AppConfig config, @Value("${APARTA_PAYMENTS_ISSUANCE_ENABLED:false}") String flag,
                   @Value("${PEY_VERIFIED_RECEIVER_BINDING:}") String receiver) {
        mode = config.mode();
        enabled = switch (flag) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("APARTA_PAYMENTS_ISSUANCE_ENABLED inválido");
        };
        singleMerchant = "pey".equals(mode) && receiver.isEmpty();
        this.receiver = "pey".equals(mode) ? config.linkReceiver(receiver) : "";
        if (enabled && "disabled".equals(mode)) {
            throw new IllegalArgumentException("APARTA_PAYMENTS_ISSUANCE_ENABLED requiere modo local o pey");
        }
    }

    public boolean enabled() {
        return enabled;
    }

    void checkConfiguredReceiver(java.util.List<Merchants.Provisioned> accounts) {
        if (singleMerchant && accounts.size() != 1) {
            throw new IllegalArgumentException("Configura un solo comercio en APARTA_MERCHANTS_JSON para la llave de Links de Pago");
        }
        if (!singleMerchant && enabled && "pey".equals(mode)
                && accounts.stream().filter(account -> receiver.equals(account.bankAccount())).count() != 1) {
            throw new IllegalArgumentException("PEY_VERIFIED_RECEIVER_BINDING debe corresponder al bankAccount "
                    + "de exactamente un comercio en APARTA_MERCHANTS_JSON");
        }
    }

    String merchantReceiver(String configured) {
        return singleMerchant ? receiver : configured;
    }

    public boolean canIssue(Actor actor) {
        return enabled && actor.bankAccount() != null && eligible(actor);
    }

    public void requireEligible(Actor actor) {
        if (!eligible(actor)) {
            throw new ApiProblem(HttpStatus.FORBIDDEN, "El comercio no tiene autorización de emisión.");
        }
    }

    private boolean eligible(Actor actor) {
        return actor.provisioned() && (!"pey".equals(mode) || receiver.equals(actor.bankAccount()));
    }
}
