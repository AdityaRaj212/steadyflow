package dev.adityaraj.steadyflow.chaos.harness;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The system under test, on one Docker network (ADR 0019): PostgreSQL, the test receiver, one API container
 * and {@code n} worker containers, all from images built from this checkout. Workers are named
 * {@code worker-1} ... as their hostname, so their engine worker ids start with that name.
 *
 * <p>Faults go through the Docker client Testcontainers uses. A restarted container gets a new host port that
 * Testcontainers' {@code getMappedPort} doesn't see (the ADR 0019 spike), so every host-side address here is
 * read from {@code docker inspect} when it's used.
 */
public final class ChaosStack implements AutoCloseable {

    public static final String OPERATOR_KEY = "chaos-operator-" + UUID.randomUUID();
    private static final String DB = "steadyflow";
    private static final String DB_USER = "steadyflow";
    private static final String DB_PASSWORD = "chaos-" + UUID.randomUUID();
    private static final long MEMORY_BYTES = 768L * 1024 * 1024;
    private static final Duration APP_START = Duration.ofMinutes(2);
    /** Health and metrics are served here, not on the API port (ADR 0026). */
    private static final int MANAGEMENT_PORT = 8081;

    /**
     * Settings every app container gets. Short leases and retries keep a scenario to about a minute; they are
     * chaos-test values, not recommendations. Rate limits are raised so the workload itself is never limited.
     */
    public static Map<String, String> chaosDefaults() {
        Map<String, String> env = new HashMap<>();
        env.put("STEADYFLOW_ENGINE_LEASE_DURATION", "5s");
        env.put("STEADYFLOW_ENGINE_RETRY_BASE", "200ms");
        env.put("STEADYFLOW_ENGINE_RETRY_CAP", "2s");
        env.put("STEADYFLOW_ENGINE_RETRY_MAX_ATTEMPTS", "8");
        env.put("STEADYFLOW_WORKER_POLL_INTERVAL_MIN", "50ms");
        env.put("STEADYFLOW_WORKER_POLL_INTERVAL_MAX", "500ms");
        env.put("STEADYFLOW_RATELIMIT_INGEST_RATE", "10000");
        env.put("STEADYFLOW_RATELIMIT_INGEST_BURST", "10000");
        env.put("STEADYFLOW_RATELIMIT_MANAGEMENT_RATE", "10000");
        env.put("STEADYFLOW_RATELIMIT_MANAGEMENT_BURST", "10000");
        return env;
    }

    private final String scenario;
    private final Network network;
    private final PostgreSQLContainer postgres;
    private final GenericContainer<?> receiver;
    private final GenericContainer<?> api;
    private final List<GenericContainer<?>> workers = new ArrayList<>();
    private final DockerClient docker = DockerClientFactory.instance().client();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    /**
     * @param scenario    names the container logs written on close
     * @param workerCount worker containers to start
     * @param receiverHang how long the receiver's HANG mode waits before answering
     * @param settings    environment for every app container, usually {@link #chaosDefaults()} plus changes
     */
    public static ChaosStack start(String scenario, int workerCount, Duration receiverHang, Map<String, String> settings) {
        Images.build();
        ChaosStack stack = new ChaosStack(scenario, workerCount, receiverHang, settings);
        try {
            Startables.deepStart(stack.postgres, stack.receiver).join();
            stack.api.start();  // runs the migrations before any worker starts
            Startables.deepStart(stack.workers.toArray(new GenericContainer<?>[0])).join();
        } catch (RuntimeException e) {
            stack.close();
            throw e;
        }
        return stack;
    }

    private ChaosStack(String scenario, int workerCount, Duration receiverHang, Map<String, String> settings) {
        this.scenario = scenario;
        this.network = Network.newNetwork();
        this.postgres = new PostgreSQLContainer("postgres:18.7")
                .withDatabaseName(DB).withUsername(DB_USER).withPassword(DB_PASSWORD)
                .withNetwork(network).withNetworkAliases("postgres");
        this.receiver = new GenericContainer<>(Images.RECEIVER)
                .withNetwork(network).withNetworkAliases("receiver")
                .withEnv("RECEIVER_HANG_MS", Long.toString(receiverHang.toMillis()))
                .withExposedPorts(9000)
                .waitingFor(Wait.forHttp("/_control/health").forPort(9000));
        this.api = app("api", "api", settings);
        for (int i = 1; i <= workerCount; i++) {
            workers.add(app("worker-" + i, "worker", settings));
        }
    }

