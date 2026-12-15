package mx.aparta.identity;

import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;

final class CaptureAccountMailSender implements AccountMailSender {
    private final JavaMailSenderImpl smtp = new JavaMailSenderImpl();
    private final String from;

    CaptureAccountMailSender(String from, String host, int port) {
        this.from = from;
        smtp.setHost(host);
        smtp.setPort(port);
        smtp.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "2000");
        smtp.getJavaMailProperties().setProperty("mail.smtp.timeout", "2000");
        smtp.getJavaMailProperties().setProperty("mail.smtp.writetimeout", "2000");
    }

    @Override
    public Result send(Message message) {
        var mail = new SimpleMailMessage();
        mail.setFrom(from);
        mail.setTo(message.recipient());
        mail.setSubject(message.subject());
        mail.setText(message.text());
        try {
            smtp.send(mail);
            return Result.ACCEPTED;
        } catch (MailException ignored) {
            return Result.RETRY;
        }
    }
}
