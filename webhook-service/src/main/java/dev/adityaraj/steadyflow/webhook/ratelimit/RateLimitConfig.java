package dev.adityaraj.steadyflow.webhook.ratelimit;

import java.time.Clock;

import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Wires rate limiting into the API role (ADR 0017). Workers serve only health, so they need none of it. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnRole(Role.API)
public class RateLimitConfig implements WebMvcConfigurer {

    private final TenantRateLimiter limiter;
    private final RateLimitMetrics metrics;

    public RateLimitConfig(TenantRateLimiter limiter, RateLimitMetrics metrics) {
        this.limiter = limiter;
        this.metrics = metrics;
    }

    @Bean
    FailedAuthThrottle failedAuthThrottle(RateLimitProperties settings, Clock clock) {
        return new FailedAuthThrottle(settings.authFailures(), settings.authFailureMaxAddresses(), clock);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RateLimitInterceptor(limiter, metrics)).addPathPatterns("/v1/**");
    }
}
