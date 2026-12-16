package mx.aparta.identity;

import java.nio.BufferUnderflowException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import mx.aparta.shared.ApiProblem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class AccountNotices {
    private static final Logger LOG = LoggerFactory.getLogger(AccountNotices.class);
    private record Pending(UUID id, UUID flow, String purpose, String recipient, String code, int attempts,
                           OffsetDateTime expires) {}

    private final AccountSettings settings;
    private final AccountCrypto crypto;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final AccountMailSender sender;

    AccountNotices(AccountSettings settings, AccountCrypto crypto, JdbcClient jdbc, Clock clock,
                   TransactionTemplate transaction, AccountMailSender sender) {
        this.settings = settings;
        this.crypto = crypto;
        this.jdbc = jdbc;
        this.clock = clock;
        this.transaction = transaction;
        this.sender = sender;
    }

    public void deliver(String recipient, UUID flow, String purpose) {
        deliver(recipient, flow, purpose, null, now().plusHours(24));
    }

    // The caller's transaction commits this message together with its state transition.
    void deliver(String recipient, UUID flow, String purpose, String code, OffsetDateTime expires) {
        if (!settings.mailAvailable()) {
            throw ApiProblem.unavailable();
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO account_outbox(id,flow_id,purpose,recipient_ciphertext,code_ciphertext,next_attempt_at,expires_at)
                VALUES (:id,:flow,:purpose,:recipient,:code,:now,:expires)
                """).param("id", id).param("flow", flow).param("purpose", purpose)
                .param("recipient", crypto.protect(id, "outbox-recipient", AccountCrypto.email(recipient)))
                .param("code", code == null ? null : crypto.protect(id, "outbox-code", code))
                .param("now", now()).param("expires", expires).update();
    }

    void discard(UUID flow, String purpose) {
        jdbc.sql("""
                UPDATE account_outbox SET code_ciphertext=NULL,recipient_ciphertext=NULL,status='EXPIRED'
                WHERE flow_id=:flow AND purpose=:purpose AND status='PENDING'
                """).param("flow", flow).param("purpose", purpose).update();
    }

    @Scheduled(fixedDelay = 750, initialDelay = 750)
    void dispatch() {
        if (!settings.mailAvailable()) {
            return;
        }
        for (int i = 0; i < 10 && !Thread.currentThread().isInterrupted(); i++) {
            if (!Boolean.TRUE.equals(transaction.execute(status -> deliverNext()))) {
                return;
            }
        }
    }

    private boolean deliverNext() {
        OffsetDateTime now = now();
        Pending job = jdbc.sql("""
                SELECT id,flow_id,purpose,recipient_ciphertext,code_ciphertext,attempts,expires_at FROM account_outbox
                WHERE status='PENDING' AND next_attempt_at<=:now AND expires_at>:now
                    AND (:registration OR purpose<>'SIGNUP')
                ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                """).param("now", now).param("registration", settings.registration())
                .query((row, index) -> new Pending(row.getObject(1, UUID.class),
                        row.getObject(2, UUID.class), row.getString(3), row.getString(4), row.getString(5), row.getInt(6),
                        row.getObject(7, OffsetDateTime.class)))
                .optional().orElse(null);
        if (job == null) {
            return false;
        }
        if (!job.expires().isAfter(now())) {
            discard(job.id());
            return true;
        }
        AccountMailSender.Message message;
        try {
            message = message(job);
        } catch (IllegalArgumentException | IllegalStateException | BufferUnderflowException ignored) {
            complete(job.id(), "FAILED");
            logFailure(job, "INVALID_PAYLOAD");
            return true;
        }
        var result = sender.send(message);
        switch (result.outcome()) {
            case ACCEPTED -> complete(job.id(), "DELIVERED");
            case FAILED -> complete(job.id(), "FAILED");
            case RETRY -> retry(job, result.retryAfter());
        }
        if (result.outcome() != AccountMailSender.Outcome.ACCEPTED) {
            logFailure(job, result.outcome().name());
        }
        return true;
    }

    private AccountMailSender.Message message(Pending job) {
        String body = "Trámite " + job.flow() + "\nReferencia de entrega " + job.id() + "\n";
        if (job.code() != null) {
            body += "Código " + crypto.reveal(job.id(), "outbox-code", job.code()) + "\nVence en 10 minutos.\n";
        }
        String footer = settings.capture() ? "Entorno sintético de APARTA." : "Si no solicitaste este trámite, ignora el mensaje.";
        return new AccountMailSender.Message(job.id(), crypto.reveal(job.id(), "outbox-recipient", job.recipient()),
                "APARTA | " + job.purpose(), body + "\n" + footer);
    }

    private void retry(Pending job, Duration retryAfter) {
        int attempts = job.attempts() + 1;
        if (attempts >= 5) {
            complete(job.id(), "FAILED");
            return;
        }
        Duration backoff = Duration.ofSeconds(10L << (attempts - 1));
        Duration delay = retryAfter.compareTo(backoff) > 0 ? retryAfter : backoff;
        OffsetDateTime now = now();
        if (delay.compareTo(Duration.between(now, job.expires())) >= 0) {
            complete(job.id(), "EXPIRED");
            return;
        }
        jdbc.sql("UPDATE account_outbox SET attempts=:number,next_attempt_at=:next WHERE id=:id")
                .param("id", job.id()).param("number", attempts).param("next", now.plus(delay)).update();
    }

    private void discard(UUID id) {
        jdbc.sql("UPDATE account_outbox SET status='EXPIRED',recipient_ciphertext=NULL,code_ciphertext=NULL WHERE id=:id")
                .param("id", id).update();
    }

    private static void logFailure(Pending job, String category) {
        LOG.warn("event=account_notice_failure outbox_id={} attempt={} category={}", job.id(), job.attempts() + 1, category);
    }

    private void complete(UUID id, String state) {
        jdbc.sql("""
                UPDATE account_outbox SET status=:state,attempts=attempts+1,
                    recipient_ciphertext=NULL,code_ciphertext=NULL WHERE id=:id
                """).param("id", id).param("state", state).update();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
