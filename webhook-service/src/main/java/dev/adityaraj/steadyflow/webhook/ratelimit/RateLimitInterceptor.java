package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.RateLimitedException;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeyFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Spends a token of the tenant's limit before the controller runs, so a limited request never opens the
 * ingest transaction (design.md section 6.2). An interceptor rather than a filter: it runs after
 * authentication has set the tenant, and its exceptions, including a database outage (503, S-7), go through
 * ApiExceptionHandler like any controller's.
 */
public class RateLimitInterceptor implements HandlerInterceptor {

    private static final Log log = LogFactory.getLog(RateLimitInterceptor.class);

    private final TenantRateLimiter limiter;
    private final RateLimitMetrics metrics;

    public RateLimitInterceptor(TenantRateLimiter limiter, RateLimitMetrics metrics) {
        this.limiter = limiter;
        this.metrics = metrics;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(request.getAttribute(ApiKeyFilter.TENANT_ID) instanceof UUID tenantId)) {
            return true;  // not a tenant request
        }
        LimitName name = limitFor(request);
        if (limiter.tryAcquire(tenantId, name) instanceof TenantRateLimiter.Decision.Limited limited) {
            log.info("request rate limited: tenant=" + tenantId + " limit=" + name.key()
                    + " retry_after=" + limited.retryAfterSeconds() + "s");
            metrics.rejected(name);
            throw new RateLimitedException("tenant is over its " + name.key() + " rate limit", limited.retryAfterSeconds());
        }
        return true;
    }

    private static LimitName limitFor(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return "POST".equals(request.getMethod()) && "/v1/events".equals(path) ? LimitName.INGEST : LimitName.MANAGEMENT;
    }
}
