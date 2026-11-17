package dev.adityaraj.steadyflow.webhook.api;

/** 400: the request is malformed or fails validation. The message is safe to show the caller. */
public class BadRequestException extends RuntimeException {

    public BadRequestException(String message) {
        super(message);
    }
}
