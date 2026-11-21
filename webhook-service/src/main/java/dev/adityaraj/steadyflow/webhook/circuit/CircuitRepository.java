package dev.adityaraj.steadyflow.webhook.circuit;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.circuit.CircuitRules.Circuit;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * SQL for {@code webhook.endpoint_circuit}. Every read returns the database clock with the row, so all circuit
 * times come from one clock no matter how many workers there are.
 */
@Repository
public class CircuitRepository {

    /** A row, if there is one, and the database's {@code now()} when it was read. */
    public record Read(Optional<Circuit> circuit, Instant now) {
    }

    private static final String COLUMNS = "state, consecutive_failures, openings, open_until, probe_token";

    private final JdbcClient jdbc;

    public CircuitRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * A plain read, for deciding whether to call the endpoint. One statement even when there is no row,
     * which is the common case: healthy endpoints never get one.
     */
    public Read find(UUID endpointId) {
        return jdbc.sql("SELECT now() AS db_now, c.* FROM (SELECT 1) AS one LEFT JOIN (SELECT " + COLUMNS
                        + " FROM webhook.endpoint_circuit WHERE endpoint_id = :id) AS c ON true")
                .param("id", endpointId)
                .query((rs, n) -> new Read(rs.getString("state") == null ? Optional.empty() : Optional.of(circuit(rs)),
                        rs.getObject("db_now", OffsetDateTime.class).toInstant()))
                .single();
    }

    /**
     * Reads the row and locks it until the transaction ends, so concurrent outcomes for one endpoint are
     * applied one after another. Called from completion hooks, inside the engine's fenced transaction, only
     * once the row exists ({@link #insertIfMissing}); rows are never deleted.
     */
    public Read lock(UUID endpointId) {
        return jdbc.sql("SELECT now() AS db_now, " + COLUMNS
                        + " FROM webhook.endpoint_circuit WHERE endpoint_id = :id FOR UPDATE")
                .param("id", endpointId)
                .query((rs, n) -> new Read(Optional.of(circuit(rs)), rs.getObject("db_now", OffsetDateTime.class).toInstant()))
                .single();
    }

    /** Creates a CLOSED row if there is none, so a first failure has a row to lock. */
    public void insertIfMissing(UUID endpointId) {
        jdbc.sql("""
                INSERT INTO webhook.endpoint_circuit (endpoint_id, state) VALUES (:id, 'CLOSED')
                ON CONFLICT (endpoint_id) DO NOTHING
                """)
                .param("id", endpointId)
                .update();
    }

    /**
     * Claims the probe: only one caller's update can match, because it requires the open period (or the
     * previous probe's claim) to be over and moves {@code open_until} forward. Returns the new probe token,
     * or empty if another worker claimed it first.
     */
    public OptionalLong claimProbe(UUID endpointId, Duration probeLease) {
        return jdbc.sql("""
                UPDATE webhook.endpoint_circuit
                SET    state = 'HALF_OPEN', probe_token = probe_token + 1,
                       open_until = now() + make_interval(secs => :leaseSeconds), updated_at = now()
                WHERE  endpoint_id = :id AND state IN ('OPEN', 'HALF_OPEN') AND open_until <= now()
                RETURNING probe_token
                """)
                .param("id", endpointId)
                .param("leaseSeconds", probeLease.toNanos() / 1e9)
                .query(Long.class)
                .optional()
                .map(OptionalLong::of)
                .orElse(OptionalLong.empty());
    }

    public void save(UUID endpointId, Circuit circuit) {
        jdbc.sql("""
                UPDATE webhook.endpoint_circuit
                SET    state = :state, consecutive_failures = :failures, openings = :openings,
                       open_until = :openUntil, updated_at = now()
                WHERE  endpoint_id = :id
                """)
                .param("id", endpointId)
                .param("state", circuit.state().name())
                .param("failures", circuit.consecutiveFailures())
                .param("openings", circuit.openings())
                .param("openUntil", circuit.openUntil() == null ? null : circuit.openUntil().atOffset(ZoneOffset.UTC))
                .update();
    }

    private static Circuit circuit(ResultSet rs) throws SQLException {
        OffsetDateTime openUntil = rs.getObject("open_until", OffsetDateTime.class);
        return new Circuit(CircuitRules.State.valueOf(rs.getString("state")), rs.getInt("consecutive_failures"),
                rs.getInt("openings"), openUntil == null ? null : openUntil.toInstant(), rs.getLong("probe_token"));
    }
}
