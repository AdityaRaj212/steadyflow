package dev.adityaraj.steadyflow.webhook.event;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** {@code steadyflow.ingest.*}. The 256 KB payload cap comes from the requirements. */
@ConfigurationProperties("steadyflow.ingest")
public record IngestProperties(@DefaultValue("262144") int maxPayloadBytes) {

    public IngestProperties {
        if (maxPayloadBytes <= 0) {
            throw new IllegalArgumentException("steadyflow.ingest.max-payload-bytes must be positive");
        }
    }
}