    private GenericContainer<?> app(String name, String roles, Map<String, String> settings) {
        Map<String, String> env = new HashMap<>(settings);
        env.put("STEADYFLOW_ROLES", roles);
        env.put("SPRING_DATASOURCE_URL", "jdbc:postgresql://postgres:5432/" + DB);
        env.put("SPRING_DATASOURCE_USERNAME", DB_USER);
        env.put("SPRING_DATASOURCE_PASSWORD", DB_PASSWORD);
        env.put("STEADYFLOW_OPERATOR_KEY_HASH", sha256Hex(OPERATOR_KEY));
        // The receiver has a private Docker address; exempt that one hostname, as Compose does (ADR 0018).
        env.put("STEADYFLOW_OUTBOUND_ALLOWLIST", "receiver");
        return new GenericContainer<>(Images.APP)
                .withNetwork(network).withNetworkAliases(name)
                .withEnv(env)
                .withExposedPorts(8080, MANAGEMENT_PORT)
                .withCreateContainerCmdModifier(cmd -> {
                    cmd.withHostName(name);
                    cmd.getHostConfig().withMemory(MEMORY_BYTES);
                })
                .waitingFor(Wait.forHttp("/actuator/health").forPort(MANAGEMENT_PORT).forStatusCode(200)
                        .withStartupTimeout(APP_START));
    }

    public List<GenericContainer<?>> workers() {
        return List.copyOf(workers);
    }

    public GenericContainer<?> worker(int number) {
        return workers.get(number - 1);
    }

    public GenericContainer<?> api() {
        return api;
    }

    public GenericContainer<?> postgres() {
        return postgres;
    }

    // ---- Faults ----

    /** SIGKILL: the process gets no chance to finish or give anything back (S-1). */
    public void kill(GenericContainer<?> container) {
        docker.killContainerCmd(container.getContainerId()).withSignal("SIGKILL").exec();
    }

    /** Freezes every process in the container (S-2); its leases run out while it can't heartbeat. */
    public void pause(GenericContainer<?> container) {
        docker.pauseContainerCmd(container.getContainerId()).exec();
    }

    public void unpause(GenericContainer<?> container) {
        docker.unpauseContainerCmd(container.getContainerId()).exec();
    }

    /** SIGTERM, then SIGKILL after {@code grace}: a normal shutdown. */
    public void stop(GenericContainer<?> container, Duration grace) {
        docker.stopContainerCmd(container.getContainerId()).withTimeout((int) grace.toSeconds()).exec();
    }

    /** Starts a stopped or killed container again, and waits until it is healthy if it is an app container. */
    public void restart(GenericContainer<?> container) {
        docker.startContainerCmd(container.getContainerId()).exec();
        if (container == postgres) {
            awaitDatabase();
        } else if (container == api || workers.contains(container)) {
            awaitHealthy(container);
        }
    }

    // ---- Container state ----

    /** Docker's view of a container: whether it runs, when its current process started, and how the last one ended. */
    public record State(boolean running, String startedAt, Long exitCode) {
    }

    public State state(GenericContainer<?> container) {
        var state = docker.inspectContainerCmd(container.getContainerId()).exec().getState();
        return new State(Boolean.TRUE.equals(state.getRunning()), state.getStartedAt(), state.getExitCodeLong());
    }

    /** Lines of the container's log, across restarts, that contain {@code text}. */
    public static long logLines(GenericContainer<?> container, String text) {
        return container.getLogs().lines().filter(line -> line.contains(text)).count();
    }

    // ---- Addresses from the host, read from docker inspect every time ----

    public URI apiBase() {
        return URI.create("http://" + api.getHost() + ":" + hostPort(api, 8080));
    }

