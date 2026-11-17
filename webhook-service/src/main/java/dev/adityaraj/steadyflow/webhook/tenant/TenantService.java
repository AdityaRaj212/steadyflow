package dev.adityaraj.steadyflow.webhook.tenant;

import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.api.ConflictException;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeyRepository;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeys;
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

    private final TenantRepository tenants;
    private final ApiKeyRepository keys;

    public TenantService(TenantRepository tenants, ApiKeyRepository keys) {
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
        ApiKeys.Generated key = ApiKeys.generate();
        keys.insert(UUID.randomUUID(), tenant.id(), key.keyId(), key.secretHash());
        log.info("tenant created: tenant=" + tenant.id() + " keyId=" + key.keyId());
        return new Created(tenant, key.fullKey());
    }

    public List<TenantRepository.TenantRow> list() {
        return tenants.list();
    }
}
