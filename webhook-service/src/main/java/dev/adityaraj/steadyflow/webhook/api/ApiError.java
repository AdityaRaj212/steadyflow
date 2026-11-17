package dev.adityaraj.steadyflow.webhook.api;

/** The body of every error response: a stable machine-readable code and a human-readable message. */
public record ApiError(String error, String message) {
}
