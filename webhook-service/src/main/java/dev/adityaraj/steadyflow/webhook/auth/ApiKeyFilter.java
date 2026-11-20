package dev.adityaraj.steadyflow.webhook.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import dev.adityaraj.steadyflow.engine.DatabaseFailures;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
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
 */
@Component
@ConditionalOnRole(Role.API)
public class ApiKeyFilter extends OncePerRequestFilter {

    /** Request attribute holding the caller's tenant id ({@link UUID}). */
    public static final String TENANT_ID = "steadyflow.tenantId";

    private static final Log log = LogFactory.getLog(ApiKeyFilter.class);

    private final Authenticator authenticator;

    public ApiKeyFilter(Authenticator authenticator) {
        this.authenticator = authenticator;
        if (!authenticator.operatorConfigured()) {
            log.warn("steadyflow.operator.key-hash is not set: the operator API (/admin/v1) rejects every request");
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (path.startsWith("/admin/v1/") || path.equals("/admin/v1")) {
            if (!authenticator.authenticateOperator(authorization)) {
                reject(response, HttpServletResponse.SC_UNAUTHORIZED, "unauthenticated", "a valid operator key is required");
                return;
            }
        } else if (path.startsWith("/v1/") || path.equals("/v1")) {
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

    private static void reject(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        // Fixed strings only, so there is nothing to escape.
        response.getWriter().write("{\"error\":\"" + code + "\",\"message\":\"" + message + "\"}");
    }
}
