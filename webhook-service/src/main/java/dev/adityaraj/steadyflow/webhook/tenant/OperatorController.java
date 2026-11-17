package dev.adityaraj.steadyflow.webhook.tenant;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import dev.adityaraj.steadyflow.webhook.config.ConditionalOnRole;
import dev.adityaraj.steadyflow.webhook.config.Role;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Operator API (F-22), authenticated by the operator key in {@code ApiKeyFilter}. */
@RestController
@RequestMapping("/admin/v1/tenants")
@ConditionalOnRole(Role.API)
class OperatorController {

    record CreateTenantRequest(String name) {
    }

    record TenantResponse(UUID id, String name, String status, Instant createdAt) {
        static TenantResponse of(TenantRepository.TenantRow row) {
            return new TenantResponse(row.id(), row.name(), row.status(), row.createdAt());
        }
    }

    record CreatedTenantResponse(TenantResponse tenant, String apiKey) {
    }

    private final TenantService tenants;

    OperatorController(TenantService tenants) {
        this.tenants = tenants;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CreatedTenantResponse create(@RequestBody CreateTenantRequest request) {
        TenantService.Created created = tenants.create(request.name());
        return new CreatedTenantResponse(TenantResponse.of(created.tenant()), created.apiKey());
    }

    @GetMapping
    List<TenantResponse> list() {
        return tenants.list().stream().map(TenantResponse::of).toList();
    }
}
