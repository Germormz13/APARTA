package mx.aparta.provider;

import java.math.BigInteger;
import java.util.UUID;
import mx.aparta.receivers.ReceiverProvider;
import org.springframework.stereotype.Component;

@Component
class SyntheticReceiverProvider implements ReceiverProvider {
    private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

    @Override
    public Result enroll(UUID request, Proposal proposal) {
        if (proposal.clabe().startsWith("0003")) {
            return new Result(null, Activation.UNCERTAIN, null);
        }
        return new Result(reference(request), Activation.ACTIVE, "Titular sintético");
    }

    private static String reference(UUID request) {
        var number = new BigInteger(request.toString().replace("-", ""), 16);
        char[] digits = new char[26];
        for (int i = digits.length - 1; i >= 0; i--) {
            digits[i] = ALPHABET.charAt(number.intValue() & 31);
            number = number.shiftRight(5);
        }
        return new String(digits);
    }
}
