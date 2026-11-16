package dev.adityaraj.steadyflow.engine;

/**
 * Thrown inside a result-recording transaction when the task's fencing token no longer matches: another
 * worker owns the task now. The transaction, including any completion hook, rolls back (S-2).
 */
public class LeaseLostException extends RuntimeException {

    public LeaseLostException(long taskId, long leaseToken) {
        super("lease lost for task " + taskId + " (token " + leaseToken + ")");
    }
}
