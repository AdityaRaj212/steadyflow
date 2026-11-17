package dev.adityaraj.steadyflow.webhook.api;

/** 409: the request conflicts with existing state, such as a reused idempotency key with a different body. */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
