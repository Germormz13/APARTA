package mx.aparta.payments;

import java.util.List;
import java.util.UUID;
import mx.aparta.shared.ApiProblem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name = "aparta.mode", havingValue = "pey")
public class LinkInbox {
    private static final Logger LOG = LoggerFactory.getLogger(LinkInbox.class);
    private final JdbcClient jdbc;
    private final Payments payments;
    private final PaymentStore store;
    private final PaymentTransactions transactions;

    LinkInbox(JdbcClient jdbc, Payments payments, PaymentStore store, PaymentTransactions transactions) {
        this.jdbc = jdbc;
        this.payments = payments;
        this.store = store;
        this.transactions = transactions;
    }

    @Transactional
    public void receive(String message, String hash, UUID attempt, String reference, String expectedTransaction, boolean consistent) {
        int inserted = jdbc.sql("""
                INSERT INTO payment_link_notifications(message_id, body_hash, attempt_id, link_ref, expected_transaction, consistent)
                VALUES (:message,:hash,:attempt,:ref,:txn,:consistent) ON CONFLICT DO NOTHING
                """).param("message", message).param("hash", hash).param("attempt", attempt).param("ref", reference)
                .param("txn", expectedTransaction).param("consistent", consistent).update();
        if (inserted == 0 && !jdbc.sql("SELECT body_hash=:hash FROM payment_link_notifications WHERE message_id=:id")
                .param("id", message).param("hash", hash).query(Boolean.class).single()) {
            throw ApiProblem.conflict("Identificador de notificación reutilizado.");
        }
    }

    record Delivery(String message, UUID attempt, String reference, int failures, String expectedTransaction, boolean consistent) {}

    @Scheduled(fixedDelayString = "${APARTA_LINK_SWEEP_MS:5000}")
    public void drain() {
        // Lease one at a time. A crash leaves the signal available after the lease.
        for (int i = 0; i < 10; i++) {
            Delivery delivery = jdbc.sql("""
                    UPDATE payment_link_notifications SET next_read=now()+interval '2 minutes'
                    WHERE message_id=(SELECT message_id FROM payment_link_notifications WHERE next_read<=now()
                        ORDER BY next_read LIMIT 1 FOR UPDATE SKIP LOCKED)
                    RETURNING message_id, attempt_id, link_ref, failures, expected_transaction, consistent
                    """).query((row, index) -> new Delivery(row.getString(1), row.getObject(2, UUID.class),
                            row.getString(3), row.getInt(4), row.getString(5), row.getBoolean(6))).optional().orElse(null);
            if (delivery == null) break;
            handle(delivery);
        }
        poll();
    }

    private void handle(Delivery delivery) {
        String outcome = "VERIFICADO";
        try {
            var attempt = store.get(delivery.attempt());
            if (delivery.consistent()) {
                payments.verify(attempt, delivery.reference(), delivery.expectedTransaction());
            } else {
                transactions.review(attempt, "NOTIFICACION_DISCREPANTE");
            }
            if (store.get(attempt.id()).review()) outcome = "REVISION";
        } catch (ApiProblem unknown) {
            outcome = "REVISION";
        } catch (PaymentProvider.Uncertain temporary) {
            if (delivery.failures() < 4) {
                jdbc.sql("""
                        UPDATE payment_link_notifications SET failures=failures+1,
                            next_read=now()+(:seconds * interval '1 second')
                        WHERE message_id=:id AND next_read IS NOT NULL
                        """).param("seconds", 5 << delivery.failures()).param("id", delivery.message()).update();
                return;
            }
            transactions.review(store.get(delivery.attempt()), "LECTURAS_AGOTADAS");
            outcome = "REVISION";
        }
        jdbc.sql("UPDATE payment_link_notifications SET next_read=NULL, outcome=:result WHERE message_id=:id")
                .param("result", outcome).param("id", delivery.message()).update();
        if ("REVISION".equals(outcome)) LOG.warn("event=payment_notification_review");
    }

    private void poll() {
        List<UUID> due = jdbc.sql("""
                UPDATE payment_attempts SET poll_after=now()+interval '2 minutes'
                WHERE id IN (SELECT id FROM payment_attempts WHERE provider='pey' AND provider_key_id IS NOT NULL
                    AND status IN ('PENDIENTE','INCIERTO','CREANDO') AND poll_after<=now()
                    ORDER BY poll_after LIMIT 3 FOR UPDATE SKIP LOCKED)
                RETURNING id
                """).query(UUID.class).list();
        for (UUID id : due) {
            var attempt = store.get(id);
            if (attempt.reference() == null) {
                transactions.expireOrRecover(attempt, false, null);
                continue;
            }
            try {
                payments.verify(attempt, attempt.reference(), null);
                jdbc.sql("UPDATE payment_attempts SET read_failures=0 WHERE id=:id").param("id", id).update();
            } catch (PaymentProvider.Uncertain temporary) {
                int failures = jdbc.sql("""
                        UPDATE payment_attempts SET read_failures=read_failures+1,
                            poll_after=now()+interval '5 seconds' * power(2, least(4,read_failures))
                        WHERE id=:id RETURNING read_failures
                        """).param("id", id).query(Integer.class).single();
                if (failures >= 5) transactions.review(attempt, "LECTURAS_AGOTADAS");
            }
        }
    }
}
