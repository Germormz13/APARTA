package mx.aparta.identity;

import java.time.Duration;
import java.util.UUID;

interface AccountMailSender {
    record Message(UUID id, String recipient, String subject, String text) {}
    enum Outcome { ACCEPTED, RETRY, FAILED }
    record Result(Outcome outcome, Duration retryAfter) {
        static final Result ACCEPTED = new Result(Outcome.ACCEPTED, Duration.ZERO);
        static final Result RETRY = new Result(Outcome.RETRY, Duration.ZERO);
        static final Result FAILED = new Result(Outcome.FAILED, Duration.ZERO);
    }

    Result send(Message message);
}
