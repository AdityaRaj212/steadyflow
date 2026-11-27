package dev.adityaraj.steadyflow.chaos.receiver;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TestReceiverTest {

    // Standard Webhooks reference vector (libraries/python/tests/test_webhooks.py), checked with openssl.
    private static final String SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";
    private static final String ID = "msg_p5jXN8AQM9LWM0D4loKWxJek";
    private static final long TIMESTAMP = 1614265330L;
    private static final String PAYLOAD = "{\"test\": 2432232314}";
    private static final String SIGNATURE = "v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=";

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private TestReceiver receiver;

    @BeforeEach
    void start() {
        receiver = TestReceiver.start(0, Clock.fixed(Instant.ofEpochSecond(TIMESTAMP + 60), ZoneOffset.UTC),
                Duration.ofMinutes(5), Duration.ofSeconds(30));
        receiver.setSecret("a", SECRET);
    }

    @AfterEach
    void stop() {
        receiver.close();
    }

    @Test
    void acceptsAValidSignatureAndRecordsIt() throws Exception {
        assertThat(send("a", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(200);
        assertThat(receiver.received("a")).singleElement().satisfies(r -> {
            assertThat(r.verified()).isTrue();
            assertThat(r.duplicate()).isFalse();
            assertThat(r.webhookId()).isEqualTo(ID);
            assertThat(r.status()).isEqualTo(200);
        });
    }

    @Test
    void acceptsWhenAnyOfSeveralSignaturesIsValid() throws Exception {
        String header = "v1,bm90LWEtc2lnbmF0dXJl " + SIGNATURE + " v2,ignored";
        assertThat(send("a", ID, TIMESTAMP, header).statusCode()).isEqualTo(200);
    }

    @Test
    void rejectsABadSignature() throws Exception {
        assertThat(send("a", ID, TIMESTAMP, "v1,bm90LWEtc2lnbmF0dXJl").statusCode()).isEqualTo(401);
        assertThat(receiver.received("a")).singleElement().satisfies(r -> assertThat(r.verified()).isFalse());
    }

    @Test
    void rejectsAValidSignatureWithATimestampOutsideTheTolerance() throws Exception {
        try (TestReceiver late = TestReceiver.start(0, Clock.fixed(Instant.ofEpochSecond(TIMESTAMP + 301), ZoneOffset.UTC),
                Duration.ofMinutes(5), Duration.ofSeconds(30))) {
            late.setSecret("a", SECRET);
            assertThat(send(late, "a", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(401);
        }
    }

    @Test
    void rejectsAnEndpointWithNoSecretConfigured() throws Exception {
        assertThat(send("unknown", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(401);
    }

    @Test
    void marksARepeatedWebhookIdAsADuplicateButStillAcknowledgesIt() throws Exception {
        send("a", ID, TIMESTAMP, SIGNATURE);
        assertThat(send("a", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(200);
        assertThat(receiver.received("a")).extracting(TestReceiver.Received::duplicate).containsExactly(false, true);
        assertThat(receiver.applied("a")).containsExactly(ID);
    }

    @Test
    void aFailedResponseIsNotAppliedSoTheRetryIsNotADuplicate() throws Exception {
        receiver.setMode("a", TestReceiver.Mode.FAIL);
        assertThat(send("a", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(500);
        receiver.setMode("a", TestReceiver.Mode.OK);
        assertThat(send("a", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(200);
        assertThat(receiver.received("a")).extracting(TestReceiver.Received::duplicate).containsExactly(false, false);
        assertThat(receiver.applied("a")).containsExactly(ID);
    }

    @Test
    void controlApiConfiguresEndpointsAndListsRecords() throws Exception {
        HttpResponse<String> put = HTTP.send(HttpRequest.newBuilder(control("/endpoints/b/secret"))
                .PUT(HttpRequest.BodyPublishers.ofString(SECRET)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(put.statusCode()).isEqualTo(204);
        assertThat(send("b", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(200);

        HttpResponse<String> mode = HTTP.send(HttpRequest.newBuilder(control("/endpoints/b/mode"))
                .PUT(HttpRequest.BodyPublishers.ofString("fail")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(mode.statusCode()).isEqualTo(204);
        assertThat(send("b", ID, TIMESTAMP, SIGNATURE).statusCode()).isEqualTo(500);

        String records = HTTP.send(HttpRequest.newBuilder(control("/records")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
        assertThat(records).contains("\"endpoint\":\"b\"").contains("\"webhook_id\":\"" + ID + "\"")
                .contains("\"verified\":true");
    }

    @Test
    void recordsEveryConcurrentRequestAndAppliesTheIdOnce() throws Exception {
        int requests = 200;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> sent = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < requests; i++) {
                sent.add(pool.submit(() -> {
                    go.await();
                    return send("a", ID, TIMESTAMP, SIGNATURE);
                }));
            }
            go.countDown();
            for (Future<HttpResponse<String>> response : sent) {
                assertThat(response.get().statusCode()).isEqualTo(200);
            }
        }
        assertThat(receiver.received("a")).hasSize(requests);
        assertThat(receiver.applied("a")).containsExactly(ID);
    }

    private URI control(String path) {
        return URI.create("http://localhost:" + receiver.port() + "/_control" + path);
    }

    private HttpResponse<String> send(String endpoint, String id, long timestamp, String signature) throws Exception {
        return send(receiver, endpoint, id, timestamp, signature);
    }

    private static HttpResponse<String> send(TestReceiver target, String endpoint, String id, long timestamp,
                                             String signature) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(target.url(endpoint)))
                .header("webhook-id", id)
                .header("webhook-timestamp", Long.toString(timestamp))
                .header("webhook-signature", signature)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(PAYLOAD))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
