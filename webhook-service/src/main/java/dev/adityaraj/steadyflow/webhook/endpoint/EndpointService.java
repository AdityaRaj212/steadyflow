package dev.adityaraj.steadyflow.webhook.endpoint;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import dev.adityaraj.steadyflow.webhook.delivery.SigningSecret;
import dev.adityaraj.steadyflow.webhook.event.EventType;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Endpoint management (F-7). URLs are checked for shape here; the outbound address policy against
 * SSRF (ADR 0018) is added in milestone M4.
 */
@Service
public class EndpointService {

    /** A new endpoint and its signing secret, shown to the tenant this once. */
    public record Created(EndpointRepository.EndpointRow endpoint, SigningSecret secret) {
    }

    /** A partial update: null fields are left unchanged. */
    public record Patch(String url, List<String> eventTypes, Boolean enabled) {
    }

    private static final Log log = LogFactory.getLog(EndpointService.class);
    private static final int MAX_URL_LENGTH = 2048;
    private static final int MAX_EVENT_TYPES = 50;

    private final EndpointRepository endpoints;

    public EndpointService(EndpointRepository endpoints) {
        this.endpoints = endpoints;
    }

    @Transactional
    public Created create(UUID tenantId, String url, List<String> eventTypes) {
        String checkedUrl = checkUrl(url);
        List<String> types = checkEventTypes(eventTypes);
        EndpointRepository.EndpointRow row = endpoints.insert(UUID.randomUUID(), tenantId, checkedUrl, types);
        SigningSecret secret = SigningSecret.generate();
        endpoints.insertSecret(UUID.randomUUID(), row.id(), secret.key());
        log.info("endpoint created: tenant=" + tenantId + " endpoint=" + row.id());
        return new Created(row, secret);
    }

    public EndpointRepository.EndpointRow get(UUID tenantId, UUID id) {
        return endpoints.find(tenantId, id).orElseThrow(() -> new NotFoundException("endpoint"));
    }

    public List<EndpointRepository.EndpointRow> list(UUID tenantId) {
        return endpoints.list(tenantId);
    }

    @Transactional
    public EndpointRepository.EndpointRow update(UUID tenantId, UUID id, Patch patch) {
        EndpointRepository.EndpointRow current = get(tenantId, id);
        String url = patch.url() == null ? current.url() : checkUrl(patch.url());
        List<String> types = patch.eventTypes() == null ? current.eventTypes() : checkEventTypes(patch.eventTypes());
        boolean enabled = patch.enabled() == null ? current.enabled() : patch.enabled();
        EndpointRepository.EndpointRow updated = endpoints.update(tenantId, id, url, types, enabled)
                .orElseThrow(() -> new NotFoundException("endpoint"));
        log.info("endpoint updated: tenant=" + tenantId + " endpoint=" + id + " enabled=" + enabled);
        return updated;
    }

    public void delete(UUID tenantId, UUID id) {
        if (!endpoints.softDelete(tenantId, id)) {
            throw new NotFoundException("endpoint");
        }
        log.info("endpoint deleted: tenant=" + tenantId + " endpoint=" + id);
    }

    static String checkUrl(String url) {
        if (url == null || url.isBlank() || url.length() > MAX_URL_LENGTH) {
            throw new BadRequestException("url is required, up to " + MAX_URL_LENGTH + " characters");
        }
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException e) {
            throw new BadRequestException("url is not a valid URI");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new BadRequestException("url must use http or https");
        }
        if (uri.getHost() == null) {
            throw new BadRequestException("url must have a host");
        }
        if (uri.getRawUserInfo() != null) {
            // Credentials in a URL end up in logs and proxies; receivers should verify signatures instead.
            throw new BadRequestException("url must not contain credentials");
        }
        return uri.toString();
    }

    static List<String> checkEventTypes(List<String> eventTypes) {
        if (eventTypes == null || eventTypes.isEmpty() || eventTypes.size() > MAX_EVENT_TYPES) {
            throw new BadRequestException("event_types needs 1 to " + MAX_EVENT_TYPES + " entries; use [\"*\"] for all");
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String type : eventTypes) {
            if (!EventType.isValidSubscription(type)) {
                throw new BadRequestException("invalid event type: lowercase letters, digits, '.', '_' and '-', "
                        + "up to 64 characters, or '*'");
            }
            unique.add(type);
        }
        return List.copyOf(unique);
    }
}
