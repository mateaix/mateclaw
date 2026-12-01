package vip.mate.skill.installer;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import vip.mate.skill.installer.model.*;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.service.SkillFileService;
import vip.mate.skill.service.SkillService;
import vip.mate.skill.workspace.SkillWorkspaceEvent;
import vip.mate.skill.workspace.SkillWorkspaceManager;
import org.springframework.context.ApplicationEventPublisher;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Skill 安装核心服务
 * <p>
 * 管理从外部源（GitHub / ClawHub）安装 skill 的完整流程：
 * URL 解析 → bundle 获取 → workspace 落盘 → 数据库注册 → 运行时刷新。
 * <p>
 * 支持异步安装（task_id 轮询模式），参考 MateClaw 实现。
 *
 * @author MateClaw Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SkillInstaller {

    private final BundleResolver bundleResolver;
    private final SkillHubClient skillHubClient;
    private final SkillWorkspaceManager workspaceManager;
    private final SkillService skillService;
    private final SkillFileService skillFileService;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final SkillInstallWorker installWorker;

    private vip.mate.skill.service.SkillEvolutionPolicy evolutionPolicy;

    @Autowired
    public void setEvolutionPolicy(vip.mate.skill.service.SkillEvolutionPolicy policy) {
        this.evolutionPolicy = policy;
    }

    private <T> T executeCreation(Long workspaceId, java.util.function.Supplier<T> commit) {
        if (evolutionPolicy == null) return commit.get(); // standalone non-Spring fixtures
        Long owner = workspaceId != null ? workspaceId : SkillService.DEFAULT_WORKSPACE_ID;
        return evolutionPolicy.executeCreation(owner, commit);
    }

    /** 安装任务追踪 */
    private final ConcurrentHashMap<String, InstallTask> tasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Thread> installThreads = new ConcurrentHashMap<>();

    /**
     * 启动异步安装任务
     */
    public InstallTask startInstall(InstallRequest request) {
        InstallRequest submitted = new InstallRequest();
        org.springframework.beans.BeanUtils.copyProperties(request, submitted);
        String taskId = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        InstallTask task = InstallTask.create(taskId, submitted.getBundleUrl());
        task.setWorkspaceId(submitted.getWorkspaceId());
        tasks.put(taskId, task);

        doInstallAsync(taskId, submitted);
        return task;
    }

    /**
     * 获取安装任务状态
     */
    public InstallTask getTaskStatus(String taskId) {
        return tasks.get(taskId);
    }

    /**
     * 取消安装任务
     */
    public boolean cancelTask(String taskId) {
        InstallTask task = tasks.get(taskId);
        if (task == null) return false;
        synchronized (task) {
            if (!task.requestCancel()) return false;
            Thread worker = installThreads.get(taskId);
            if (worker != null) worker.interrupt();
        }
        log.info("Install task {} cancelled", taskId);
        return true;
    }

    /**
     * RFC-090 §14.5 — user-facing uninstall: logical delete + workspace
     * archive. Re-installing the same name later is supported. For
     * admin-only physical removal, call
     * {@code SkillService.hardDeleteSkill} via {@code DELETE /skills/{id}}.
     */
    public void uninstall(String skillName, Long workspaceId) {
        // Scope the lookup to this workspace (+ builtin) so a same-named skill in
        // another workspace is never picked up (which would wrongly 403 below even
        // though the current workspace has its own skill to uninstall).
        List<SkillEntity> skills = skillService.listSkills(workspaceId);
        SkillEntity target = skills.stream()
                .filter(s -> s.getName().equals(skillName))
                .findFirst()
                .orElse(null);

        if (target != null) {
            // A workspace may only uninstall the skills it owns. Builtin
            // skills are global and rejected by uninstallSkill itself.
            if (!Boolean.TRUE.equals(target.getBuiltin())) {
                long requested = workspaceId != null
                        ? workspaceId : SkillService.DEFAULT_WORKSPACE_ID;
                long owner = target.getWorkspaceId() != null
                        ? target.getWorkspaceId() : SkillService.DEFAULT_WORKSPACE_ID;
                if (owner != requested) {
                    throw new vip.mate.exception.MateClawException("err.common.wrong_workspace", 403,
                            "Skill '" + skillName + "' does not belong to the current workspace");
                }
            }
            skillService.uninstallSkill(target.getId());
        }
        log.info("Uninstalled skill: {}", skillName);
    }

    /**
     * 搜索 ClawHub 市场（委托给 SkillHubClient）
     */
    public List<HubSkillInfo> searchHub(String query, int limit) {
        try {
            return skillHubClient.search(query, limit);
        } catch (Exception e) {
            log.warn("Hub search failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    // ==================== 异步安装流程 ====================

    public CompletableFuture<Void> doInstallAsync(String taskId, InstallRequest request) {
        try {
            return installWorker.run(() -> runInstall(taskId, request));
        } catch (RuntimeException rejected) {
            InstallTask task = tasks.get(taskId);
            if (task != null) task.markFailed("Unable to schedule installation: " + rejected.getMessage());
            return CompletableFuture.failedFuture(rejected);
        }
    }

    private void runInstall(String taskId, InstallRequest request) {
        InstallTask task = tasks.get(taskId);
        if (task == null) return;
        Thread worker = Thread.currentThread();
        synchronized (task) {
            if (!task.tryStart()) return;
            installThreads.put(taskId, worker);
        }

        try {
            if (task.isCancelRequested()) return;
            // 1. 解析 bundle
            SkillBundle bundle = bundleResolver.resolve(request.getBundleUrl(), request.getVersion());
            if (task.isCancelRequested()) return;
            if (bundle == null) {
                task.markFailed("Failed to resolve skill bundle from: " + request.getBundleUrl());
                return;
            }

            if (task.isCancelRequested()) {
                task.markCancelled();
                return;
            }

            // 2. 确定 skill 名称
            String skillName = request.getTargetName() != null ? request.getTargetName() : bundle.name();
            if (skillName == null || skillName.isBlank()) {
                task.markFailed("Cannot determine skill name from bundle");
                return;
            }

            // Fetching stays outside the lock. Dedup and every commit write
            // share the same admission mutex as creators and rollback recovery.
            InstallResult installed = executeCreation(request.getWorkspaceId(), () -> {
                // 3. 检查是否已存在（按工作区隔离：只在本工作区 + builtin 范围内查重，
                //    不同工作区的同名技能可以各自独立安装）
                boolean exists = skillService.listSkills(request.getWorkspaceId()).stream()
                        .anyMatch(s -> s.getName().equals(skillName));
                if (exists && !Boolean.TRUE.equals(request.getOverwrite())) {
                    task.markFailed("Skill '" + skillName + "' already exists. Set overwrite=true to replace.");
                    return null;
                }

                if (task.isCancelRequested()) {
                    task.markCancelled();
                    return null;
                }

                if (!task.beginCommit()) return null;

                // Register first so new-package rollback captures the real pre-install projection.
                SkillEntity skillEntity = upsertSkillRow(bundle, skillName, exists,
                        Boolean.TRUE.equals(request.getEnable()), request.getWorkspaceId());
                workspaceManager.initWorkspace(skillName, bundle.content(), exists, request.getWorkspaceId());

                // 6. Persist bundle files: DB is canonical, FS is the materialized cache.
                //    Empty-bundle guard protects both sides from a malformed bundle
                //    silently wiping pre-existing scripts/references.
                boolean force = Boolean.TRUE.equals(request.getForcePrune());
                persistBundleFiles(skillEntity, bundle, force, "url", request.getWorkspaceId());

                // 7. Publish event for runtime refresh / sibling-node materialization.
                eventPublisher.publishEvent(new SkillWorkspaceEvent(
                        skillName, SkillWorkspaceEvent.Type.INSTALLED,
                        workspaceManager.resolveConventionPath(skillName, request.getWorkspaceId())));

                return InstallResult.builder()
                        .name(skillName)
                        .enabled(Boolean.TRUE.equals(request.getEnable()))
                        .sourceUrl(bundle.sourceUrl())
                        .sourceType(bundle.sourceType())
                        .build();

            });
            if (installed == null) return;
            task.markCompleted(installed);

            log.info("Skill '{}' installed successfully from {}", skillName, bundle.sourceUrl());

        } catch (Exception e) {
            if (!task.isCancelRequested()) {
                log.error("Install task {} failed: {}", taskId, e.getMessage(), e);
                task.markFailed(e.getMessage());
            }
        } finally {
            synchronized (task) { installThreads.remove(taskId, worker); }
        }
    }

    /**
     * 同步安装 SkillBundle（用于 ZIP 上传等本地解析场景，无需异步任务）
     *
     * @return 安装结果 Map（skillId, name, version, filesCount）
     */
    public Map<String, Object> installFromBundle(SkillBundle bundle, boolean enable, boolean overwrite,
                                                  String targetName, Long workspaceId) {
        String skillName = (targetName != null && !targetName.isBlank()) ? targetName : bundle.name();
        if (skillName == null || skillName.isBlank()) {
            throw new vip.mate.exception.MateClawException("err.skill.name_required", "Cannot determine skill name from bundle");
        }

        return executeCreation(workspaceId, () -> {
            // Workspace-scoped dedup: same-named skills in different workspaces coexist.
            boolean exists = skillService.listSkills(workspaceId).stream()
                    .anyMatch(s -> s.getName().equals(skillName));
            if (exists && !overwrite) {
                throw new vip.mate.exception.MateClawException("err.skill.name_exists",
                        "Skill '" + skillName + "' already exists. Enable overwrite to replace.");
            }

            // New-package compensation must be captured before the first filesystem write.
            SkillEntity skillEntity = upsertSkillRow(bundle, skillName, exists, enable, workspaceId);
            workspaceManager.initWorkspace(skillName, bundle.content(), exists, workspaceId);

            // DB-canonical, FS-cache. Empty-bundle guard on both sides.
            persistBundleFiles(skillEntity, bundle, false, "zip", workspaceId);

            eventPublisher.publishEvent(new SkillWorkspaceEvent(
                    skillName, SkillWorkspaceEvent.Type.INSTALLED,
                    workspaceManager.resolveConventionPath(skillName, workspaceId)));

            int filesCount = (bundle.references() != null ? bundle.references().size() : 0)
                    + (bundle.scripts() != null ? bundle.scripts().size() : 0) + 1;

            log.info("Skill '{}' installed from ZIP (v{}, {} files)", skillName, bundle.version(), filesCount);

            return Map.of(
                    "skillId", skillEntity.getId(),
                    "name", skillName,
                    "version", bundle.version() != null ? bundle.version() : "",
                    "filesCount", filesCount
            );
        });
    }

    /**
     * Insert or update the {@code mate_skill} row from a bundle. Returns the
     * persisted entity so callers have its id for downstream file writes.
     *
     * <p>{@code workspaceId} is stamped only on the insert path — an
     * existing skill keeps its current owning workspace so a re-install
     * never silently migrates a skill between workspaces.
     */
    private SkillEntity upsertSkillRow(SkillBundle bundle, String skillName, boolean exists,
                                       boolean enable, Long workspaceId) {
        SkillEntity skillEntity;
        if (exists) {
            // Locate the row to update within THIS workspace (+ builtin), so a
            // reinstall never grabs a same-named skill owned by another workspace.
            skillEntity = skillService.listSkills(workspaceId).stream()
                    .filter(s -> s.getName().equals(skillName))
                    .findFirst().orElseThrow();
            skillEntity.setSkillContent(bundle.content());
            skillEntity.setDescription(bundle.description());
            skillEntity.setVersion(bundle.version());
            skillEntity.setAuthor(bundle.author());
            skillEntity.setIcon(bundle.icon());
            skillEntity.setConfigJson(buildConfigJson(bundle));
            if (enable) skillEntity.setEnabled(true);
            skillService.updateSkill(skillEntity);
        } else {
            skillEntity = new SkillEntity();
            skillEntity.setName(skillName);
            skillEntity.setDescription(bundle.description());
            skillEntity.setSkillType("dynamic");
            skillEntity.setVersion(bundle.version());
            skillEntity.setAuthor(bundle.author());
            skillEntity.setIcon(bundle.icon());
            skillEntity.setSkillContent(bundle.content());
            skillEntity.setConfigJson(buildConfigJson(bundle));
            skillEntity.setEnabled(enable);
            skillEntity.setWorkspaceId(workspaceId);
            skillService.createSkill(skillEntity);
        }
        return skillEntity;
    }

    /**
     * Write bundle files to both DB (canonical) and FS (cache) using the
     * same prefixed-key map. Logs a single combined summary so multi-instance
     * deployments can see what each node persisted vs preserved.
     */
    private void persistBundleFiles(SkillEntity skillEntity, SkillBundle bundle, boolean force, String origin,
                                    Long workspaceId) {
        Map<String, byte[]> combined = bundle.allFiles();
        var dbApply = skillFileService.applyBundleBytes(skillEntity.getId(), combined, force);
        var fsApply = workspaceManager.applyBundleBytes(skillEntity.getName(), combined, force, workspaceId);

        log.info("Persisted bundle for '{}' ({}): db(write={}, prune={}, preservedScripts={}, preservedRefs={}) " +
                        "fs(refs write={}, prune={}, preserved={} | scripts write={}, prune={}, preserved={})",
                skillEntity.getName(), origin,
                dbApply.rowsWritten(), dbApply.rowsPruned(),
                dbApply.scriptsPreservedDueToEmptyBundle(), dbApply.referencesPreservedDueToEmptyBundle(),
                fsApply.referencesWritten(), fsApply.referencesPruned(), fsApply.referencesPreservedDueToEmptyBundle(),
                fsApply.scriptsWritten(), fsApply.scriptsPruned(), fsApply.scriptsPreservedDueToEmptyBundle());
    }

    // ==================== 工具方法 ====================

    private String buildConfigJson(SkillBundle bundle) {
        try {
            Map<String, Object> config = new LinkedHashMap<>();
            config.put("upstream", bundle.sourceType());
            config.put("entryFile", "SKILL.md");

            Map<String, Object> source = new LinkedHashMap<>();
            source.put("type", bundle.sourceType());
            source.put("url", bundle.sourceUrl());
            source.put("installedAt", LocalDateTime.now().toString());
            source.put("installedVersion", bundle.version());
            config.put("source", source);

            return objectMapper.writeValueAsString(config);
        } catch (Exception e) {
            return "{\"upstream\":\"" + bundle.sourceType() + "\"}";
        }
    }

}
