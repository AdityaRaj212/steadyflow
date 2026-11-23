package dev.adityaraj.steadyflow.chaos.harness;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The steadyflow HTTP API as the chaos workload uses it. The base address is looked up on every call. */
public final class Api {

    /** A response. {@code status} is 0 when no response arrived (connection refused, timeout). */
    public record Reply(int status, JsonNode json, String body) {
    }

    static final JsonMapper JSON = JsonMapper.builder().build();

    private final Supplier<URI> base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public Api(Supplier<URI> base) {
        this.base = base;
    }

    public Reply send(String method, String path, String bearer, Map<String, String> headers, Object body) {
        URI target;
        try {
            target = base.get().resolve(path);
        } catch (IllegalStateException e) {
            // The API container is stopped, so it has no host port: to a client, that is no response.
            return new Reply(0, null, e.getMessage());
        }
        try {
            String text = body == null ? null : body instanceof String s ? s : JSON.writeValueAsString(body);
            HttpRequest.Builder request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(10))
                    .method(method, text == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(text));
            if (bearer != null) {
                request.header("Authorization", "Bearer " + bearer);
            }
            if (text != null) {
                request.header("Content-Type", "application/json");
            }
            headers.forEach(request::header);
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode json = response.body().isEmpty() ? null : JSON.readTree(response.body());
            return new Reply(response.statusCode(), json, response.body());
        } catch (IOException e) {
            return new Reply(0, null, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    /** Creates a tenant with the operator key and returns its API key. */
    public String newTenant(String name) {
        Reply reply = send("POST", "/admin/v1/tenants", ChaosStack.OPERATOR_KEY, Map.of(), Map.of("name", name));
        return require(reply, 201, "create tenant " + name).json().get("api_key").asString();
    }

    /** Creates an endpoint and returns the response: its {@code id} and its {@code secret}, shown once. */
    public JsonNode createEndpoint(String apiKey, String url, List<String> eventTypes) {
        Reply reply = send("POST", "/v1/endpoints", apiKey, Map.of(), Map.of("url", url, "event_types", eventTypes));
        return require(reply, 201, "create endpoint " + url).json();
    }

    /** Posts an event. A 202 means it was committed; anything else means it was not accepted. */
    public Reply postEvent(String apiKey, String idempotencyKey, String eventType, String body) {
        return send("POST", "/v1/events", apiKey, Map.of("Idempotency-Key", idempotencyKey, "Event-Type", eventType), body);
    }

    static Reply require(Reply reply, int status, String what) {
        if (reply.status() != status) {
            throw new IllegalStateException(what + ": expected " + status + ", got " + reply.status() + " " + reply.body());
        }
        return reply;
    }
}
