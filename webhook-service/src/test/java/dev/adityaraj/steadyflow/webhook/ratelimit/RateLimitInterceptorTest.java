package dev.adityaraj.steadyflow.webhook.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.api.RateLimitedException;
import dev.adityaraj.steadyflow.webhook.auth.ApiKeyFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Which tenant limit each request spends, and what a refusal becomes. Uses a fake limiter (ADR 0017). */
class RateLimitInterceptorTest {

    private static final UUID TENANT = UUID.randomUUID();

    /** Records each call and answers with a fixed decision. */
    static final class FakeLimiter implements TenantRateLimiter {
        final List<LimitName> spent = new ArrayList<>();
        Decision answer = new Decision.Allowed();

        @Override
        public Decision tryAcquire(UUID tenantId, LimitName limit) {
            assertThat(tenantId).isEqualTo(TENANT);
            spent.add(limit);
            return answer;
        }
    }

    private final FakeLimiter limiter = new FakeLimiter();
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RateLimitInterceptor interceptor = new RateLimitInterceptor(limiter, new RateLimitMetrics(registry));

    @Test
    void postingAnEventSpendsTheIngestLimit() throws Exception {
        assertThat(interceptor.preHandle(tenantRequest("POST", "/v1/events"), new MockHttpServletResponse(), null)).isTrue();
        assertThat(limiter.spent).containsExactly(LimitName.INGEST);
    }

    @Test
    void everyOtherTenantRequestSpendsTheManagementLimit() throws Exception {
        for (String[] request : new String[][] {
                {"GET", "/v1/events/" + UUID.randomUUID() + "/deliveries"},
                {"POST", "/v1/endpoints"},
                {"GET", "/v1/endpoints"},
                {"POST", "/v1/deliveries/" + UUID.randomUUID() + "/requeue"},
                {"GET", "/v1/events"}}) {
            interceptor.preHandle(tenantRequest(request[0], request[1]), new MockHttpServletResponse(), null);
        }
        assertThat(limiter.spent).containsOnly(LimitName.MANAGEMENT).hasSize(5);
    }

    @Test
    void aRequestWithoutATenantSpendsNothing() throws Exception {
        MockHttpServletRequest health = new MockHttpServletRequest("GET", "/actuator/health");

        assertThat(interceptor.preHandle(health, new MockHttpServletResponse(), null)).isTrue();
        assertThat(limiter.spent).isEmpty();
    }

    @Test
    void aRefusalBecomesARateLimitedExceptionCarryingRetryAfter() {
        limiter.answer = new TenantRateLimiter.Decision.Limited(7);

        assertThatThrownBy(() -> interceptor.preHandle(tenantRequest("POST", "/v1/events"), new MockHttpServletResponse(), null))
                .isInstanceOfSatisfying(RateLimitedException.class, e -> {
                    assertThat(e.retryAfterSeconds()).isEqualTo(7);
                    assertThat(e.getMessage()).contains("ingest");
                });
        assertThat(registry.get(RateLimitMetrics.REJECTED).tag("limit", "ingest").counter().count()).isEqualTo(1);
        assertThat(registry.get(RateLimitMetrics.REJECTED).tag("limit", "management").counter().count()).isZero();
    }

    @Test
    void anAllowedRequestIsNotCounted() throws Exception {
        interceptor.preHandle(tenantRequest("POST", "/v1/events"), new MockHttpServletResponse(), null);

        assertThat(registry.get(RateLimitMetrics.REJECTED).counters()).allSatisfy(c -> assertThat(c.count()).isZero());
    }

    private static MockHttpServletRequest tenantRequest(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setAttribute(ApiKeyFilter.TENANT_ID, TENANT);
        return request;
    }
}
