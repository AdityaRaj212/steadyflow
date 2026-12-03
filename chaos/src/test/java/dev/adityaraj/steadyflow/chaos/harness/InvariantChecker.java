package dev.adityaraj.steadyflow.chaos.harness;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks the invariants of requirements section 4 after a scenario, against the database and the test
 * receiver's records. It first waits for the system to go quiet: no queued tasks, no open workflow or delivery.
 *
 * <p>This reads the engine's and the webhook service's tables side by side. That is fine for a test: the rule
 * that the engine doesn't know about webhooks applies to production code.
 */
public final class InvariantChecker {

    /** One invariant's outcome. */
    public record Result(String id, String description, boolean passed, String detail) {
    }

    /** All results for one scenario, plus the facts the scenario adds itself. */
    public record Report(String scenario, List<Result> results, List<String> notes, long duplicates, Duration settledIn) {
        public boolean passed() {
            return results.stream().allMatch(Result::passed);
        }

        public String render() {
            StringBuilder text = new StringBuilder("Chaos scenario: " + scenario + "\n");
            for (Result r : results) {
                text.append(String.format("  %-6s %-4s %s: %s%n", r.id(), r.passed() ? "PASS" : "FAIL", r.description(), r.detail()));
            }
            for (String note : notes) {
                text.append("  note: ").append(note).append('\n');
            }
            text.append("  duplicates at the receiver: ").append(duplicates).append('\n');
            text.append("  settled in: ").append(settledIn.toMillis() / 1000.0).append(" s\n");
            text.append("  result: ").append(passed() ? "PASS" : "FAIL").append('\n');
            return text.toString();
        }
    }

    private final ChaosStack stack;
    private final Receiver receiver;

    public InvariantChecker(ChaosStack stack, Receiver receiver) {
        this.stack = stack;
        this.receiver = receiver;
    }

    /**
     * @param accepted event ids the API accepted (202), each with the deliveries it must have
     * @param settle   how long to wait for the system to go quiet before checking anyway
     * @param notes    scenario facts to print with the report, such as how much work a killed worker held
     */
    public Report check(String scenario, Map<String, Integer> accepted, Duration settle, List<String> notes)
            throws SQLException {
        Duration settledIn = awaitQuiet(settle);
        List<Receiver.Request> requests = receiver.requests();
        List<Result> results = new ArrayList<>();
        long duplicates;
        try (Connection db = stack.connect()) {
            results.add(terminal(db, accepted));
            results.add(recordedOnce(db));
            results.add(logged(db, requests));
            duplicates = requests.stream().filter(Receiver.Request::duplicate).count();
            results.add(duplicatesReported(requests, duplicates));
            results.add(new Result("INV-5", "compensations run only for completed steps, in reverse", true,
                    "not applicable: the delivery workflow has no compensation"));
            results.add(signed(requests));
        }
        Report report = new Report(scenario, results, notes, duplicates, settledIn);
        Reports.write(scenario + ".txt", report.render());
        System.out.println(report.render());
        return report;
    }

    /** Waits until nothing is queued or open, or {@code settle} has passed. Returns how long it took. */
    private Duration awaitQuiet(Duration settle) throws SQLException {
        Instant start = Instant.now();
        Instant deadline = start.plus(settle);
        while (true) {
            try (Connection db = stack.connect()) {
                if (count(db, """
                        SELECT (SELECT count(*) FROM engine.task)
                             + (SELECT count(*) FROM engine.workflow_run WHERE status NOT IN ('COMPLETED', 'DEAD_LETTERED', 'COMPENSATED'))
                             + (SELECT count(*) FROM webhook.delivery WHERE status NOT IN ('DELIVERED', 'DEAD_LETTERED'))
                        """) == 0) {
                    return Duration.between(start, Instant.now());
                }
            }
            if (Instant.now().isAfter(deadline)) {
                return Duration.between(start, Instant.now());
            }
            ChaosStack.sleep(Duration.ofMillis(500));
        }
    }

