package dev.adityaraj.steadyflow.webhook.auth;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /v1/api-keys} (F-19): the calling tenant's own keys. Responses never contain a secret, except once on create. */
@RestController
@RequestMapping("/v1/api-keys")
@ConditionalOnRole(Role.API)
class ApiKeyController {

    /** The body is optional; without one the key never expires. */
    record CreateKeyRequest(Instant expiresAt) {
    }

    record KeyResponse(UUID id, String keyPrefix, String status, Instant createdAt, Instant expiresAt,
                       Instant revokedAt, Instant lastUsedAt) {
        static KeyResponse of(ApiKeyRepository.KeyRow row) {
            return new KeyResponse(row.id(), ApiKeys.publicPart(row.keyId()), row.status(), row.createdAt(),
                    row.expiresAt(), row.revokedAt(), row.lastUsedAt());
        }
    }

    record CreatedKeyResponse(UUID id, String keyPrefix, Instant createdAt, Instant expiresAt, String apiKey) {
        static CreatedKeyResponse of(ApiKeyService.Created created) {
            ApiKeyRepository.KeyRow row = created.key();
            return new CreatedKeyResponse(row.id(), ApiKeys.publicPart(row.keyId()), row.createdAt(), row.expiresAt(),
                    created.apiKey());
        }
    }

    private final ApiKeyService keys;

    ApiKeyController(ApiKeyService keys) {
        this.keys = keys;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CreatedKeyResponse create(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId,
                              @RequestBody(required = false) CreateKeyRequest request) {
        return CreatedKeyResponse.of(keys.create(tenantId, request == null ? null : request.expiresAt()));
    }

    @GetMapping
    List<KeyResponse> list(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId) {
        return keys.list(tenantId).stream().map(KeyResponse::of).toList();
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@RequestAttribute(ApiKeyFilter.TENANT_ID) UUID tenantId, @PathVariable UUID id) {
        keys.revoke(tenantId, id);
    }
}
