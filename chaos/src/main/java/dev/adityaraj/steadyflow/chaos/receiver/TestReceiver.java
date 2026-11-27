package dev.adityaraj.steadyflow.chaos.receiver;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A webhook receiver for tests and the local stack (design.md section 6.6). It behaves like a careful
 * real receiver: it verifies Standard Webhooks signatures with its own code (not steadyflow's signer),
 * rejects timestamps outside the tolerance, and applies each {@code webhook-id} once per endpoint.
 * It records every request so tests and the chaos invariant checker can count deliveries and duplicates.
 *
 * <p>Webhooks go to {@code POST /hooks/<name>}. The control API, for scripts and containers:
 * <ul>
 *   <li>{@code PUT /_control/endpoints/<name>/secret} with the {@code whsec_...} secret as the body</li>
 *   <li>{@code PUT /_control/endpoints/<name>/mode} with {@code ok}, {@code fail} or {@code hang}</li>
 *   <li>{@code GET /_control/records}: every request received, as JSON</li>
 * </ul>
 *
 * <p>Uses only the JDK, so it needs no dependencies and runs from a plain JRE image.
 */
public final class TestReceiver implements AutoCloseable {

    public enum Mode { OK, FAIL, HANG }

    /** One request as received. {@code duplicate}: a verified request whose id was already applied. */
    public record Received(String endpoint, String webhookId, long timestamp, boolean verified, boolean duplicate,
                           int status, Instant receivedAt, int bodyBytes) {
    }

    private static final String HOOKS = "/hooks/";
    private static final String CONTROL = "/_control/";

    private final HttpServer server;
    private final ExecutorService executor;
    private final Clock clock;
    private final Duration tolerance;
    private final Duration hangFor;
    private final Map<String, byte[]> secrets = new ConcurrentHashMap<>();
    private final Map<String, Mode> modes = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> applied = new ConcurrentHashMap<>();
    // Appends are O(1) and lock-free; iteration is in arrival order. A CopyOnWriteArrayList copies the whole
    // array on every append, which is quadratic over a load run's hundreds of thousands of requests.
    private final Queue<Received> received = new ConcurrentLinkedQueue<>();

    private TestReceiver(HttpServer server, ExecutorService executor, Clock clock, Duration tolerance, Duration hangFor) {
        this.server = server;
        this.executor = executor;
        this.clock = clock;
        this.tolerance = tolerance;
        this.hangFor = hangFor;
    }

    /**
     * @param port      0 picks a free port
     * @param tolerance how far {@code webhook-timestamp} may be from the receiver's clock (we document 5 minutes)
     * @param hangFor   how long {@link Mode#HANG} waits before answering
     */
    public static TestReceiver start(int port, Clock clock, Duration tolerance, Duration hangFor) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
            // A virtual thread per request, so hanging endpoints don't block the others.
            ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
            TestReceiver receiver = new TestReceiver(server, executor, clock, tolerance, hangFor);
            server.setExecutor(executor);
            server.createContext("/", receiver::handle);
            server.start();
            return receiver;
        } catch (IOException e) {
            throw new IllegalStateException("cannot start the test receiver on port " + port, e);
        }
    }

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("RECEIVER_PORT", "9000"));
        // How long HANG mode waits before answering. Chaos tests use about a second, to have requests in flight.
        long hangMillis = Long.parseLong(System.getenv().getOrDefault("RECEIVER_HANG_MS", "120000"));
        TestReceiver receiver = start(port, Clock.systemUTC(), Duration.ofMinutes(5), Duration.ofMillis(hangMillis));
        Runtime.getRuntime().addShutdownHook(new Thread(receiver::close));
        System.out.println("test receiver listening on port " + receiver.port());
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public String url(String endpoint) {
        return "http://localhost:" + port() + HOOKS + endpoint;
    }

    public void setSecret(String endpoint, String whsecSecret) {
        String encoded = whsecSecret.strip();
        if (encoded.startsWith("whsec_")) {
            encoded = encoded.substring("whsec_".length());
        }
        secrets.put(endpoint, Base64.getDecoder().decode(encoded));
    }

    public void setMode(String endpoint, Mode mode) {
        modes.put(endpoint, mode);
    }

    public List<Received> received(String endpoint) {
        return received.stream().filter(r -> r.endpoint().equals(endpoint)).toList();
    }

    public List<Received> received() {
        return List.copyOf(received);
    }

    /** The ids this endpoint has applied (answered 2xx to), each once, in order. */
    public List<String> applied(String endpoint) {
        return received(endpoint).stream().filter(r -> r.status() == 200 && !r.duplicate())
                .map(Received::webhookId).toList();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.startsWith(HOOKS) && "POST".equals(exchange.getRequestMethod())) {
                receive(exchange, path.substring(HOOKS.length()));
            } else if (path.startsWith(CONTROL)) {
                control(exchange, path.substring(CONTROL.length()));
            } else {
                respond(exchange, 404, "not found");
            }
        } catch (RuntimeException e) {
            // Log and answer, so a bug here shows up as a 500 in the sender's delivery log.
            System.err.println("test receiver error: " + e);
            respond(exchange, 500, "receiver error");
        }
    }

    private void receive(HttpExchange exchange, String endpoint) throws IOException {
        byte[] body;
        try (InputStream in = exchange.getRequestBody()) {
            body = in.readAllBytes();
        }
        String id = exchange.getRequestHeaders().getFirst("webhook-id");
        String timestampText = exchange.getRequestHeaders().getFirst("webhook-timestamp");
        String signatures = exchange.getRequestHeaders().getFirst("webhook-signature");
        long timestamp = parseLong(timestampText);
        boolean verified = verify(endpoint, id, timestampText, timestamp, signatures, body);

        int status;
        boolean duplicate = false;
        if (!verified) {
            status = 401;
        } else {
            Mode mode = modes.getOrDefault(endpoint, Mode.OK);
            if (mode == Mode.HANG) {
                sleep(hangFor);
            }
            if (mode == Mode.FAIL) {
                status = 500;
            } else {
                // Apply-once: the first verified, successful request for an id applies it; later ones are duplicates.
                duplicate = !applied.computeIfAbsent(endpoint, e -> ConcurrentHashMap.newKeySet()).add(id);
                status = 200;
            }
        }
        received.add(new Received(endpoint, id, timestamp, verified, duplicate, status, clock.instant(), body.length));
        respond(exchange, status, status == 200 ? "ok" : status == 401 ? "signature rejected" : "failing on purpose");
    }

    private boolean verify(String endpoint, String id, String timestampText, long timestamp, String signatures,
                           byte[] body) {
        byte[] key = secrets.get(endpoint);
        if (key == null || id == null || timestampText == null || signatures == null || timestamp < 0) {
            return false;
        }
        long now = clock.instant().getEpochSecond();
        if (Math.abs(now - timestamp) > tolerance.toSeconds()) {
            return false;
        }
        byte[] expected = hmac(key, (id + "." + timestampText + ".").getBytes(StandardCharsets.UTF_8), body);
        for (String entry : signatures.split(" ")) {
            if (!entry.startsWith("v1,")) {
                continue;
            }
            byte[] presented;
            try {
                presented = Base64.getDecoder().decode(entry.substring(3));
            } catch (IllegalArgumentException e) {
                continue;
            }
            // Constant time, as the spec asks of receivers.
            if (MessageDigest.isEqual(expected, presented)) {
                return true;
            }
        }
        return false;
    }

    private void control(HttpExchange exchange, String path) throws IOException {
        String method = exchange.getRequestMethod();
        String[] parts = path.split("/");
        if ("GET".equals(method) && path.equals("records")) {
            respondJson(exchange, recordsJson());
        } else if ("GET".equals(method) && path.equals("health")) {
            respond(exchange, 200, "ok");
        } else if ("PUT".equals(method) && parts.length == 3 && parts[0].equals("endpoints")) {
            String value;
            try (InputStream in = exchange.getRequestBody()) {
                value = new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
            }
            switch (parts[2]) {
                case "secret" -> setSecret(parts[1], value);
                case "mode" -> setMode(parts[1], Mode.valueOf(value.toUpperCase(Locale.ROOT)));
                default -> {
                    respond(exchange, 404, "unknown setting");
                    return;
                }
            }
            exchange.sendResponseHeaders(204, -1);
        } else {
            respond(exchange, 404, "not found");
        }
    }

    private String recordsJson() {
        List<String> rows = new ArrayList<>();
        for (Received r : received) {
            rows.add("{\"endpoint\":" + quote(r.endpoint())
                    + ",\"webhook_id\":" + quote(r.webhookId())
                    + ",\"timestamp\":" + r.timestamp()
                    + ",\"verified\":" + r.verified()
                    + ",\"duplicate\":" + r.duplicate()
                    + ",\"status\":" + r.status()
                    + ",\"received_at\":" + quote(r.receivedAt().toString())
                    + ",\"body_bytes\":" + r.bodyBytes() + "}");
        }
        return "[" + String.join(",", rows) + "]";
    }

    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static byte[] hmac(byte[] key, byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(prefix);
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("cannot compute HmacSHA256", e);
        }
    }

    private static long parseLong(String text) {
        try {
            return text == null ? -1 : Long.parseLong(text);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("content-type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void respondJson(HttpExchange exchange, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
