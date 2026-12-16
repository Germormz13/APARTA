package mx.aparta.provider;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import mx.aparta.shared.Secrets;

final class StandardSignature {
    private StandardSignature() {}

    static boolean valid(byte[] key, String id, String timestamp, String signatures, byte[] body, Instant now) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,128}") || timestamp == null
                || !timestamp.matches("[0-9]{1,12}") || signatures == null || signatures.length() > 1024) {
            return false;
        }
        long seconds = Long.parseLong(timestamp);
        if (Math.abs(now.getEpochSecond() - seconds) > 300) {
            return false;
        }
        byte[] prefix = Secrets.utf8(id + "." + timestamp + ".");
        byte[] message = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, message, 0, prefix.length);
        System.arraycopy(body, 0, message, prefix.length, body.length);
        byte[] expected = Secrets.hmac(key, message);
        for (String signature : signatures.split(" +")) {
            if (!signature.startsWith("v1,")) {
                continue;
            }
            try {
                if (MessageDigest.isEqual(expected, Base64.getDecoder().decode(signature.substring(3)))) {
                    return true;
                }
            } catch (IllegalArgumentException ignored) {
                // Ignore unsupported signatures and allow the next signature during rotation.
            }
        }
        return false;
    }
}
