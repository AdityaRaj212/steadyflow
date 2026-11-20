package dev.adityaraj.steadyflow.engine;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

/**
 * Which exceptions mean "the database is unavailable or the operation may succeed if repeated" (S-7),
 * as opposed to a bug that repeating won't fix.
 */
public final class DatabaseFailures {

    private DatabaseFailures() {
    }

    public static boolean isTransient(Throwable e) {
        return e instanceof TransientDataAccessException          // lock timeouts, deadlocks, pool exhaustion
                || e instanceof RecoverableDataAccessException
                || e instanceof DataAccessResourceFailureException // connection refused or lost
                || e instanceof CannotCreateTransactionException   // no connection to begin a transaction on
                || e instanceof TransactionSystemException;        // commit failed: the outcome is unknown
    }
}
