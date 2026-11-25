package dev.adityaraj.steadyflow.webhook.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.OptionalLong;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.DatabaseFailures;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import dev.adityaraj.steadyflow.webhook.ratelimit.FailedAuthThrottle;
import dev.adityaraj.steadyflow.webhook.ratelimit.RateLimitMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The one authentication filter (ADR 0008). {@code /v1/**} needs a tenant key; {@code /admin/v1/**} needs
 * the operator key, and tenant keys never reach it. Everything else (health) passes through.
 * The authenticated tenant id is put in a request attribute for controllers.
 *
 * <p>Failed authentication is throttled per client address (ADR 0017): an address with too many recent
 * failures gets 429 before its key is even looked up. The address is the TCP peer unless Tomcat is told to
 * trust a proxy's {@code X-Forwarded-For} ({@code server.forward-headers-strategy=native}).
 */
@Component
@ConditionalOnRole(Role.API)
public class ApiKeyFilter extends OncePerRequestFilter {

    /** Request attribute holding the caller's tenant id ({@link UUID}). */
    public static final String TENANT_ID = "steadyflow.tenantId";

    private static final Log log = LogFactory.getLog(ApiKeyFilter.class);

    private final Authenticator authenticator;
    private final FailedAuthThrottle throttle;
    private final RateLimitMetrics metrics;

    public ApiKeyFilter(Authenticator authenticator, FailedAuthThrottle throttle, RateLimitMetrics metrics) {
        this.authenticator = authenticator;
        this.throttle = throttle;
        this.metrics = metrics;
        if (!authenticator.operatorConfigured()) {
            log.warn("steadyflow.operator.key-hash is not set: the operator API (/admin/v1) rejects every request");
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        boolean operatorPath = path.startsWith("/admin/v1/") || path.equals("/admin/v1");
        boolean tenantPath = path.startsWith("/v1/") || path.equals("/v1");
        String address = request.getRemoteAddr();
        if (operatorPath || tenantPath) {
            OptionalLong retryAfter = throttle.retryAfterIfBlocked(address);
            if (retryAfter.isPresent()) {
                response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(retryAfter.getAsLong()));
                metrics.rejectedForFailedAuthentication();
                reject(response, 429, "rate_limited", "too many failed authentication attempts from this address");
                return;
            }
        }
        if (operatorPath) {
            if (!authenticator.authenticateOperator(authorization)) {
                failed(address, "operator");
                reject(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthenticated", "a valid operator key is required");
                return;
            }
        } else if (tenantPath) {
            Authenticator.Result result;
            try {
                result = authenticator.authenticateTenant(authorization);
            } catch (RuntimeException e) {
                // This runs before Spring MVC, so ApiExceptionHandler can't map the error. Same rule here (S-7).
                if (!DatabaseFailures.isTransient(e)) {
                    throw e;
                }
                log.warn("authentication failed, database unavailable: " + e.getMessage());
                reject(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "service_unavailable",
                        "the database is unavailable, retry later");
                return;
            }
            switch (result) {
                case Authenticator.Result.Tenant tenant -> request.setAttribute(TENANT_ID, tenant.tenantId());
                case Authenticator.Result.Unauthenticated u -> {
                    failed(address, "tenant");
                    reject(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthenticated", "a valid API key is required");
                    return;
                }
                case Authenticator.Result.Forbidden f -> {
                    reject(response, HttpServletResponse.SC_FORBIDDEN, "tenant_suspended", "this tenant is suspended");
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }

    /** Only a wrong or missing key counts. A suspended tenant's valid key (403) is not a guess. */
    private void failed(String address, String keyKind) {
        if (throttle.recordFailure(address)) {
            log.warn("failed authentication throttle engaged: address=" + address + " key=" + keyKind);
        }
    }

    private static void reject(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        // Fixed strings only, so there is nothing to escape.
        response.getWriter().write("{\"error\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
