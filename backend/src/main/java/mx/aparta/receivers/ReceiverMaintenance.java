package mx.aparta.receivers;

import mx.aparta.shared.ApiProblem;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ReceiverMaintenance {
    private final Receivers receivers;

    ReceiverMaintenance(Receivers receivers) {
        this.receivers = receivers;
    }

    @Scheduled(fixedDelayString = "${APARTA_RECEIVER_SWEEP_MS:30000}", initialDelayString = "${APARTA_RECEIVER_SWEEP_MS:30000}")
    void refresh() {
        for (var id : receivers.due()) {
            try {
                receivers.promoteReady(id);
            } catch (ApiProblem stale) {
                // A concurrent revocation or cancellation already invalidated the candidate.
            }
        }
    }
}
