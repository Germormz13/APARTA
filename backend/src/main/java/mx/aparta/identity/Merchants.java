package mx.aparta.identity;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import mx.aparta.receivers.ReceiverRecords;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.AppConfig;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Merchants implements ApplicationRunner, UserDetailsService {
    private final JdbcClient jdbc;
    private final AppConfig config;
    private final ObjectMapper json;
    private final PasswordEncoder encoder;
    private final ReceiverRecords receivers;
    private final AccountIdentifiers identifiers;
    private final IssuancePolicy issuance;

    public record Actor(UUID id, String name, String bankAccount, boolean provisioned) {}
    record Provisioned(UUID id, String login, String displayName, String passwordHash, String bankAccount) {}

    public Merchants(JdbcClient jdbc, AppConfig config, ObjectMapper json, PasswordEncoder encoder,
                     ReceiverRecords receivers, AccountIdentifiers identifiers, IssuancePolicy issuance) {
        this.jdbc = jdbc;
        this.config = config;
        this.json = json;
        this.encoder = encoder;
        this.receivers = receivers;
        this.identifiers = identifiers;
        this.issuance = issuance;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments arguments) {
        jdbc.sql("INSERT INTO aparta_environment (mode) VALUES (:mode) ON CONFLICT DO NOTHING")
                .param("mode", config.mode()).update();
        String storedMode = jdbc.sql("SELECT mode FROM aparta_environment FOR UPDATE").query(String.class).single();
        if (!storedMode.equals(config.mode())) {
            throw new IllegalStateException("APARTA_MODE no corresponde al modo registrado en PostgreSQL. "
                    + "Usa la base del ambiente seleccionado.");
        }
        List<Provisioned> accounts = configuration();
        issuance.checkConfiguredReceiver(accounts);
        if (!config.mode().equals("disabled") && accounts.isEmpty()) {
            throw new IllegalStateException("Configura al menos un comercio para el ambiente");
        }
        jdbc.sql("UPDATE merchants SET enabled = false WHERE enabled AND origin='CONFIG'").update();
        for (Provisioned account : accounts) {
            if (account.id() == null || account.login() == null || !normalize(account.login()).matches("[a-z0-9._@+\\-]{3,120}")
                    || account.displayName() == null || account.displayName().isBlank()
                    || account.displayName().length() > 120 || account.displayName().chars().anyMatch(Character::isISOControl)
                    || account.passwordHash() == null || !account.passwordHash().matches("\\$2[aby]\\$(1[2-5])\\$[./0-9A-Za-z]{53}")) {
                throw new IllegalArgumentException("La configuración de un comercio es inválida");
            }
            String login = normalize(account.login());
            identifiers.lock("login", login);
            if (identifiers.usernameReserved(login)) {
                throw new IllegalStateException("El usuario configurado tiene una reserva de alta vigente");
            }
            int provisioned = jdbc.sql("""
                    INSERT INTO merchants (id, login, display_name, password_hash, bank_account, enabled)
                    VALUES (:id, :login, :name, :hash, :bank, true)
                    ON CONFLICT (id) DO UPDATE SET login=excluded.login, display_name=excluded.display_name,
                        password_hash=excluded.password_hash, bank_account=excluded.bank_account, enabled=true
                    WHERE merchants.origin='CONFIG'
                    """).param("id", account.id()).param("login", login)
                    .param("name", account.displayName().strip()).param("hash", account.passwordHash())
                    .param("bank", issuance.merchantReceiver(account.bankAccount())).update();
            if (provisioned != 1) {
                throw new IllegalStateException("El comercio configurado coincide con una cuenta registrada");
            }
        }
    }

    private List<Provisioned> configuration() {
        if (config.mode().equals("local")) {
            if (config.testPassword().equals(config.secondTestPassword())) {
                throw new IllegalArgumentException("Configura dos contraseñas de prueba diferentes");
            }
            return List.of(local("mariana", "Taller Mariana (prueba)", config.testPassword()),
                    local("alex", "Estudio Alex (prueba)", config.secondTestPassword()));
        }
        try {
            return json.readValue(config.merchants(), new TypeReference<List<Provisioned>>() {});
        } catch (Exception failure) {
            throw new IllegalArgumentException("El formato de APARTA_MERCHANTS_JSON no es válido");
        }
    }

    private Provisioned local(String login, String name, String password) {
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (password.isBlank() || password.length() < 14 || bytes > 72) {
            throw new IllegalArgumentException("Cada contraseña de prueba debe tener al menos 14 caracteres y hasta 72 bytes");
        }
        UUID id = UUID.nameUUIDFromBytes(("aparta-local-" + login).getBytes(StandardCharsets.UTF_8));
        return new Provisioned(id, login, name, encoder.encode(password), "local-" + login);
    }

    @Override
    public UserDetails loadUserByUsername(String login) throws UsernameNotFoundException {
        return jdbc.sql("SELECT id, password_hash FROM merchants WHERE login=:login AND enabled AND origin='CONFIG'")
                .param("login", normalize(login))
                .query((row, index) -> User.withUsername(row.getString("id"))
                        .password(row.getString("password_hash")).roles("MERCHANT").build())
                .optional().orElseThrow(() -> new UsernameNotFoundException("Credenciales inválidas"));
    }

    public Actor actor(String principal) {
        return findActor(UUID.fromString(principal), false);
    }

    public Actor lockActor(UUID id) {
        Actor actor = findActor(id, true);
        return new Actor(id, receivers.receiptLabel(id, actor.bankAccount(), actor.name()), actor.bankAccount(), actor.provisioned());
    }

    private Actor findActor(UUID id, boolean lock) {
        // Reservation and promotion exclude each other without blocking the foreign-key checks of payment history.
        return jdbc.sql(lock ? "SELECT id, display_name, bank_account, origin FROM merchants WHERE id=:id AND enabled FOR NO KEY UPDATE"
                : "SELECT id, display_name, bank_account, origin FROM merchants WHERE id=:id AND enabled")
                .param("id", id)
                .query((row, index) -> new Actor(row.getObject("id", UUID.class),
                        row.getString("display_name"), row.getString("bank_account"), "CONFIG".equals(row.getString("origin"))))
                .optional().orElseThrow(ApiProblem::missing);
    }

    private static String normalize(String login) {
        return login.strip().toLowerCase(Locale.ROOT);
    }
}
