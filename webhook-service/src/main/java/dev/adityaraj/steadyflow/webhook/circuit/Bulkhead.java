package dev.adityaraj.steadyflow.webhook.circuit;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.random.RandomGenerator;

/**
 * Caps in-flight requests per endpoint in this worker (ADR 0012), in memory. A circuit opens only after several
 * failures; until then a hanging endpoint could hold every worker slot for a full timeout each. With the
 * bulkhead it holds at most {@code per-endpoint} slots per worker, and its other deliveries are deferred.
 *
 * <p>The map keeps one small semaphore per endpoint this worker has delivered to, for the life of the process.
 */
public class Bulkhead {

    /** A held slot. Closing it twice releases it once. */
    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }

    private final BulkheadProperties settings;
    private final RandomGenerator random;
    private final ConcurrentHashMap<UUID, Semaphore> slots = new ConcurrentHashMap<>();

    public Bulkhead(BulkheadProperties settings, RandomGenerator random) {
        this.settings = settings;
        this.random = random;
    }

    public Optional<Permit> tryAcquire(UUID endpointId) {
        Semaphore semaphore = slots.computeIfAbsent(endpointId, id -> new Semaphore(settings.perEndpoint()));
        if (!semaphore.tryAcquire()) {
            return Optional.empty();
        }
        AtomicBoolean released = new AtomicBoolean();
        return Optional.of(() -> {
            if (released.compareAndSet(false, true)) {
                semaphore.release();
            }
        });
    }

    /** When a delivery turned away by the bulkhead should come back: after {@code defer}, plus up to as much again. */
    public Instant retryAt(Instant now) {
        long nanos = settings.defer().toNanos();
        return now.plus(settings.defer()).plus(Duration.ofNanos(random.nextLong(nanos + 1)));
    }
}
