package mx.aparta.identity;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

final class ResendAccountMailSender implements AccountMailSender {
    static final URI ENDPOINT = URI.create("https://api.resend.com/emails");
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final Pattern MESSAGE_ID = Pattern.compile("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}");
    private record Payload(String from, List<String> to, String subject, String text) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI endpoint;
    private final ObjectMapper json;
    private final Clock clock;
    private final String from;
    private final String apiKey;

    ResendAccountMailSender(URI endpoint, ObjectMapper json, Clock clock, String from, String apiKey) {
        this.endpoint = endpoint;
        this.json = json;
        this.clock = clock;
        this.from = from;
        this.apiKey = apiKey;
    }

    @Override
    public Result send(Message message) {
        var payload = new Payload(from, List.of(message.recipient()), message.subject(), message.text());
        var request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + apiKey)
                .header("Idempotency-Key", "aparta/" + message.id())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(payload))).build();
        var response = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
        try {
            return classify(response.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
        } catch (TimeoutException ignored) {
            response.cancel(true);
            return Result.RETRY;
        } catch (InterruptedException ignored) {
            response.cancel(true);
            Thread.currentThread().interrupt();
            return Result.RETRY;
        } catch (ExecutionException ignored) {
            return Result.RETRY;
        }
    }

    private Result classify(HttpResponse<byte[]> response) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return MESSAGE_ID.matcher(field(response.body(), "id")).matches() ? Result.ACCEPTED : Result.FAILED;
        }
        if (status == 408 || status == 429 || (status >= 500 && status < 600)
                || (status == 409 && "concurrent_idempotent_requests".equals(field(response.body(), "name")))) {
            Duration delay = response.headers().firstValue("Retry-After").map(this::retryAfter).orElse(Duration.ZERO);
            return new Result(Outcome.RETRY, delay);
        }
        return Result.FAILED;
    }

    private String field(byte[] body, String name) {
        try {
            return json.readTree(body).path(name).asText("");
        } catch (JacksonException ignored) {
            return "";
        }
    }

    private Duration retryAfter(String header) {
        try {
            return Duration.ofSeconds(Math.max(0, Long.parseLong(header)));
        } catch (NumberFormatException ignored) {
            try {
                Duration remaining = Duration.between(clock.instant(),
                        ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return remaining.isNegative() ? Duration.ZERO : remaining;
            } catch (DateTimeParseException badDate) {
                return Duration.ZERO;
            }
        }
    }
}
