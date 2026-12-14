package mx.aparta.identity;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
class AccountIdentifiers {
    private final JdbcClient jdbc;
    private final Clock clock;

    AccountIdentifiers(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    void lock(String kind, String value) {
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(:entry,0))")
                .param("entry", "aparta/account/" + kind + "/" + value).query(Integer.class).single();
    }

    boolean usernameReserved(String login) {
        return jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM account_signups WHERE login=:value AND expires_at>:now)
                    """).param("value", login).param("now", now()).query(Boolean.class).single();
    }

    boolean emailReserved(String emailKey) {
        return jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM account_signups WHERE email_key=:value AND expires_at>:now)
                    """).param("value", emailKey).param("now", now()).query(Boolean.class).single();
    }

    void removeExpired(String login, String emailKey) {
        var expired = jdbc.sql("""
                DELETE FROM account_signups WHERE expires_at<=:now AND (login=:login OR email_key=:email) RETURNING id
                """).param("login", login).param("email", emailKey).param("now", now()).query(UUID.class).list();
        for (UUID id : expired) {
            jdbc.sql("DELETE FROM account_email_proofs WHERE flow_id=:id").param("id", id).update();
        }
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
