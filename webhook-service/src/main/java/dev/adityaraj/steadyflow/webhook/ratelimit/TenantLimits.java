package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.NotFoundException;
import dev.adityaraj.steadyflow.webhook.tenant.TenantRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.stereotype.Service;

/** Each tenant's effective limits: the operator's override if there is one, otherwise the configured default. */
@Service
public class TenantLimits {

    /** One limit as it applies to a tenant. */
    public record Effective(LimitName name, Limit limit, boolean override) {
    }

    private static final Log log = LogFactory.getLog(TenantLimits.class);

    private final TenantLimitRepository overrides;
    private final TenantRepository tenants;
    private final RateLimitProperties defaults;

    public TenantLimits(TenantLimitRepository overrides, TenantRepository tenants, RateLimitProperties defaults) {
        this.overrides = overrides;
        this.tenants = tenants;
        this.defaults = defaults;
    }

    /** Read on every limited request, not cached, so a change applies to the next request on every instance. */
    public Limit effective(UUID tenantId, LimitName name) {
        return overrides.find(tenantId, name).orElseGet(() -> defaults.limitFor(name));
    }

    public List<Effective> all(UUID tenantId) {
        requireTenant(tenantId);
        Map<LimitName, Limit> set = overrides.all(tenantId);
        return Arrays.stream(LimitName.values())
                .map(name -> set.containsKey(name) ? new Effective(name, set.get(name), true)
                        : new Effective(name, defaults.limitFor(name), false))
                .toList();
    }

    public Effective override(UUID tenantId, LimitName name, Limit limit) {
        requireTenant(tenantId);
        overrides.save(tenantId, name, limit);
        log.info("rate limit override set: tenant=" + tenantId + " limit=" + name.key() + " rate=" + limit.rate()
                + " burst=" + limit.burst());
        return new Effective(name, limit, true);
    }

    public void clearOverride(UUID tenantId, LimitName name) {
        requireTenant(tenantId);
        overrides.delete(tenantId, name);
        log.info("rate limit override removed: tenant=" + tenantId + " limit=" + name.key());
    }

    private void requireTenant(UUID tenantId) {
        if (!tenants.exists(tenantId)) {
            throw new NotFoundException("tenant");
        }
    }
}
