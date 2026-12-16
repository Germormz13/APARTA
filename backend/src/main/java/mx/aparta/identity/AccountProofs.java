package mx.aparta.identity;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import mx.aparta.shared.ApiProblem;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountProofs {
    public enum Purpose { SIGNUP, OLD_EMAIL, NEW_EMAIL, RECOVERY }
    enum PasswordResult { MATCH, REJECTED, THROTTLED }
    public record Destination(UUID flow, Purpose purpose, String email) {}
    private record Proof(String recipient, String digest, int attempts, int sends, OffsetDateTime window,
                         OffsetDateTime sent, OffsetDateTime expires, OffsetDateTime verified) {}
    private record LoginLimit(OffsetDateTime window, OffsetDateTime next, int attempts) {}

    private final JdbcClient jdbc;
    private final AccountCrypto crypto;
    private final AccountNotices notices;
    private final Clock clock;

    AccountProofs(JdbcClient jdbc, AccountCrypto crypto, AccountNotices notices, Clock clock) {
        this.jdbc = jdbc;
        this.crypto = crypto;
        this.notices = notices;
        this.clock = clock;
    }

    @Transactional
    public boolean send(Destination target, String ip) {
        OffsetDateTime now = now();
        int ipAllowed = jdbc.sql("""
                INSERT INTO account_mail_ip_limits(subject_key,window_start,sends) VALUES (:key,:now,1)
                ON CONFLICT (subject_key) DO UPDATE SET
                    window_start=CASE WHEN account_mail_ip_limits.window_start<=:hour THEN :now ELSE account_mail_ip_limits.window_start END,
                    sends=CASE WHEN account_mail_ip_limits.window_start<=:hour THEN 1 ELSE account_mail_ip_limits.sends+1 END
                WHERE account_mail_ip_limits.window_start<=:hour OR account_mail_ip_limits.sends<20
                """).param("key", crypto.digest("mail-ip", ip)).param("now", now).param("hour", now.minusHours(1)).update();
        if (ipAllowed != 1) {
            return false;
        }
        String recipient = crypto.digest("email-index", target.email());
        jdbc.sql("""
                INSERT INTO account_email_proofs (flow_id,purpose,recipient_key,window_start)
                VALUES (:id,:purpose,:recipient,:now) ON CONFLICT DO NOTHING
                """).param("id", target.flow()).param("purpose", target.purpose().name())
                .param("recipient", recipient).param("now", now).update();
        Proof proof = get(target);
        boolean newWindow = !proof.window().plusHours(1).isAfter(now);
        if (!proof.recipient().equals(recipient) || proof.attempts() >= 5 || proof.verified() != null) {
            return false;
        }
        if ((!newWindow && proof.sends() >= 3) || (proof.sent() != null && proof.sent().plusSeconds(60).isAfter(now))) {
            return false;
        }
        int permitted = jdbc.sql("""
                INSERT INTO account_mail_limits (recipient_key,window_start,sends) VALUES (:recipient,:now,1)
                ON CONFLICT (recipient_key) DO UPDATE SET
                    window_start=CASE WHEN account_mail_limits.window_start <= :hour THEN :now
                        ELSE account_mail_limits.window_start END,
                    sends=CASE WHEN account_mail_limits.window_start <= :hour THEN 1 ELSE account_mail_limits.sends+1 END
                WHERE account_mail_limits.window_start <= :hour OR account_mail_limits.sends < 3
                """).param("recipient", recipient).param("now", now).param("hour", now.minusHours(1)).update();
        if (permitted != 1) {
            return false;
        }
        String code;
        String nextDigest;
        OffsetDateTime expires = now.plusMinutes(10);
        do {
            code = AccountCrypto.code();
            nextDigest = digest(target, code);
        } while (crypto.matchesDigest(proof.digest(), nextDigest));
        jdbc.sql("""
                UPDATE account_email_proofs SET digest=:digest, sent_at=:now, expires_at=:expires,
                    sends=:sends, window_start=:window WHERE flow_id=:id AND purpose=:purpose
                """).param("id", target.flow()).param("purpose", target.purpose().name()).param("now", now)
                .param("digest", nextDigest).param("expires", expires)
                .param("sends", newWindow ? 1 : proof.sends() + 1)
                .param("window", newWindow ? now : proof.window()).update();
        notices.discard(target.flow(), target.purpose().name());
        notices.deliver(target.email(), target.flow(), target.purpose().name(), code, expires);
        return true;
    }

    @Transactional
    public boolean verify(Destination target, String code) {
        OffsetDateTime now = now();
        Proof proof = get(target);
        if (proof == null || proof.attempts() >= 5 || proof.digest() == null || !proof.expires().isAfter(now)
                || !proof.recipient().equals(crypto.digest("email-index", target.email()))) {
            return false;
        }
        boolean valid = code != null && code.matches("[0-9]{8}")
                && crypto.matchesDigest(proof.digest(), digest(target, code));
        jdbc.sql("""
                UPDATE account_email_proofs SET attempts=attempts+1,
                    digest=CASE WHEN :valid OR attempts=4 THEN NULL ELSE digest END,
                    verified_at=CASE WHEN :valid THEN :now ELSE NULL END
                WHERE flow_id=:id AND purpose=:purpose
                """).param("id", target.flow()).param("purpose", target.purpose().name())
                .param("valid", valid).param("now", now).update();
        if (valid || proof.attempts() == 4) {
            notices.discard(target.flow(), target.purpose().name());
        }
        return valid;
    }

    public void require(Destination target) {
        require(target, 10);
    }

    void require(Destination target, int minutesSinceVerification) {
        Proof proof = get(target);
        OffsetDateTime now = now();
        if (proof == null || proof.verified() == null || !proof.expires().isAfter(now)
                || !proof.verified().plusMinutes(minutesSinceVerification).isAfter(now)
                || !proof.recipient().equals(crypto.digest("email-index", target.email()))) {
            throw ApiProblem.conflict("Verifica el correo para esta solicitud antes de continuar.");
        }
    }

    public void remove(UUID flow) {
        jdbc.sql("DELETE FROM account_email_proofs WHERE flow_id=:id").param("id", flow).update();
        for (Purpose purpose : Purpose.values()) {
            notices.discard(flow, purpose.name());
        }
    }

    @Transactional
    PasswordResult password(String subject, String raw, String encoded) {
        OffsetDateTime now = now();
        String key = crypto.digest("auth-limit", subject);
        jdbc.sql("""
                INSERT INTO account_auth_limits(subject_key,window_start) VALUES (:key,:now) ON CONFLICT DO NOTHING
                """).param("key", key).param("now", now).update();
        LoginLimit limit = jdbc.sql("""
                SELECT window_start,next_attempt_at,attempts FROM account_auth_limits WHERE subject_key=:key FOR UPDATE
                """).param("key", key).query((row, i) -> new LoginLimit(row.getObject(1, OffsetDateTime.class),
                        row.getObject(2, OffsetDateTime.class), row.getInt(3))).single();
        boolean expired = !limit.window().plusMinutes(15).isAfter(now);
        if (!expired && limit.next() != null && limit.next().isAfter(now)) {
            return PasswordResult.THROTTLED;
        }
        if (crypto.matches(raw, encoded)) {
            jdbc.sql("DELETE FROM account_auth_limits WHERE subject_key=:key").param("key", key).update();
            return PasswordResult.MATCH;
        }
        int failures = expired ? 1 : Math.min(limit.attempts() + 1, 30);
        OffsetDateTime retry = failures < 5 ? null : now.plusSeconds(15L << Math.min(failures - 5, 5));
        jdbc.sql("""
                UPDATE account_auth_limits SET window_start=:start,attempts=:count,next_attempt_at=:next WHERE subject_key=:key
                """).param("key", key).param("start", expired ? now : limit.window())
                .param("count", failures).param("next", retry).update();
        return failures >= 5 ? PasswordResult.THROTTLED : PasswordResult.REJECTED;
    }

    private Proof get(Destination target) {
        return jdbc.sql("""
                SELECT recipient_key,digest,attempts,sends,window_start,sent_at,expires_at,verified_at
                FROM account_email_proofs WHERE flow_id=:id AND purpose=:purpose FOR UPDATE
                """).param("id", target.flow()).param("purpose", target.purpose().name()).query((row, i) ->
                        new Proof(row.getString(1), row.getString(2), row.getInt(3), row.getInt(4),
                                row.getObject(5, OffsetDateTime.class), row.getObject(6, OffsetDateTime.class),
                                row.getObject(7, OffsetDateTime.class), row.getObject(8, OffsetDateTime.class)))
                .optional().orElse(null);
    }

    private String digest(Destination target, String code) {
        return crypto.digest("email-proof", target.flow() + ":" + target.purpose() + ":" + target.email() + ":" + code);
    }

    public OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    public static ApiProblem limit() {
        return new ApiProblem(HttpStatus.TOO_MANY_REQUESTS, "Espera antes de volver a solicitar una verificación.");
    }
}
