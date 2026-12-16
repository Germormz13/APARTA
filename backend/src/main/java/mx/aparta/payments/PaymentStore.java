package mx.aparta.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import mx.aparta.payments.PaymentProvider.Notice;
import mx.aparta.shared.ApiProblem;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PaymentStore {
    private static final String ATTEMPTS = """
            SELECT p.*, c.transaction_ref, c.confirmed_at
            FROM payment_attempts p LEFT JOIN payment_credits c ON c.attempt_id=p.id
            """;
    private final JdbcClient jdbc;

    record Attempt(UUID id, UUID orderId, PaymentType type, long amount, PaymentStatus status, String provider,
                   String reference, String account, String recipient, String qr, String checkoutUrl, String keyId, Long requested, boolean review,
                   Instant created, Instant payUntil, Instant publicUntil, String transaction, Instant confirmed) {}

    PaymentStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Attempt create(UUID id, UUID order, UUID key, PaymentType type, long cents, String provider,
                   String bank, String recipient, String hash, Instant now, Long requested, String keyId) {
        jdbc.sql("""
                INSERT INTO payment_attempts(id, order_id, request_key, kind, amount_cents, status, provider,
                    bank_account, recipient_name, public_token_hash, created_at, public_until, requested_cents, provider_key_id)
                VALUES (:id, :orderId, :key, :type, :cents, 'CREANDO', :provider, :bank, :recipient, :hash, :now, :until, :requested, :keyId)
                """).param("id", id).param("orderId", order).param("key", key).param("type", type.name())
                .param("cents", cents).param("provider", provider).param("bank", bank).param("recipient", recipient)
                .param("keyId", keyId).param("requested", requested).param("hash", hash).param("now", utc(now)).param("until", utc(now.plusSeconds(7 * 86_400L)))
                .update();
        return get(id);
    }

    Attempt get(UUID id) {
        return jdbc.sql(ATTEMPTS + "WHERE p.id=:id").param("id", id).query(PaymentStore::map)
                .optional().orElseThrow(ApiProblem::missing);
    }

    Attempt lock(UUID id) {
        return jdbc.sql(ATTEMPTS + "WHERE p.id=:id FOR NO KEY UPDATE OF p").param("id", id)
                .query(PaymentStore::map).optional().orElseThrow(ApiProblem::missing);
    }

    Optional<Attempt> byKey(UUID order, UUID key) {
        return jdbc.sql(ATTEMPTS + "WHERE p.order_id=:order AND p.request_key=:key")
                .param("order", order).param("key", key).query(PaymentStore::map).optional();
    }

    Optional<Attempt> byReference(String provider, String reference) {
        return jdbc.sql(ATTEMPTS + "WHERE p.provider=:provider AND p.provider_ref=:reference")
                .param("provider", provider).param("reference", reference).query(PaymentStore::map).optional();
    }

    Attempt byToken(String hash) {
        return jdbc.sql(ATTEMPTS + "WHERE p.public_token_hash=:hash")
                .param("hash", hash).query(PaymentStore::map).optional().orElseThrow(ApiProblem::missing);
    }

    List<Attempt> byOrder(UUID order) {
        return jdbc.sql(ATTEMPTS + "WHERE p.order_id=:order ORDER BY p.created_at DESC, p.id DESC")
                .param("order", order).query(PaymentStore::map).list();
    }

    Optional<Attempt> active(UUID order, PaymentType type) {
        return jdbc.sql(ATTEMPTS + """
                WHERE p.order_id=:order AND p.kind=:type AND p.status IN ('CREANDO','PENDIENTE','INCIERTO')
                """).param("order", order).param("type", type.name()).query(PaymentStore::map).optional();
    }

    boolean unresolved(UUID order, boolean includeActive) {
        return jdbc.sql("""
                SELECT exists(SELECT 1 FROM payment_attempts WHERE order_id=:order
                 AND (review_required OR (:includeActive AND status IN ('CREANDO','PENDIENTE','INCIERTO'))))
                """).param("order", order).param("includeActive", includeActive).query(Boolean.class).single();
    }

    long credits(UUID order) {
        return jdbc.sql("""
                SELECT coalesce(sum(p.amount_cents), 0) FROM payment_credits c
                JOIN payment_attempts p ON p.id=c.attempt_id WHERE p.order_id=:order
                """).param("order", order).query(Long.class).single();
    }

    boolean credit(Attempt attempt, Notice notice) {
        return jdbc.sql("""
                INSERT INTO payment_credits (attempt_id, provider, transaction_ref, confirmed_at)
                VALUES (:id,:provider,:transaction,:at) ON CONFLICT DO NOTHING
                """).param("id", attempt.id()).param("provider", attempt.provider())
                .param("transaction", notice.transaction()).param("at", utc(notice.paidAt())).update() == 1;
    }

    void lockReference(String reference) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:ref, 1))")
                .param("ref", reference).query((row, index) -> true).single();
    }

    void bindRecovered(Attempt attempt, String reference, int seconds) {
        jdbc.sql("UPDATE payment_attempts SET provider_ref=:ref, status='INCIERTO', pay_until=:until WHERE id=:id")
                .param("id", attempt.id()).param("ref", reference)
                .param("until", utc(attempt.created().plusSeconds(seconds))).update();
    }

    void created(UUID id, PaymentProvider.Created created) {
        jdbc.sql("""
                UPDATE payment_attempts SET status=:status, provider_ref=:ref, qr_payload=:qr, checkout_url=:checkout,
                    recipient_name=:recipient, pay_until=:until WHERE id=:id
                """).param("id", id).param("status", created.checkoutUrl() == null ? "PENDIENTE" : "INCIERTO")
                .param("ref", created.reference()).param("qr", created.qr()).param("checkout", created.checkoutUrl())
                .param("recipient", created.recipient()).param("until", utc(created.payUntil())).update();
    }

    void status(UUID id, PaymentStatus status, boolean review) {
        jdbc.sql("""
                UPDATE payment_attempts SET status=:status, review_required=review_required OR :review,
                    qr_payload=CASE WHEN :status IN ('CREANDO','PENDIENTE','INCIERTO') THEN qr_payload END
                WHERE id=:id
                """).param("status", status.name()).param("review", review).param("id", id).update();
    }

    boolean lockEvent(Notice notice) {
        // Serialize across orders as well as within an order so an external ID has just one outcome.
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", "event:" + notice.source() + ":" + notice.key()).query((row, index) -> true).single();
        return !jdbc.sql("""
                SELECT exists(SELECT 1 FROM payment_events WHERE source=:source AND external_key=:key)
                """).param("source", notice.source()).param("key", notice.key()).query(Boolean.class).single();
    }

    void event(Attempt attempt, Notice notice, String outcome) {
        jdbc.sql("""
                INSERT INTO payment_events (id, attempt_id, source, external_key, provider_ref, transaction_ref,
                    reported_cents, paid_at, body_hash, outcome)
                VALUES (:id,:attempt,:source,:key,:ref,:transaction,:cents,:at,:hash,:outcome)
                """).param("id", UUID.randomUUID()).param("attempt", attempt == null ? null : attempt.id())
                .param("source", notice.source()).param("key", notice.key()).param("ref", notice.providerRef())
                .param("transaction", notice.transaction()).param("cents", notice.cents())
                .param("at", utc(notice.paidAt())).param("hash", notice.bodyHash()).param("outcome", outcome).update();
    }

    static OffsetDateTime utc(Instant timestamp) {
        return timestamp == null ? null : timestamp.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet row, String field) throws SQLException {
        OffsetDateTime timestamp = row.getObject(field, OffsetDateTime.class);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Attempt map(ResultSet row, int index) throws SQLException {
        return new Attempt(row.getObject("id", UUID.class), row.getObject("order_id", UUID.class),
                PaymentType.valueOf(row.getString("kind")), row.getLong("amount_cents"),
                PaymentStatus.valueOf(row.getString("status")), row.getString("provider"), row.getString("provider_ref"),
                row.getString("bank_account"), row.getString("recipient_name"), row.getString("qr_payload"),
                row.getString("checkout_url"), row.getString("provider_key_id"), row.getObject("requested_cents", Long.class), row.getBoolean("review_required"), instant(row, "created_at"), instant(row, "pay_until"),
                instant(row, "public_until"), row.getString("transaction_ref"), instant(row, "confirmed_at"));
    }
}
