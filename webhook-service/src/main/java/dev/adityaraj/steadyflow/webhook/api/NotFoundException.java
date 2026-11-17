package dev.adityaraj.steadyflow.webhook.api;

/** 404. Also used for another tenant's resources, so an id's existence isn't leaked (design.md section 6.1). */
public class NotFoundException extends RuntimeException {

    public NotFoundException(String what) {
        super(what + " not found");
    }
}
