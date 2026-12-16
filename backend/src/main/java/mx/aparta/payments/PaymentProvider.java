package mx.aparta.payments;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface PaymentProvider {
    record Create(UUID attempt, long amountCents, String bankAccount, String recipient, String returnUrl) {}
    sealed interface Created permits Qr, Checkout {
        String reference();
        String recipient();
        Instant payUntil();
        default String qr() { return null; }
        default String checkoutUrl() { return null; }
    }
    record Qr(String reference, String qr, String recipient, Instant payUntil) implements Created {}
    record Checkout(String reference, String checkoutUrl, String recipient, Instant payUntil) implements Created {}
    record Query(UUID attempt, String reference, String bankAccount, long amountCents, String returnUrl, String keyId) {}
    record Status(boolean clear, List<Notice> notices) {}
    record Notice(String source, String key, String providerRef, String transaction,
                  String bankAccount, Long cents, Instant paidAt, String bodyHash) {}

    Created create(Create request);

    Status query(Query request);

    final class Discrepancy extends RuntimeException {}
    final class Rejected extends RuntimeException {}
    final class Uncertain extends RuntimeException {}
}
