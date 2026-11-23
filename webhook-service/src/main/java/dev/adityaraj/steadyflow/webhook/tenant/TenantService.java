package dev.adityaraj.steadyflow.webhook.tenant;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.ConflictException;
import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeyService;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Operator actions on tenants (F-22). */
@Service
public class TenantService {

    /** A new tenant and its first API key. The key is returned once and never stored in plaintext. */
    public record Created(TenantRepository.TenantRow tenant, String apiKey) {
        @Override
        public String toString() {
            return "TenantService.Created[tenant=" + tenant + ", apiKey=redacted]";
        }
    }

    private static final Log log = LogFactory.getLog(TenantService.class);
    private static final int MAX_NAME_LENGTH = 200;
    private static final Set<String> STATUSES = Set.of("ACTIVE", "SUSPENDED");

    private final TenantRepository tenants;
    private final ApiKeyService keys;

    public TenantService(TenantRepository tenants, ApiKeyService keys) {
        this.tenants = tenants;
        this.keys = keys;
    }

    /**
     * The tenant and its key commit together, so a tenant never exists without a way to authenticate.
     * Names are unique ignoring case and surrounding spaces (ADR 0021); a taken name gets 409 and creates nothing.
     */
    @Transactional
    public Created create(String name) {
        String stripped = name == null ? "" : name.strip();
        if (stripped.isEmpty() || stripped.length() > MAX_NAME_LENGTH) {
            throw new BadRequestException("name is required, up to " + MAX_NAME_LENGTH + " characters");
        }
        TenantRepository.TenantRow tenant = tenants.insertIfNameFree(UUID.randomUUID(), stripped)
                .orElseThrow(() -> new ConflictException("a tenant named '" + stripped + "' already exists"));
        ApiKeyService.Created key = keys.create(tenant.id(), null);
        log.info("tenant created: tenant=" + tenant.id());
        return new Created(tenant, key.apiKey());
    }

    public List<TenantRepository.TenantRow> list() {
        return tenants.list();
    }

    /**
     * Suspends (SUSPENDED) or reactivates (ACTIVE) a tenant. Authentication reads the status on every request,
     * so the change applies from the next request on: a suspended tenant's valid keys get 403.
     */
    public TenantRepository.TenantRow setStatus(UUID id, String status) {
        if (status == null || !STATUSES.contains(status)) {
            throw new BadRequestException("status is required: ACTIVE or SUSPENDED");
        }
        TenantRepository.TenantRow tenant = tenants.setStatus(id, status)
                .orElseThrow(() -> new NotFoundException("tenant " + id));
        log.info("tenant status set: tenant=" + id + " status=" + status);
        return tenant;
    }

    /**
     * Issues another key to a tenant, for one that has revoked or let expire all of its own. The tenant can't
     * do it itself without a working key.
     */
    public ApiKeyService.Created issueKey(UUID tenantId, Instant expiresAt) {
        if (!tenants.exists(tenantId)) {
            throw new NotFoundException("tenant " + tenantId);
        }
        return keys.create(tenantId, expiresAt);
    }
}
