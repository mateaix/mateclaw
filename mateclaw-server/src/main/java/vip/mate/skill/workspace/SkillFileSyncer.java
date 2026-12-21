package vip.mate.skill.workspace;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.model.SkillFileEntity;
import vip.mate.skill.service.SkillFileService;
import vip.mate.skill.service.SkillService;
import vip.mate.skill.workspace.bundle.ClasspathBundleSource;
import vip.mate.skill.workspace.bundle.SkillBundleFiles;
import vip.mate.skill.workspace.bundle.SkillBundleSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mirrors canonical {@code mate_skill_file} rows down to each node's local
 * workspace cache so {@code scripts/}, {@code references/} and
 * {@code templates/} files exist on disk wherever the skill might run.
 *
 * <p>Also runs a one-time backfill: for any skill that has on-disk files
 * but no DB rows (typically pre-V112 installs), the local files are read
 * up into the DB so the canonical store catches up to reality. Builtin
 * skills with neither DB rows nor on-disk files fall back to re-reading
 * the classpath bundle. Backfill is content-hash idempotent and safe to
 * invoke repeatedly.
 *
 * <p>Triggered:
 * <ul>
 *   <li>At startup, after the bundled-skill syncer (see
 *       {@link SkillWorkspaceBootstrapRunner}).</li>
 *   <li>On-demand via the admin endpoint {@code POST /api/v1/skills/{id}/sync-files}.</li>
 * </ul>
 *
 * @author MateClaw Team
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SkillFileSyncer {

    private final SkillService skillService;
    private final SkillFileService skillFileService;
    private final SkillWorkspaceManager workspaceManager;
    private final SkillWorkspaceProperties workspaceProperties;

    @Autowired
    private vip.mate.skill.service.SkillEvolutionPolicy evolutionPolicy;

    /** Aggregate counters for one full sync pass. */
    public record SyncReport(int skillsConsidered,
                             int skillsBackfilled,
                             int filesMaterialized,
                             int filesAlreadyCurrent,
                             int filesBackfilledFromDisk) {}

    /** Sync every active skill once. Idempotent. */
    public SyncReport syncAll() {
        List<SkillEntity> skills = skillService.listSkills();
        int considered = 0;
        int backfilled = 0;
        int materialized = 0;
        int current = 0;
        int diskBackfilled = 0;

        for (SkillEntity skill : skills) {
            if (skill.getId() == null || skill.getName() == null) continue;
            considered++;
            var per = syncOne(skill);
            materialized += per.filesMaterialized();
            current += per.filesAlreadyCurrent();
            diskBackfilled += per.filesBackfilledFromDisk();
            if (per.didBackfillFromDisk()) backfilled++;
        }

        if (considered > 0) {
            log.info("SkillFileSyncer pass: skills={}, materialized={}, current={}, " +
                            "backfilledFromDisk(skills={}, files={})",
                    considered, materialized, current, backfilled, diskBackfilled);
        }
        return new SyncReport(considered, backfilled, materialized, current, diskBackfilled);
    }

    /** Per-skill sync outcome. */
    public record PerSkillReport(int filesMaterialized,
                                 int filesAlreadyCurrent,
                                 int filesBackfilledFromDisk,
                                 boolean didBackfillFromDisk) {}

    /**
     * Sync a single skill: backfill DB from FS if DB is empty and FS has
     * files, then materialize DB rows down to FS so any missing/stale files
     * are restored.
     */
    public PerSkillReport syncOne(SkillEntity skill) {
        Path workspaceDir = workspaceManager.resolveConventionPath(skill.getName(), skill.getWorkspaceId());
        List<SkillFileEntity> dbFiles = skillFileService.listBySkillId(skill.getId());

        boolean didBackfill = false;
        int backfilled = 0;
        if (dbFiles.isEmpty()) {
            backfilled = evolutionPolicy != null
                    ? evolutionPolicy.executeDiskIngest(skill.getId(), fresh -> backfillFromDiskIfNeeded(fresh, workspaceDir), fresh -> 0)
                    : Boolean.TRUE.equals(skill.getLocked()) ? 0 : backfillFromDiskIfNeeded(skill, workspaceDir);
            if (backfilled == 0 && Boolean.TRUE.equals(skill.getBuiltin())) {
                backfilled = backfillFromClasspathIfNeeded(skill);
            }
            if (backfilled > 0) {
                didBackfill = true;
                dbFiles = skillFileService.listBySkillId(skill.getId());
            }
        }

        int materialized = 0;
        int alreadyCurrent = 0;
        for (SkillFileEntity row : dbFiles) {
            switch (materializeOne(workspaceDir, row, skill)) {
                case WROTE -> materialized++;
                case CURRENT -> alreadyCurrent++;
                case SKIPPED -> {
                    /* unsafe path / IO failure already logged */
                }
            }
        }

        return new PerSkillReport(materialized, alreadyCurrent, backfilled, didBackfill);
    }

    /**
     * Backfills builtin skill bundle files from the classpath when both the
     * DB and the local workspace are empty — the state left behind by an
     * install whose jar shipped without {@code scripts/}/{@code references/}.
     */
    private int backfillFromClasspathIfNeeded(SkillEntity skill) {
        String bundledPath = workspaceProperties.getBundledSkillsPath();
        if (bundledPath == null || bundledPath.isBlank()) return 0;

        ResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        SkillBundleSource source = new ClasspathBundleSource(resolver,
                bundledPath + "/" + skill.getName());

        Map<String, byte[]> ingested;
        try {
            ingested = SkillBundleFiles.readDbEligibleBytes(source);
        } catch (IOException e) {
            log.warn("Failed to backfill builtin skill '{}' from classpath: {}", skill.getName(), e.getMessage());
            return 0;
        }
        if (ingested.isEmpty()) return 0;

        skillFileService.applyBundleBytes(skill.getId(), ingested, false);
        log.info("Backfilled {} bundle file(s) from classpath into mate_skill_file for builtin skill '{}' (id={})",
                ingested.size(), skill.getName(), skill.getId());
        return ingested.size();
    }

    /** Materialize only the uploaded row; folder uploads must not re-read the full bundle per file. */
    public boolean syncFile(SkillEntity skill, SkillFileEntity row) {
        Path workspace = workspaceManager.resolveConventionPath(skill.getName(), skill.getWorkspaceId());
        return materializeOne(workspace, row, null) != MaterializeOutcome.SKIPPED;
    }

    private boolean matchesBundle(String name, String relative, byte[] bytes) throws IOException {
        String resource = "/" + workspaceProperties.getBundledSkillsPath() + "/" + name + "/" + relative;
        try (var stream = getClass().getResourceAsStream(resource)) {
            return stream != null && Arrays.equals(stream.readAllBytes(), bytes);
        }
    }

    private enum MaterializeOutcome { WROTE, CURRENT, SKIPPED }

    private MaterializeOutcome materializeOne(Path workspaceDir, SkillFileEntity row, SkillEntity startupSkill) {
        String relative = row.getFilePath();
        if (relative == null || relative.isBlank()) return MaterializeOutcome.SKIPPED;
        if (!SkillBundleFiles.isDbEligible(relative)) {
            log.warn("Skipping skill_file row {} — path outside the DB-persisted buckets ({}): {}",
                    row.getId(), SkillBundleFiles.DB_BUCKET_PREFIXES, relative);
            return MaterializeOutcome.SKIPPED;
        }
        if (relative.contains("..")) {
            log.warn("Skipping skill_file row {} — suspicious path: {}", row.getId(), relative);
            return MaterializeOutcome.SKIPPED;
        }

        Path target = workspaceDir.resolve(relative).normalize();
        if (!target.startsWith(workspaceDir.normalize())) {
            log.warn("Skipping skill_file row {} — escapes workspace: {}", row.getId(), relative);
            return MaterializeOutcome.SKIPPED;
        }

        try {
            // Do not follow links created by a skill script outside its workspace.
            for (Path part = target; part != null && part.startsWith(workspaceDir); part = part.getParent()) {
                if (Files.isSymbolicLink(part)) return MaterializeOutcome.SKIPPED;
            }
            byte[] content = row.contentBytes();
            if (Files.exists(target)) {
                byte[] onDisk = Files.readAllBytes(target);
                if (SkillFileService.sha256Hex(onDisk).equals(row.getSha256())) {
                    return MaterializeOutcome.CURRENT;
                }
                if (startupSkill != null && BundledDependencyRepair.targeted(startupSkill.getName(), relative)
                        && (!BundledDependencyRepair.canRepair(startupSkill)
                        || (!BundledDependencyRepair.original(startupSkill.getName(), relative, onDisk)
                            && !matchesBundle(startupSkill.getName(), relative, onDisk)))) {
                    return MaterializeOutcome.SKIPPED;
                }
            }
            Files.createDirectories(target.getParent());
            Files.write(target, content);
            return MaterializeOutcome.WROTE;
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Failed to materialize skill_file {} → {}: {}", row.getId(), target, e.getMessage());
            return MaterializeOutcome.SKIPPED;
        }
    }

    /**
     * One-time ingestion of pre-V112 on-disk files into the canonical
     * {@code mate_skill_file} table. Only runs when the skill has zero
     * file rows; subsequent installs go through the installer's normal
     * write-to-both-stores path.
     */
    private int backfillFromDiskIfNeeded(SkillEntity skill, Path workspaceDir) {
        if (!Files.exists(workspaceDir) || !Files.isDirectory(workspaceDir)) return 0;

        List<Path> roots = new ArrayList<>(SkillBundleFiles.DB_BUCKET_PREFIXES.size());
        for (String prefix : SkillBundleFiles.DB_BUCKET_PREFIXES) {
            Path root = workspaceDir.resolve(prefix.substring(0, prefix.length() - 1));
            if (Files.isDirectory(root)) roots.add(root);
        }
        if (roots.isEmpty()) return 0;

        Map<String, byte[]> ingested = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (Path root : roots) {
            String prefix = workspaceDir.relativize(root).toString().replace('\\', '/') + "/";
            try (var stream = Files.walk(root)) {
                List<Path> files = stream.filter(Files::isRegularFile).toList();
                for (Path f : files) {
                    String relative = workspaceDir.relativize(f).toString().replace('\\', '/');
                    if (!relative.startsWith(prefix)) continue;
                    if (!seen.add(relative)) continue;
                    try {
                        byte[] content = Files.readAllBytes(f);
                        ingested.put(relative, content);
                    } catch (IOException e) {
                        log.warn("Backfill skipped {} (read failed: {})", f, e.getMessage());
                    }
                }
            } catch (IOException e) {
                log.warn("Backfill walk failed for {}: {}", root, e.getMessage());
            }
        }

        if (ingested.isEmpty()) return 0;
        skillFileService.applyBundleBytes(skill.getId(), ingested, false);
        log.info("Backfilled {} bundle file(s) into mate_skill_file for skill '{}' (id={})",
                ingested.size(), skill.getName(), skill.getId());

        // Touch the workspace event so other observers (e.g. runtime cache) refresh.
        // Use a synthetic event type — INSTALLED is the closest existing match.
        skill.setUpdateTime(LocalDateTime.now());
        return ingested.size();
    }
}
