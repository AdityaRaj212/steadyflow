package dev.adityaraj.steadyflow.chaos.harness;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import tools.jackson.databind.JsonNode;

/**
 * Tenants, endpoints at the test receiver, and the events posted to them. It remembers which events the API
 * accepted (202), because those are the ones the system has promised to deliver (INV-1).
 *
 * <p>One thread posts at a time: the test thread, or the thread of {@link #postInBackground}, which the test
 * closes before reading {@link #accepted()}. {@link #statuses()} may be read at any time.
 */
public final class Workload {

    record Tenant(String name, String apiKey, List<String> endpoints) {
    }

    private final Api api;
    private final Receiver receiver;
    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final List<Tenant> tenants = new ArrayList<>();
    private final Map<String, Integer> accepted = new LinkedHashMap<>();
    private final Map<Integer, Integer> statuses = new ConcurrentHashMap<>();
    private int rejected;
    private int sequence;

    /**
     * Creates {@code tenantCount} tenants, each with {@code endpointsPerTenant} endpoints subscribed to every
     * event type, and sets each endpoint's secret and {@code mode} at the receiver.
     */
    public static Workload create(ChaosStack stack, int tenantCount, int endpointsPerTenant, String mode) {
        Workload workload = new Workload(new Api(stack::apiBase), new Receiver(stack::receiverBase));
        for (int t = 1; t <= tenantCount; t++) {
            String name = "chaos-" + workload.run + "-t" + t;
            String key = workload.api.newTenant(name);
            List<String> endpoints = new ArrayList<>();
            for (int e = 1; e <= endpointsPerTenant; e++) {
                String endpoint = name + "-e" + e;
                JsonNode created = workload.api.createEndpoint(key, "http://receiver:9000/hooks/" + endpoint, List.of("*"));
                workload.receiver.setSecret(endpoint, created.get("secret").asString());
                workload.receiver.setMode(endpoint, mode);
                endpoints.add(endpoint);
            }
            workload.tenants.add(new Tenant(name, key, endpoints));
        }
        return workload;
    }

    private Workload(Api api, Receiver receiver) {
        this.api = api;
        this.receiver = receiver;
    }

    /** Posts {@code perTenant} events for each tenant, round-robin. Returns how many were accepted. */
    public int post(int perTenant) {
        int before = accepted.size();
        for (int i = 0; i < perTenant; i++) {
            for (Tenant tenant : tenants) {
                String key = "ev-" + run + "-" + (++sequence);
                Api.Reply reply = api.postEvent(tenant.apiKey(), key, "chaos.test", "{\"n\":" + sequence + "}");
                statuses.merge(reply.status(), 1, Integer::sum);
                if (reply.status() == 202) {
                    accepted.put(reply.json().get("event_id").asString(), tenant.endpoints().size());
                } else {
                    rejected++;
                }
            }
        }
        return accepted.size() - before;
    }

    /** A thread posting one event per tenant, then pausing, until closed. */
    public final class Background implements AutoCloseable {

        private final AtomicBoolean running = new AtomicBoolean(true);
        private final Thread thread;
        private volatile RuntimeException failure;

        private Background(Duration pause) {
            thread = Thread.ofPlatform().name("chaos-poster").start(() -> {
                try {
                    while (running.get()) {
                        post(1);
                        Thread.sleep(pause);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                    failure = e;
                }
            });
        }

        /**
         * Stops posting and waits for the request in progress, so {@link #accepted()} is complete afterwards.
         * Rethrows whatever stopped the thread early.
         */
        @Override
        public void close() throws InterruptedException {
            running.set(false);
            thread.join();
            if (failure != null) {
                throw new IllegalStateException("background posting failed", failure);
            }
        }
    }

    /** Starts posting from another thread, so the test can inject faults meanwhile. */
    public Background postInBackground(Duration pause) {
        return new Background(pause);
    }

    /** How many posts got each HTTP status, 0 meaning no response; a snapshot, safe to read while posting. */
    public SortedMap<Integer, Integer> statuses() {
        return new TreeMap<>(statuses);
    }

    /** The receiver names of this workload's endpoints; each endpoint's URL ends in {@code /hooks/<name>}. */
    public List<String> endpoints() {
        return tenants.stream().flatMap(t -> t.endpoints().stream()).toList();
    }

    /** Switches every endpoint of this workload to {@code mode} at the receiver: OK, FAIL or HANG. */
    public void setMode(String mode) {
        for (Tenant tenant : tenants) {
            tenant.endpoints().forEach(endpoint -> receiver.setMode(endpoint, mode));
        }
    }

    /** Accepted event ids, each with the number of deliveries it must have (one per subscribed endpoint). */
    public Map<String, Integer> accepted() {
        return Map.copyOf(accepted);
    }

    /** Events the API did not accept: an error or no response. Not promised, so not checked. */
    public int rejected() {
        return rejected;
    }

    public Receiver receiver() {
        return receiver;
    }
}