    /** INV-1: every accepted event exists with all its deliveries, and nothing is left open or queued. */
    private Result terminal(Connection db, Map<String, Integer> accepted) throws SQLException {
        Map<String, Long> deliveriesPerEvent = new HashMap<>();
        long delivered = 0;
        long deadLettered = 0;
        try (PreparedStatement query = db.prepareStatement("""
                SELECT e.id::text, count(d.id),
                       count(*) FILTER (WHERE d.status = 'DELIVERED'), count(*) FILTER (WHERE d.status = 'DEAD_LETTERED')
                FROM   webhook.event e LEFT JOIN webhook.delivery d ON d.event_id = e.id
                WHERE  e.id = ANY (?)
                GROUP BY e.id
                """)) {
            query.setArray(1, uuids(db, accepted.keySet()));
            try (ResultSet rs = query.executeQuery()) {
                while (rs.next()) {
                    deliveriesPerEvent.put(rs.getString(1), rs.getLong(2));
                    delivered += rs.getLong(3);
                    deadLettered += rs.getLong(4);
                }
            }
        }
        long missingEvents = accepted.keySet().stream().filter(id -> !deliveriesPerEvent.containsKey(id)).count();
        long missingDeliveries = accepted.entrySet().stream()
                .filter(e -> deliveriesPerEvent.containsKey(e.getKey()) && deliveriesPerEvent.get(e.getKey()) != e.getValue().longValue())
                .count();
        long openWorkflows = count(db, "SELECT count(*) FROM engine.workflow_run WHERE status NOT IN ('COMPLETED', 'DEAD_LETTERED', 'COMPENSATED')");
        long openDeliveries = count(db, "SELECT count(*) FROM webhook.delivery WHERE status NOT IN ('DELIVERED', 'DEAD_LETTERED')");
        long queued = count(db, "SELECT count(*) FROM engine.task");
        boolean passed = missingEvents == 0 && missingDeliveries == 0 && openWorkflows == 0 && openDeliveries == 0 && queued == 0;
        return new Result("INV-1", "every accepted event's deliveries reach a terminal state", passed,
                accepted.size() + " accepted events, " + (delivered + deadLettered) + " deliveries (" + delivered
                        + " delivered, " + deadLettered + " dead-lettered); missing events " + missingEvents
                        + ", events with missing deliveries " + missingDeliveries + ", open workflows " + openWorkflows
                        + ", open deliveries " + openDeliveries + ", queued tasks " + queued);
    }

    /**
     * INV-2: no step result is recorded twice, and no late write from a worker that lost its lease got in.
     * A late write that slipped past the fence would show up as a second completed attempt, a second 2xx in
     * the delivery log, a delivery status that disagrees with its workflow, or, if it landed before the new
     * owner's result, as an attempt finished after a newer claim of the same step had started.
     */
    private Result recordedOnce(Connection db) throws SQLException {
        long twiceCompleted = count(db, """
                SELECT count(*) FROM (SELECT 1 FROM engine.step_attempt WHERE outcome = 'COMPLETED'
                                      GROUP BY workflow_id, step_index, kind HAVING count(*) > 1) x
                """);
        long completedWithoutOne = count(db, """
                SELECT count(*) FROM engine.step_run s
                WHERE  s.status = 'COMPLETED'
                  AND  (SELECT count(*) FROM engine.step_attempt a
                        WHERE a.workflow_id = s.workflow_id AND a.step_index = s.step_index AND a.kind = 'EXECUTE'
                          AND a.outcome = 'COMPLETED') <> 1
                """);
        long twiceSucceeded = count(db, """
                SELECT count(*) FROM (SELECT 1 FROM webhook.delivery_attempt WHERE http_status BETWEEN 200 AND 299
                                      GROUP BY delivery_id HAVING count(*) > 1) x
                """);
        long disagree = count(db, """
                SELECT count(*) FROM webhook.delivery d JOIN engine.workflow_run w ON w.id = d.workflow_id
                WHERE  (d.status = 'DELIVERED') <> (w.status = 'COMPLETED')
                   OR  (d.status = 'DEAD_LETTERED') <> (w.status = 'DEAD_LETTERED')
                """);
        // Every claim moves the task's token, and a result is recorded only while the token is unchanged. So an
        // attempt's result (finished_at, the recording transaction's start) always precedes the next claim's
        // first write (the newer attempt's started_at). Both times come from the database's clock.
        long lateWrites = count(db, """
                SELECT count(*) FROM engine.step_attempt a
                JOIN   engine.step_attempt b ON b.workflow_id = a.workflow_id AND b.step_index = a.step_index
                                            AND b.kind = a.kind AND b.attempt > a.attempt
                WHERE  a.finished_at > b.started_at
                """);
        boolean passed = twiceCompleted == 0 && completedWithoutOne == 0 && twiceSucceeded == 0 && disagree == 0
                && lateWrites == 0;
        return new Result("INV-2", "no step result recorded twice, no late write accepted", passed,
                "steps completed twice " + twiceCompleted + ", completed steps without exactly one completed attempt "
                        + completedWithoutOne + ", deliveries with two 2xx attempts " + twiceSucceeded
                        + ", deliveries whose status disagrees with their workflow " + disagree
                        + ", results recorded after a newer claim started " + lateWrites);
    }

