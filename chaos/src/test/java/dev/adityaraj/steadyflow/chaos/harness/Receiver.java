package dev.adityaraj.steadyflow.chaos.harness;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

import tools.jackson.databind.JsonNode;

/** The test receiver container's control API (design.md section 6.6). */
public final class Receiver {

    /** One request the receiver got. {@code duplicate}: a verified 200 for an id it had already applied. */
    public record Request(String endpoint, String webhookId, boolean verified, boolean duplicate, int status) {
    }

    private final Supplier<URI> base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public Receiver(Supplier<URI> base) {
        this.base = base;
    }

    public void setSecret(String endpoint, String whsecSecret) {
        put("/_control/endpoints/" + endpoint + "/secret", whsecSecret);
    }

    /** OK, FAIL (500) or HANG (answers 200 after the stack's configured delay). */
    public void setMode(String endpoint, String mode) {
        put("/_control/endpoints/" + endpoint + "/mode", mode);
    }

    public List<Request> requests() {
        JsonNode records = Api.JSON.readTree(call(HttpRequest.newBuilder(base.get().resolve("/_control/records")).GET()));
        return records.valueStream().map(r -> new Request(r.get("endpoint").asString(), r.get("webhook_id").asString(),
                r.get("verified").asBoolean(), r.get("duplicate").asBoolean(), r.get("status").asInt())).toList();
    }

    private void put(String path, String value) {
        call(HttpRequest.newBuilder(base.get().resolve(path)).PUT(HttpRequest.BodyPublishers.ofString(value)));
    }

    private String call(HttpRequest.Builder request) {
        try {
            HttpResponse<String> response = http.send(request.timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("receiver control call failed: " + response.statusCode() + " " + response.body());
            }
            return response.body();
        } catch (IOException e) {
            throw new IllegalStateException("receiver control call failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
