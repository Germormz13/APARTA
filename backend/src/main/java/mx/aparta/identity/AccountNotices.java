package mx.aparta.identity;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import mx.aparta.shared.ApiProblem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class AccountNotices {
    private static final Logger LOG = LoggerFactory.getLogger(AccountNotices.class);
    private record Pending(UUID id, UUID flow, String purpose, String recipient, String code, int attempts) {}

    private final AccountSettings settings;
    private final AccountCrypto crypto;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final TransactionTemplate transaction;
    private final JavaMailSenderImpl sender;

    AccountNotices(AccountSettings settings, AccountCrypto crypto, JdbcClient jdbc, Clock clock,
                   TransactionTemplate transaction) {
        this.settings = settings;
        this.crypto = crypto;
        this.jdbc = jdbc;
        this.clock = clock;
        this.transaction = transaction;
        this.sender = new JavaMailSenderImpl();
        sender.setHost(settings.mailHost());
        sender.setPort(settings.mailPort());
        sender.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "2000");
        sender.getJavaMailProperties().setProperty("mail.smtp.timeout", "2000");
        sender.getJavaMailProperties().setProperty("mail.smtp.writetimeout", "2000");
    }

    // The caller's transaction commits this message together with its state transition.
    public void deliver(String recipient, UUID flow, String purpose, String code) {
        if (!settings.capture()) {
            throw ApiProblem.unavailable();
        }
        UUID id = UUID.randomUUID();
        OffsetDateTime now = now();
        jdbc.sql("""
                INSERT INTO account_outbox(id,flow_id,purpose,recipient_ciphertext,code_ciphertext,next_attempt_at,expires_at)
                VALUES (:id,:flow,:purpose,:recipient,:code,:now,:expires)
                """).param("id", id).param("flow", flow).param("purpose", purpose)
                .param("recipient", crypto.protect(id, "outbox-recipient", AccountCrypto.email(recipient)))
                .param("code", code == null ? null : crypto.protect(id, "outbox-code", code))
                .param("now", now).param("expires", code == null ? now.plusHours(24) : now.plusMinutes(10)).update();
    }

    void discard(UUID flow, String purpose) {
        jdbc.sql("""
                UPDATE account_outbox SET code_ciphertext=NULL,recipient_ciphertext=NULL,status='EXPIRED'
                WHERE flow_id=:flow AND purpose=:purpose AND status='PENDING'
                """).param("flow", flow).param("purpose", purpose).update();
    }

    @Scheduled(fixedDelay = 750, initialDelay = 750)
    void dispatch() {
        if (!settings.capture()) {
            return;
        }
        for (int i = 0; i < 10; i++) {
            if (!Boolean.TRUE.equals(transaction.execute(status -> deliverNext()))) {
                return;
            }
        }
    }

    private boolean deliverNext() {
        OffsetDateTime now = now();
        Pending job = jdbc.sql("""
                SELECT id,flow_id,purpose,recipient_ciphertext,code_ciphertext,attempts FROM account_outbox
                WHERE status='PENDING' AND next_attempt_at<=:now AND expires_at>:now
                ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                """).param("now", now).query((row, index) -> new Pending(row.getObject(1, UUID.class),
                        row.getObject(2, UUID.class), row.getString(3), row.getString(4), row.getString(5), row.getInt(6)))
                .optional().orElse(null);
        if (job == null) {
            return false;
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom("avisos@aparta.test");
            message.setTo(crypto.reveal(job.id(), "outbox-recipient", job.recipient()));
            message.setSubject("APARTA | " + job.purpose());
            String body = "Trámite " + job.flow() + "\nReferencia de entrega " + job.id() + "\n";
            if (job.code() != null) {
                body += "Código " + crypto.reveal(job.id(), "outbox-code", job.code()) + "\nVence en 10 minutos.\n";
            }
            message.setText(body + "\nEntorno sintético de APARTA.");
            sender.send(message);
            complete(job.id(), "DELIVERED");
        } catch (MailException failure) {
            int attempted = job.attempts() + 1;
            if (attempted >= 5) {
                complete(job.id(), "FAILED");
            } else {
                jdbc.sql("UPDATE account_outbox SET attempts=:number,next_attempt_at=:next WHERE id=:id")
                        .param("id", job.id()).param("number", attempted)
                        .param("next", now.plusSeconds(10L << (attempted - 1))).update();
            }
            LOG.warn("event=account_notice_retry outbox_id={} attempt={}", job.id(), attempted);
        }
        return true;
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
