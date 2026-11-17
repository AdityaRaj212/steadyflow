package dev.adityaraj.steadyflow.webhook.event;

/** The request body is over {@code steadyflow.ingest.max-payload-bytes}. */
public class PayloadTooLargeException extends RuntimeException {

    public PayloadTooLargeException(int maxBytes) {
        super("payload exceeds " + maxBytes + " bytes");
    }
}
