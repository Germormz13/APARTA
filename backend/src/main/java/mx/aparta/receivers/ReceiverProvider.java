package mx.aparta.receivers;

import java.util.UUID;

public interface ReceiverProvider {
    enum Activation { ACTIVE, UNCERTAIN }
    record Proposal(String bankCode, String alias, String holder, String entity, String clabe) {}
    record Result(String reference, Activation activation, String verifiedPublicLabel) {}

    Result enroll(UUID request, Proposal proposal);
}