    public URI receiverBase() {
        return URI.create("http://" + receiver.getHost() + ":" + hostPort(receiver, 9000));
    }

    /** A new connection to the database, for the invariant checker and scenario queries. */
    public Connection connect() throws SQLException {
        String url = "jdbc:postgresql://" + postgres.getHost() + ":" + hostPort(postgres, 5432) + "/" + DB;
        return DriverManager.getConnection(url, DB_USER, DB_PASSWORD);
    }

    /** The single number {@code sql} returns, from a new connection. */
    public long count(String sql) throws SQLException {
        try (Connection db = connect()) {
            return InvariantChecker.count(db, sql);
        }
    }

    /** Waits until {@code sql} returns at least {@code minimum}; fails the test after {@code timeout}. */
    public void awaitAtLeast(String sql, long minimum, Duration timeout) throws SQLException {
        Instant deadline = Instant.now().plus(timeout);
        long last;
        while ((last = count(sql)) < minimum) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("waited " + timeout + " for at least " + minimum + ", last saw " + last + ": " + sql.strip());
            }
            sleep(Duration.ofMillis(100));
        }
    }

    /**
     * The database's clock. Scenario timestamps are compared with {@code started_at} and {@code finished_at},
     * which the database writes, so they come from the same clock rather than this machine's.
     */
    public Instant dbNow() throws SQLException {
        try (Connection db = connect(); var query = db.prepareStatement("SELECT now()"); var rs = query.executeQuery()) {
            rs.next();
            return rs.getTimestamp(1).toInstant();
        }
    }

    private int hostPort(GenericContainer<?> container, int port) {
        Ports.Binding[] bindings = docker.inspectContainerCmd(container.getContainerId()).exec()
                .getNetworkSettings().getPorts().getBindings().get(ExposedPort.tcp(port));
        if (bindings == null || bindings.length == 0) {
            throw new IllegalStateException(name(container) + " has no host port for " + port + "; is it running?");
        }
        return Integer.parseInt(bindings[0].getHostPortSpec());
    }

    private void awaitHealthy(GenericContainer<?> container) {
        Instant deadline = Instant.now().plus(APP_START);
        while (true) {
            try {
                URI health = URI.create("http://" + container.getHost() + ":" + hostPort(container, MANAGEMENT_PORT)
                        + "/actuator/health");
                HttpResponse<Void> response = http.send(HttpRequest.newBuilder(health).timeout(Duration.ofSeconds(2)).build(),
                        HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (Exception e) {
                // Not up yet.
            }
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException(name(container) + " was not healthy within " + APP_START);
            }
            sleep(Duration.ofMillis(250));
        }
    }

    private void awaitDatabase() {
        Instant deadline = Instant.now().plus(APP_START);
        while (true) {
            try (Connection ignored = connect()) {
                return;
            } catch (SQLException | IllegalStateException e) {
                if (Instant.now().isAfter(deadline)) {
                    throw new IllegalStateException("PostgreSQL did not accept connections within " + APP_START, e);
                }
                sleep(Duration.ofMillis(250));
            }
        }
    }

    /** postgres, receiver, api or worker-N. */
    public String name(GenericContainer<?> container) {
        if (container == postgres) {
            return "postgres";
        }
        if (container == receiver) {
            return "receiver";
        }
        if (container == api) {
            return "api";
        }
        return "worker-" + (workers.indexOf(container) + 1);
    }

    public static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }

    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required on every Java platform", e);
        }
    }

    /** Writes every container's log next to the scenario report, then removes the containers and network. */
    @Override
    public void close() {
        List<GenericContainer<?>> all = new ArrayList<>(List.of(postgres, receiver, api));
        all.addAll(workers);
        for (GenericContainer<?> container : all) {
            if (container.getContainerId() != null) {
                try {
                    Reports.write(scenario + "-" + name(container) + ".log", container.getLogs());
                } catch (RuntimeException e) {
                    System.err.println("could not save the log of " + name(container) + ": " + e.getMessage());
                }
            }
        }
        for (GenericContainer<?> container : all) {
            container.stop();
        }
        network.close();
    }
}
