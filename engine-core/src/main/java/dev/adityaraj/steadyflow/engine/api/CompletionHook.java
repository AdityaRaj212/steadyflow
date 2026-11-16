package dev.adityaraj.steadyflow.engine.api;

/**
 * A callback the engine runs inside its own result-recording transaction, after it has decided what
 * happens next. Database writes made here (through the same DataSource) commit if and only if the
 * step result commits, which is how a caller keeps its own tables consistent with engine state without
 * the engine knowing about those tables.
 *
 * <p>Must not make network calls: a transaction is open.
 */
@FunctionalInterface
public interface CompletionHook {

    void onRecorded(Decision decision);
}
