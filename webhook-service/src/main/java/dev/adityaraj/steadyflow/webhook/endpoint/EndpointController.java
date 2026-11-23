package dev.adityaraj.steadyflow.webhook.endpoint;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.auth.ApiKeyFilter;
import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /v1/endpoints} (F-7). The tenant id comes from the authenticated key, never from the request. */
@RestController
@RequestMapping("/v1/endpoints")
@ConditionalOnRole(Role.API)
class EndpointController {

    record CreateEndpointRequest(String url, List<String> eventTypes) {
    }

    record UpdateEndpointRequest(String url, List<String> eventTypes, Boolean enabled) {
    }

    record EndpointResponse(UUID id, String url, List<String> eventTypes, boolean enabled, Instant createdAt,
                            Instant updatedAt) {
        static EndpointResponse of(EndpointRepository.EndpointRow row) {
            return new EndpointResponse(row.id(), row.url(), row.eventTypes(), row.enabled(), row.createdAt(),
                    row.updatedAt());
        }
    }

    /** Only the create response carries the secret; it can't be read back later (ADR 0011). */
    record CreatedEndpointResponse(UUID id, String url, List<String> eventTypes, boolean enabled, Instant createdAt,
                                   String secret) {
    }

    /** The body is optional; without one the older secrets get the configured grace period (ADR 0025). */
    record RotateSecretRequest(Long graceSeconds) {
    }

    record SecretResponse(UUID id, Instant createdAt, Instant expiresAt) {
    }

    /** {@code secret} is the new secret, shown this once; {@code secrets} lists every active one without its value. */
    record RotatedSecretResponse(String secret, List<SecretResponse> secrets) {
    }

    private final EndpointService endpoints;

    EndpointController(EndpointService endpoints) {
        this.endpoints = endpoints;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CreatedEndpointResponse create(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId,
                                   @RequestBody CreateEndpointRequest request) {
        EndpointService.Created created = endpoints.create(tenantId, request.url(), request.eventTypes());
        EndpointRepository.EndpointRow row = created.endpoint();
        return new CreatedEndpointResponse(row.id(), row.url(), row.eventTypes(), row.enabled(), row.createdAt(),
                created.secret().display());
    }

    @GetMapping
    List<EndpointResponse> list(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId) {
        return endpoints.list(tenantId).stream().map(EndpointResponse::of).toList();
    }

    @GetMapping("/{id}")
    EndpointResponse get(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        return EndpointResponse.of(endpoints.get(tenantId, id));
    }

    @PatchMapping("/{id}")
    EndpointResponse update(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id,
                            @RequestBody UpdateEndpointRequest request) {
        return EndpointResponse.of(endpoints.update(tenantId, id,
                new EndpointService.Patch(request.url(), request.eventTypes(), request.enabled())));
    }

    @PostMapping("/{id}/secrets/rotate")
    RotatedSecretResponse rotateSecret(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id,
                                       @RequestBody(required = false) RotateSecretRequest request) {
        EndpointService.Rotated rotated = endpoints.rotateSecret(tenantId, id, request == null ? null : request.graceSeconds());
        return new RotatedSecretResponse(rotated.secret().display(), rotated.active().stream()
                .map(s -> new SecretResponse(s.id(), s.createdAt(), s.expiresAt())).toList());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        endpoints.delete(tenantId, id);
    }
}
