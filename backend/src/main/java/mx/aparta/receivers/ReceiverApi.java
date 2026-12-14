package mx.aparta.receivers;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.UUID;
import mx.aparta.identity.AccountAccess;
import mx.aparta.identity.AccountAccess.Purpose;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class ReceiverApi {
    record Submission(long version, Receivers.Request proposal) {}
    record Version(long version) {}
    record IncidentAction(String action) {}
    record IncidentReported(UUID id) {}
    private final Receivers receivers;
    private final AccountAccess access;
    private final ReceiverIncidents incidents;

    ReceiverApi(Receivers receivers, AccountAccess access, ReceiverIncidents incidents) {
        this.receivers = receivers;
        this.access = access;
        this.incidents = incidents;
    }

    @PostMapping("/account/bank-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Receivers.View propose(@RequestBody Receivers.Request input, @RequestHeader("Idempotency-Key") UUID key,
                          HttpServletRequest request) {
        return receivers.propose(access.merchant(), access.session(request), input, key);
    }

    @PostMapping("/account/bank-requests/{id}/submit")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Receivers.View submit(@PathVariable UUID id, @RequestHeader("Idempotency-Key") UUID key,
                          @RequestBody Submission input, HttpServletRequest request) {
        var actor = access.merchant();
        return receivers.submit(actor, access.session(request), id, input.version(), key, input.proposal(),
                () -> access.consumeGrant(request, actor, Purpose.BANK, id));
    }

    @GetMapping("/account/bank-requests/{id}")
    Receivers.View view(@PathVariable UUID id) {
        return receivers.read(access.owner(), id);
    }

    @PostMapping("/account/bank-requests/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable UUID id, @RequestBody Version version) {
        receivers.cancel(access.merchant(), id, version.version());
    }

    @GetMapping("/reviews")
    List<Receivers.View> reviews() {
        return receivers.reviews(access.owner());
    }

    @PostMapping("/reviews/{id}/decision")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decide(@PathVariable UUID id, @RequestBody Receivers.Decision decision, HttpServletRequest request) {
        var actor = access.owner();
        receivers.authorizeReview(actor, id);
        access.consumeGrant(request, actor, Purpose.REVIEW, Receivers.reviewIntent(id, decision));
        receivers.decide(actor, id, decision);
    }

    @GetMapping({"/support/cases", "/reviews/incidents"})
    List<ReceiverIncidents.Case> incidents() {
        return incidents.cases(access.owner());
    }

    @PostMapping("/support/receivers/{id}/pause-requests")
    @ResponseStatus(HttpStatus.ACCEPTED)
    IncidentReported report(@PathVariable UUID id, HttpServletRequest request) {
        var actor = access.owner();
        incidents.authorizeReport(actor, id);
        access.consumeGrant(request, actor, Purpose.REPORT_INCIDENT, id);
        return new IncidentReported(incidents.report(actor, id));
    }

    @PostMapping("/reviews/incidents/{id}/decision")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decideIncident(@PathVariable UUID id, @RequestBody IncidentAction input, HttpServletRequest request) {
        var actor = access.owner();
        incidents.authorizeDecision(actor, id);
        access.consumeGrant(request, actor, Purpose.DECIDE_INCIDENT, ReceiverIncidents.intent(id, input.action()));
        incidents.decide(actor, id, input.action());
    }
}
