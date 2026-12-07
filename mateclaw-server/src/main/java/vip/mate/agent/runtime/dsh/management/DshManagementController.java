package vip.mate.agent.runtime.dsh.management;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.agent.runtime.dsh.DshProcessSupervisor;
import vip.mate.common.result.R;
import vip.mate.workspace.core.annotation.RequireGlobalAdmin;

import java.io.IOException;
import java.util.concurrent.TimeoutException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Tag(name = "DeepSeek Harness Runtime Management")
@RestController
@RequestMapping("/api/v1/admin/dsh")
public class DshManagementController {
    private final DshManagementService managementService;
    private final DshUpgradeService upgrades;
    private final DshProcessSupervisor processSupervisor;

    private final DshManagementPolicy policy;
    private final DshCatalogRefreshService refresh;

    @Autowired
    public DshManagementController(DshManagementService managementService, DshUpgradeService upgrades,
                                   DshProcessSupervisor processSupervisor, DshManagementPolicy policy,
                                   DshCatalogRefreshService refresh) {
        this.managementService = managementService;
        this.upgrades = upgrades;
        this.processSupervisor = processSupervisor;
        this.policy = policy;
        this.refresh = refresh;
    }

    public DshManagementController(DshManagementService managementService, DshUpgradeService upgrades,
                                   DshProcessSupervisor processSupervisor) {
        this(managementService, upgrades, processSupervisor, null, null);
    }

    public record UpgradeRequest(String targetVersion, String expectedRevision, String idempotencyKey) {}
    public record RollbackRequest(String expectedRevision, String idempotencyKey) {}
    public record VersionRequest(String version) {}
    public record DiagnosticsRequest(String targetVersion) {}

    @GetMapping("/status")
    @RequireGlobalAdmin
    public R<Map<String, Object>> status() {
        Map<String, Object> status = new LinkedHashMap<>(managementService.status());
        status.putAll(upgrades.status());
        status.put("containment", processSupervisor.status());
        if (refresh != null) status.put("catalogRefresh", refresh.status(true));
        return R.ok(status);
    }

    @PutMapping("/config")
    @RequireGlobalAdmin
    public R<Map<String, Object>> saveConfig(@RequestBody Map<String, String> values) {
        return R.ok(managementService.saveConfig(values));
    }

    @Operation(summary = "Install or upgrade the selected exact DSH release")
    @PostMapping("/install")
    @RequireGlobalAdmin
    public R<Map<String, String>> install(@RequestBody(required = false) UpgradeRequest request) {
        if (request == null) return R.ok(upgrades.upgrade(upgrades.recommendedVersion(),
                (String) upgrades.status().get("configRevision"), UUID.randomUUID().toString()));
        return upgrade(request);
    }

    /** Retain the former Java entry point as well as empty-body HTTP clients. */
    public R<Map<String, String>> install() { return install(null); }

    @PostMapping("/diagnostics")
    @RequireGlobalAdmin
    public R<DshInstallDiagnostics.Report> diagnostics(@RequestBody DiagnosticsRequest request) {
        return R.ok(upgrades.diagnostics(request.targetVersion()));
    }

    @GetMapping("/catalog")
    @RequireGlobalAdmin
    public R<Map<String, Object>> catalog() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("catalog", upgrades.releases());
        result.put("recommendedVersion", upgrades.recommendedVersion());
        if (refresh != null) result.put("refresh", refresh.status(true));
        return R.ok(result);
    }

    @PostMapping("/catalog/refresh")
    @RequireGlobalAdmin
    public R<Map<String, Object>> refreshCatalog() { return R.ok(refresh.refresh()); }

    @GetMapping("/policy")
    @RequireGlobalAdmin
    public R<DshManagementPolicy.Values> policy() { return R.ok(policy.values()); }

    @PutMapping("/policy")
    @RequireGlobalAdmin
    public R<DshManagementPolicy.Values> savePolicy(@RequestBody DshManagementPolicy.Values values) {
        return R.ok(policy.update(values));
    }

    @PostMapping("/catalog/versions")
    @RequireGlobalAdmin
    public R<DshReleaseCatalog.Release> addVersion(@RequestBody VersionRequest request) throws Exception {
        return R.ok(upgrades.addVersion(request.version()));
    }

    @GetMapping("/upgrades")
    @RequireGlobalAdmin
    public R<List<Map<String, String>>> history() { return R.ok(upgrades.history()); }

    @PostMapping("/upgrades")
    @RequireGlobalAdmin
    public R<Map<String, String>> upgrade(@RequestBody UpgradeRequest request) {
        return R.ok(upgrades.upgrade(request.targetVersion(), request.expectedRevision(), request.idempotencyKey()));
    }

    @GetMapping("/upgrades/{id}")
    @RequireGlobalAdmin
    public R<Map<String, String>> operation(@PathVariable String id) { return R.ok(upgrades.operation(id)); }

    @PostMapping("/upgrades/{id}/rollback")
    @RequireGlobalAdmin
    public R<Map<String, String>> rollback(@PathVariable String id, @RequestBody RollbackRequest request) {
        return R.ok(upgrades.rollback(id, request.expectedRevision(), request.idempotencyKey()));
    }

    @PostMapping("/test-task")
    @RequireGlobalAdmin
    public R<Map<String, Object>> testTask() { return R.ok(managementService.testTask()); }

    @PostMapping("/verify")
    @RequireGlobalAdmin
    public R<Map<String, Object>> verify() { return R.ok(managementService.verify()); }

    @PostMapping("/test-connection")
    @RequireGlobalAdmin
    public R<Map<String, Object>> testConnection() { return R.ok(managementService.testConnection()); }

    @PostMapping("/enable")
    @RequireGlobalAdmin
    public R<Map<String, Object>> enable() { return R.ok(managementService.enable()); }

    @PostMapping("/disable")
    @RequireGlobalAdmin
    public R<Map<String, Object>> disable() { return R.ok(managementService.disable()); }
    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class, IOException.class, TimeoutException.class})
    public ResponseEntity<R<Void>> managementFailure(Exception error) {
        DshManagementErrors.Failure failure = DshManagementErrors.from(error);
        return ResponseEntity.status(failure.status()).body(R.fail(failure.status(), failure.message()));
    }

}
