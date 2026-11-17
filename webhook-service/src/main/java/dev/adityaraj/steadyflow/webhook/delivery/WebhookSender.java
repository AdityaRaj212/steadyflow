package dev.adityaraj.steadyflow.webhook.delivery;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The outbound HTTP call, and nothing else: no database access, so it can never run inside a transaction.
 * Uses one shared JDK {@link HttpClient} (ADR 0015), which never follows redirects unless told to.
 */
public class WebhookSender {

    /** What came back. {@code snippet} is at most {@code maxResponseBytes} of the body, decoded leniently. */
    public record Response(int status, String snippet) {
        public boolean isSuccess() {
            return status >= 200 && status < 300;
        }
    }

    private final HttpClient client;
    private final DeliveryHttpProperties settings;

    public WebhookSender(HttpClient client, DeliveryHttpProperties settings) {
        this.client = client;
        this.settings = settings;
    }

    public Response post(URI url, Map<String, String> headers, byte[] body) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(url)
                // Without a request timeout the JDK client waits forever, so it is always set.
                .timeout(settings.requestTimeout())
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(request::header);
        HttpResponse<InputStream> response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        byte[] head;
        // Read only the first bytes of the body: a receiver must not be able to make us buffer megabytes.
        try (InputStream in = response.body()) {
            head = in.readNBytes(settings.maxResponseBytes());
        }
        return new Response(response.statusCode(), snippet(head));
    }

    static String snippet(byte[] head) {
        // PostgreSQL text can't hold NUL characters, and receivers can send anything.
        return new String(head, StandardCharsets.UTF_8).replace('\u0000', '�');
    }
}
