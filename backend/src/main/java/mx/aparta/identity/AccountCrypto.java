package mx.aparta.identity;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import mx.aparta.shared.ApiProblem;
import mx.aparta.shared.Secrets;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public final class AccountCrypto {
    private static final Set<String> COMMON = Set.of(
            "123456789012345", "1234567890123456", "12345678901234567890", "qwertyuiopasdfghjkl",
            "passwordpassword", "password123456789", "adminadminadmin", "iloveyouiloveyou",
            "contraseñacontraseña", "contraseña123456", "apartaapartaaparta", "letmeinletmeinletmein",
            "aaaaaaaaaaaaaaa", "111111111111111", "qwertyqwertyqwerty", "correct horse battery staple");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private final AccountSettings settings;
    private final Argon2PasswordEncoder password = new Argon2PasswordEncoder(16, 32, 1, 19456, 2);
    private final String dummy;

    AccountCrypto(AccountSettings settings) {
        this.settings = settings;
        this.dummy = settings.accounts() ? password.encode(randomToken(24)) : null;
    }

    static String username(String value) {
        String normalized = value == null ? "" : value.strip();
        if (!normalized.matches("[a-zA-Z0-9._-]{3,32}")) {
            throw ApiProblem.invalid("Usa de 3 a 32 letras, números, puntos, guiones o guiones bajos.");
        }
        return normalized.toLowerCase(Locale.ROOT);
    }

    static String email(String value) {
        String normalized = value == null ? "" : value.strip();
        String atom = "[A-Za-z0-9!#$%&'*+/=?^_\\x60{|}~-]+";
        if (normalized.length() > 254 || normalized.indexOf('@') > 64
                || !normalized.matches(atom + "(?:\\." + atom + ")*@(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}")) {
            throw ApiProblem.invalid("Escribe un correo válido. Para probar el piloto usa un correo ficticio.");
        }
        return normalized.toLowerCase(Locale.ROOT);
    }

    public static String label(String value, int max, String error) {
        String normalized = value == null ? "" : Normalizer.normalize(value.strip(), Normalizer.Form.NFC);
        if (normalized.isBlank() || normalized.length() > max || normalized.codePoints().anyMatch(
                cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT
                        || Character.getType(cp) == Character.SURROGATE)) {
            throw ApiProblem.invalid(error);
        }
        return normalized;
    }

    String hashPassword(String value, String login) {
        String normalized = normalizePassword(value);
        if (normalized == null || normalized.isBlank() || COMMON.contains(normalized.toLowerCase(Locale.ROOT))
                || normalized.equalsIgnoreCase(login) || normalized.codePoints().distinct().count() < 2) {
            throw ApiProblem.invalid("Elige una contraseña de 15 a 128 caracteres que no sea común ni igual al usuario.");
        }
        return password.encode(normalized);
    }

    boolean matches(String value, String hash) {
        String normalized = normalizePassword(value);
        return normalized != null && password.matches(normalized, hash == null ? dummy : hash) && hash != null;
    }

    private static String normalizePassword(String value) {
        if (value == null || value.length() > 256) {
            return null;
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFC);
        int length = normalized.codePointCount(0, normalized.length());
        return length >= 15 && length <= 128 && normalized.codePoints().noneMatch(
                cp -> Character.getType(cp) == Character.SURROGATE) ? normalized : null;
    }

    public String digest(String scope, String value) {
        return HexFormat.of().formatHex(Secrets.hmac(key(scope), Secrets.utf8(value)));
    }

    public boolean matchesDigest(String digest, String candidate) {
        return digest != null && candidate != null
                && MessageDigest.isEqual(Secrets.utf8(digest), Secrets.utf8(candidate));
    }

    String protect(UUID id, String purpose, String value) {
        byte[] nonce = random(12);
        byte[] encrypted = transform(Cipher.ENCRYPT_MODE, id, purpose, nonce, Secrets.utf8(value));
        return BASE64.encodeToString(ByteBuffer.allocate(nonce.length + encrypted.length)
                .put(nonce).put(encrypted).array());
    }

    String reveal(UUID id, String purpose, String value) {
        ByteBuffer source = ByteBuffer.wrap(Base64.getUrlDecoder().decode(value));
        byte[] nonce = new byte[12];
        source.get(nonce);
        byte[] encrypted = new byte[source.remaining()];
        source.get(encrypted);
        return new String(transform(Cipher.DECRYPT_MODE, id, purpose, nonce, encrypted), StandardCharsets.UTF_8);
    }

    private byte[] transform(int mode, UUID id, String purpose, byte[] nonce, byte[] input) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key("cipher:" + purpose), "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(Secrets.utf8(id + ":" + purpose));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("No fue posible proteger o validar el dato de cuenta.", failure);
        }
    }

    private byte[] key(String scope) {
        settings.requireAccounts();
        return Secrets.hmac(settings.secret(), Secrets.utf8("aparta/accounts/v1/" + scope));
    }

    static String randomToken(int bytes) {
        return BASE64.encodeToString(random(bytes));
    }

    static String code() {
        return String.format(Locale.ROOT, "%08d", RANDOM.nextInt(100_000_000));
    }

    private static byte[] random(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }
}
