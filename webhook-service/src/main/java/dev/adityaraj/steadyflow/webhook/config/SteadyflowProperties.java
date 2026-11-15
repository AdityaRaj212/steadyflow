package dev.adityaraj.steadyflow.webhook.config;

import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Application settings under the {@code steadyflow} prefix.
 *
 * @param roles the roles this process runs, for example {@code api}, {@code worker} or {@code api,worker}.
 *              Set through {@code STEADYFLOW_ROLES} in containers. Must not be empty.
 */
@ConfigurationProperties("steadyflow")
public record SteadyflowProperties(Set<Role> roles) {

    public SteadyflowProperties {
        if (roles == null || roles.isEmpty()) {
            throw new IllegalArgumentException(
                    "steadyflow.roles must list at least one of " + Set.of(Role.values()));
        }
        roles = Set.copyOf(roles);
    }

    public boolean has(Role role) {
        return roles.contains(role);
    }
}
