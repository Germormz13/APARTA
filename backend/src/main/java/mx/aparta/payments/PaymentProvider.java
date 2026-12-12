package mx.aparta.payments;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface PaymentProvider {
    record Create(UUID attempt, long amountCents, String bankAccount, String recipient) {}
    record Created(String reference, String qr, String recipient, Instant payUntil) {}
    record Query(String reference, String bankAccount) {}
    record Status(boolean clear, List<Notice> notices) {}
    record Notice(String source, String key, String providerRef, String transaction,
                  String bankAccount, Long cents, Instant paidAt, String bodyHash) {}

    Created create(Create request);

    Status query(Query request);

    final class Rejected extends RuntimeException {}
    final class Uncertain extends RuntimeException {}
}
