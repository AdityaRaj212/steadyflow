package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.BadRequestException;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Operator API for per-tenant rate-limit overrides (F-21), under the operator key like the rest of /admin/v1. */
@RestController
@RequestMapping("/admin/v1/tenants/{tenantId}/rate-limits")
@ConditionalOnRole(Role.API)
class RateLimitAdminController {

    record SetLimitRequest(Double rate, Integer burst) {
    }

    record LimitResponse(String limit, double rate, int burst, boolean override) {
        static LimitResponse of(TenantLimits.Effective effective) {
            return new LimitResponse(effective.name().key(), effective.limit().rate(), effective.limit().burst(),
                    effective.override());
        }
    }

    private final TenantLimits limits;

    RateLimitAdminController(TenantLimits limits) {
        this.limits = limits;
    }

    @GetMapping
    List<LimitResponse> list(@PathVariable UUID tenantId) {
        return limits.all(tenantId).stream().map(LimitResponse::of).toList();
    }

    @PutMapping("/{limit}")
    LimitResponse set(@PathVariable UUID tenantId, @PathVariable String limit, @RequestBody SetLimitRequest request) {
        LimitName name = parse(limit);
        if (request.rate() == null || request.burst() == null) {
            throw new BadRequestException("rate and burst are required");
        }
        Limit value;
        try {
            value = new Limit(request.rate(), request.burst());
        } catch (IllegalArgumentException e) {
            throw new BadRequestException(e.getMessage());
        }
        return LimitResponse.of(limits.override(tenantId, name, value));
    }

    @DeleteMapping("/{limit}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void clear(@PathVariable UUID tenantId, @PathVariable String limit) {
        limits.clearOverride(tenantId, parse(limit));
    }

    private static LimitName parse(String limit) {
        return LimitName.parse(limit).orElseThrow(() -> new BadRequestException("unknown limit " + limit
                + ", expected ingest or management"));
    }
}
