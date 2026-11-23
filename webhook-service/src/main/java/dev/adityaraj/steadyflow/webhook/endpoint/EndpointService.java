package dev.adityaraj.steadyflow.webhook.endpoint;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.ConflictException;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import dev.adityaraj.steadyflow.webhook.delivery.SigningSecret;
import dev.adityaraj.steadyflow.webhook.event.EventType;
import dev.adityaraj.steadyflow.webhook.outbound.OutboundPolicy;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Endpoint management (F-7). A URL is checked for shape, then against the outbound address policy against
 * SSRF (ADR 0018). That check resolves the host, which is a network call, so it runs before the transaction:
 * only the writes are inside one (CLAUDE.md: never hold a transaction open during a network call).
 */
@Service
public class EndpointService {

    /** A new endpoint and its signing secret, shown to the tenant this once. */
    public record Created(EndpointRepository.EndpointRow endpoint, SigningSecret secret) {
    }

    /** A rotation's new secret, shown this once, and every active secret's metadata, newest first. */
    public record Rotated(SigningSecret secret, List<EndpointRepository.SecretRow> active) {
    }

    /** A partial update: null fields are left unchanged. */
    public record Patch(String url, List<String> eventTypes, Boolean enabled) {
    }

    private static final Log log = LogFactory.getLog(EndpointService.class);
    private static final int MAX_URL_LENGTH = 2048;
    private static final int MAX_EVENT_TYPES = 50;

    private final EndpointRepository endpoints;
    private final OutboundPolicy policy;
    private final TransactionTemplate transaction;
    private final SecretRotationProperties rotation;

    public EndpointService(EndpointRepository endpoints, OutboundPolicy policy, PlatformTransactionManager transactions,
                           SecretRotationProperties rotation) {
        this.endpoints = endpoints;
        this.policy = policy;
        this.transaction = new TransactionTemplate(transactions);
        this.rotation = rotation;
    }

    public Created create(UUID tenantId, String url, List<String> eventTypes) {
        String checkedUrl = checkDestination(tenantId, checkUrl(url));
        List<String> types = checkEventTypes(eventTypes);
        Created created = transaction.execute(status -> {
            EndpointRepository.EndpointRow row = endpoints.insert(UUID.randomUUID(), tenantId, checkedUrl, types);
            SigningSecret secret = SigningSecret.generate();
            endpoints.insertSecret(UUID.randomUUID(), row.id(), secret.key());
            return new Created(row, secret);
        });
        log.info("endpoint created: tenant=" + tenantId + " endpoint=" + created.endpoint().id());
        return created;
    }

    public EndpointRepository.EndpointRow get(UUID tenantId, UUID id) {
        return endpoints.find(tenantId, id).orElseThrow(() -> new NotFoundException("endpoint"));
    }

    public List<EndpointRepository.EndpointRow> list(UUID tenantId) {
        return endpoints.list(tenantId);
    }

    public EndpointRepository.EndpointRow update(UUID tenantId, UUID id, Patch patch) {
        // Validated first, so a refused URL never reaches the transaction.
        String newUrl = patch.url() == null ? null : checkDestination(tenantId, checkUrl(patch.url()));
        List<String> newTypes = patch.eventTypes() == null ? null : checkEventTypes(patch.eventTypes());
        EndpointRepository.EndpointRow updated = transaction.execute(status -> {
            EndpointRepository.EndpointRow current = get(tenantId, id);
            return endpoints.update(tenantId, id, newUrl == null ? current.url() : newUrl,
                            newTypes == null ? current.eventTypes() : newTypes,
                            patch.enabled() == null ? current.enabled() : patch.enabled())
                    .orElseThrow(() -> new NotFoundException("endpoint"));
        });
        log.info("endpoint updated: tenant=" + tenantId + " endpoint=" + id + " enabled=" + updated.enabled());
        return updated;
    }

    /** ADR 0018. A host that doesn't resolve is refused too: an endpoint must be reachable when it's saved. */
    private String checkDestination(UUID tenantId, String url) {
        switch (policy.check(URI.create(url))) {
            case OutboundPolicy.Verdict.Allowed allowed -> {
                return url;
            }
            case OutboundPolicy.Verdict.Refused refused -> {
                log.warn("endpoint url refused by the outbound policy: tenant=" + tenantId + " " + refused.reason());
                throw new BadRequestException("url is not allowed: " + refused.reason());
            }
            case OutboundPolicy.Verdict.Unresolvable unresolvable ->
                    throw new BadRequestException("url is not reachable: " + unresolvable.reason());
        }
    }

    /**
     * ADR 0025: a new current secret; older ones stay valid for {@code graceSeconds} at most (default and
     * maximum {@code steadyflow.secrets.rotation-grace}), and 0 ends them now, for a leaked secret.
     * Everything happens in one transaction holding the endpoint's row lock, with no network call inside.
     */
    public Rotated rotateSecret(UUID tenantId, UUID id, Long graceSeconds) {
        Duration grace = graceFor(graceSeconds);
        Rotated rotated = transaction.execute(status -> {
            if (!endpoints.lockForUpdate(tenantId, id)) {
                throw new NotFoundException("endpoint");
            }
            endpoints.capActiveSecretExpiry(id, grace);
            List<EndpointRepository.SecretRow> older = endpoints.activeSecrets(id);
            if (older.size() + 1 > rotation.maxActive()) {
                // Thrown inside the transaction, so the shortened expiries are rolled back with it.
                Instant soonest = older.stream().map(EndpointRepository.SecretRow::expiresAt).min(Instant::compareTo)
                        .orElseThrow();
                throw new ConflictException("the endpoint already has " + older.size() + " active secrets and at most "
                        + rotation.maxActive() + " are allowed; the oldest expires at " + soonest
                        + ", or rotate with grace_seconds 0 to end the older secrets now");
            }
            SigningSecret secret = SigningSecret.generate();
            endpoints.insertSecret(UUID.randomUUID(), id, secret.key());
            return new Rotated(secret, endpoints.activeSecrets(id));
        });
        log.info("endpoint secret rotated: tenant=" + tenantId + " endpoint=" + id + " grace=" + grace.toSeconds()
                + "s active=" + rotated.active().size());
        return rotated;
    }

    private Duration graceFor(Long graceSeconds) {
        if (graceSeconds == null) {
            return rotation.rotationGrace();
        }
        long max = rotation.rotationGrace().toSeconds();
        if (graceSeconds < 0 || graceSeconds > max) {
            throw new BadRequestException("grace_seconds must be between 0 and " + max);
        }
        return Duration.ofSeconds(graceSeconds);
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
