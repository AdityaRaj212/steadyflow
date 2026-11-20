package dev.adityaraj.steadyflow.engine.api;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * What a handler tells the engine (design.md section 5.1). Each result may carry a
 * {@link CompletionHook} that runs inside the engine's result-recording transaction.
 */
public sealed interface StepResult {

    /** The step succeeded. {@code output} is JSON text or null. */
    record Completed(String output, Optional<CompletionHook> hook) implements StepResult {
        public Completed {
            Objects.requireNonNull(hook, "hook");
        }

        public Completed withHook(CompletionHook hook) {
            return new Completed(output, Optional.of(hook));
        }
    }

    /** A transient failure. The engine retries if attempts remain, otherwise treats it as {@link Fail}. */
    record Retry(String error, Optional<CompletionHook> hook) implements StepResult {
        public Retry {
            Objects.requireNonNull(error, "error");
            Objects.requireNonNull(hook, "hook");
        }

        public Retry withHook(CompletionHook hook) {
            return new Retry(error, Optional.of(hook));
        }
    }

    /** A permanent failure. No more attempts. */
    record Fail(String error, Optional<CompletionHook> hook) implements StepResult {
        public Fail {
            Objects.requireNonNull(error, "error");
            Objects.requireNonNull(hook, "hook");
        }

        public Fail withHook(CompletionHook hook) {
            return new Fail(error, Optional.of(hook));
        }
    }

    /**
     * "Not now, and not a failure", such as an endpoint whose circuit is open: run again at {@code until}.
     * The attempt is not counted and leaves no attempt row.
     */
    record Defer(Instant until) implements StepResult {
        public Defer {
            Objects.requireNonNull(until, "until");
        }
    }

    static Completed completed(String output) {
        return new Completed(output, Optional.empty());
    }

    static Retry retry(String error) {
        return new Retry(error, Optional.empty());
    }

    static Fail fail(String error) {
        return new Fail(error, Optional.empty());
    }

    static Defer defer(Instant until) {
        return new Defer(until);
    }
}
