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

    IssuancePolicy(AppConfig config, @Value("${APARTA_PAYMENTS_ISSUANCE_ENABLED:false}") String flag,
                   @Value("${PEY_VERIFIED_RECEIVER_BINDING:}") String receiver) {
        mode = config.mode();
        enabled = switch (flag) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("APARTA_PAYMENTS_ISSUANCE_ENABLED inválido");
        };
        String prefix = config.peyApiKeyId() + "/";
        this.receiver = receiver.startsWith(prefix) ? receiver.substring(prefix.length()) : "";
        if (enabled && ("disabled".equals(mode) || ("pey".equals(mode) && !AppConfig.ulid(this.receiver)))) {
            throw new IllegalArgumentException("La emisión requiere un modo y un receptor autorizados");
        }
    }

    public boolean enabled() {
        return enabled;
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