    /**
     * INV-3: every request the receiver saw has a row in the delivery log (the row is written before the
     * request is sent), and every delivery marked DELIVERED really reached the receiver.
     */
    private Result logged(Connection db, List<Receiver.Request> requests) throws SQLException {
        record Logged(String status, long attempts) {
        }
        Map<String, Logged> log = new HashMap<>();
        try (PreparedStatement query = db.prepareStatement("""
                SELECT substring(e.url from '/hooks/([^/?#]+)') || '/' || d.event_id::text, d.status, count(a.id)
                FROM   webhook.delivery d
                JOIN   webhook.endpoint e ON e.id = d.endpoint_id
                LEFT JOIN webhook.delivery_attempt a ON a.delivery_id = d.id
                GROUP BY 1, 2
                """); ResultSet rs = query.executeQuery()) {
            while (rs.next()) {
                log.put(rs.getString(1), new Logged(rs.getString(2), rs.getLong(3)));
            }
        }
        Map<String, Long> received = new HashMap<>();
        Map<String, Boolean> applied = new HashMap<>();
        for (Receiver.Request r : requests) {
            String key = r.endpoint() + "/" + r.webhookId();
            received.merge(key, 1L, Long::sum);
            applied.merge(key, r.verified() && r.status() == 200, Boolean::logicalOr);
        }
        long unknown = received.keySet().stream().filter(k -> !log.containsKey(k)).count();
        long unlogged = received.entrySet().stream()
                .filter(e -> log.containsKey(e.getKey()) && e.getValue() > log.get(e.getKey()).attempts()).count();
        long deliveredButNotReceived = log.entrySet().stream()
                .filter(e -> e.getValue().status().equals("DELIVERED") && !applied.getOrDefault(e.getKey(), false)).count();
        boolean passed = unknown == 0 && unlogged == 0 && deliveredButNotReceived == 0;
        return new Result("INV-3", "every delivery attempt appears in the delivery log", passed,
                requests.size() + " requests at the receiver; requests for no known delivery " + unknown
                        + ", deliveries with more requests than logged attempts " + unlogged
                        + ", DELIVERED but never accepted by the receiver " + deliveredButNotReceived);
    }

    /** INV-4: duplicates are permitted under at-least-once; they are counted and reported, never hidden. */
    private static Result duplicatesReported(List<Receiver.Request> requests, long duplicates) {
        long distinct = requests.stream().map(r -> r.endpoint() + "/" + r.webhookId()).distinct().count();
        return new Result("INV-4", "duplicate deliveries are counted and reported", true,
                duplicates + " duplicate applications at the receiver, " + (requests.size() - distinct)
                        + " requests in total beyond the first per delivery");
    }

    /** Not in the requirements' list: a request with a bad signature under chaos would be a signing bug. */
    private static Result signed(List<Receiver.Request> requests) {
        long unverified = requests.stream().filter(r -> !r.verified()).count();
        return new Result("SIG", "every request the receiver got had a valid signature", unverified == 0,
                unverified + " requests failed verification");
    }

    private static Array uuids(Connection db, java.util.Collection<String> ids) throws SQLException {
        return db.createArrayOf("uuid", ids.toArray());
    }

    /** The single number a query returns. */
    static long count(Connection db, String sql) throws SQLException {
        try (PreparedStatement query = db.prepareStatement(sql); ResultSet rs = query.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
