package mx.aparta;

import java.io.Console;
import java.time.Clock;
import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ApartaApplication {
    public static void main(String[] args) {
        if (args.length == 1 && "hash-password".equals(args[0])) {
            Console console = System.console();
            if (console == null) {
                throw new IllegalStateException("Ejecuta hash-password en una terminal interactiva");
            }
            char[] password = console.readPassword("Contraseña (14 a 72 bytes UTF-8): ");
            try {
                if (password == null) {
                    return;
                }
                String value = new String(password);
                if (value.isBlank() || value.length() < 14
                        || value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
                    throw new IllegalArgumentException("Longitud de contraseña inválida");
                }
                console.printf("%s%n", new BCryptPasswordEncoder(12).encode(value));
            } finally {
                if (password != null) {
                    Arrays.fill(password, '\0');
                }
            }
            return;
        }
        SpringApplication.run(ApartaApplication.class, args);
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
