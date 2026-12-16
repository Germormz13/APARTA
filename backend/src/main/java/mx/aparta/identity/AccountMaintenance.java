package mx.aparta.identity;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
class AccountMaintenance {
    private final JdbcClient jdbc;

    AccountMaintenance(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void prune() {
        jdbc.sql("DELETE FROM account_signups WHERE expires_at <= clock_timestamp()").update();
        jdbc.sql("DELETE FROM account_changes WHERE expires_at <= clock_timestamp()").update();
        jdbc.sql("DELETE FROM account_recovery_requests WHERE expires_at <= clock_timestamp() AND kind<>'REVIEW'").update();
        jdbc.sql("DELETE FROM account_email_proofs WHERE window_start <= clock_timestamp() - interval '1 day'").update();
        jdbc.sql("""
                UPDATE account_email_proofs SET digest=NULL WHERE digest IS NOT NULL AND expires_at<=clock_timestamp()
                """).update();
        jdbc.sql("DELETE FROM account_mail_limits WHERE window_start <= clock_timestamp() - interval '1 hour'").update();
        jdbc.sql("DELETE FROM account_mail_ip_limits WHERE window_start <= clock_timestamp() - interval '1 hour'").update();
        jdbc.sql("DELETE FROM account_auth_limits WHERE window_start <= clock_timestamp() - interval '15 minutes'").update();
        jdbc.sql("""
                UPDATE account_outbox SET status='EXPIRED',recipient_ciphertext=NULL,code_ciphertext=NULL
                WHERE status='PENDING' AND expires_at<=clock_timestamp()
                """).update();
    }
}
