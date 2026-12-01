package vip.mate.skill.workspace;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.ByteBuffer;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Skill 工作区管理器
 * <p>
 * 遵循 Maven Local Repository 模式：{root}/{skillName}/ 约定子目录。
 * 负责工作区的路径解析、初始化、归档、导出和状态查询。
 *
 * @author MateClaw Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SkillWorkspaceManager {

    private final SkillWorkspaceProperties properties;
    private final ApplicationEventPublisher eventPublisher;

    private static final DateTimeFormatter ARCHIVE_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    // ==================== 路径解析 ====================

    /**
     * 获取工作区根目录（确保存在）
     */
    public Path getWorkspaceRoot() {
        Path root = Paths.get(properties.getRoot());
        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            log.warn("Failed to create workspace root {}: {}", root, e.getMessage());
        }
        return root;
    }

    /**
     * Resolve the conventional skill workspace path:
     * {@code {root}/{workspaceId}/{sanitizedName}}.
     * <p>
     * Scoping the path by {@code workspaceId} keeps same-named skills in different
     * workspaces on disjoint disk directories, so they no longer share a workspace
     * directory, overwrite each other, or cross script execution between tenants.
     * A {@code null} workspaceId falls back to workspace {@code 1} (the default
     * workspace) — this is a defensive fallback only; real call sites must pass the
     * skill's true owning workspace.
     * <p>
     * Deterministic in {@code (skillName, workspaceId)} alone (no filesystem-state
     * dependency). The non-ASCII collision fixed in #254 comes from
     * {@link #sanitizeNameForFs} preserving Unicode letters/digits, so distinct names
     * already map to distinct directories. No {@code -hash} suffix is appended: skill
     * names are charset-constrained, so two names sanitizing to the same string is not
     * a real case.
     */
    public Path resolveConventionPath(String skillName, Long workspaceId) {
        return workspaceScopedRoot(workspaceId).resolve(sanitizeNameForFs(skillName));
    }

    /**
     * Per-workspace root: {@code {root}/{workspaceId}}. A {@code null} workspaceId
     * maps to workspace {@code 1} so a missing scope never resolves to the bare root
     * (which would reintroduce the cross-workspace collision this scheme prevents).
     */
    private Path workspaceScopedRoot(Long workspaceId) {
        return getWorkspaceRoot().resolve(String.valueOf(workspaceId == null ? 1L : workspaceId));
    }

    /**
     * Sanitize a skill name into a filesystem-safe directory segment.
     * <p>
     * Keeps the same charset as the legacy {@code [a-zA-Z0-9_.-]} rule but additionally
     * preserves Unicode letters/digits ({@code \p{L}\p{N}}), so non-ASCII names no longer
     * collapse to underscores and collide (#254). Everything else — path separators,
     * control characters, whitespace — becomes {@code _}. Hyphens are kept (not folded to
     * {@code _}) so existing kebab-case skill paths (e.g. {@code browser-cdp}) are unchanged
     * across upgrades; only the Unicode handling differs from the legacy behavior.
     */
    private String sanitizeNameForFs(String name) {
        if (name == null || name.isBlank()) {
            return "unnamed";
        }
        String cleaned = name.strip().replaceAll("[^\\p{L}\\p{N}_.\\-]", "_");
        return cleaned.isEmpty() ? "unnamed" : cleaned;
    }

    /**
     * 智能解析 skill 工作区路径（三级优先级）：
     * <ol>
     *   <li>configuredDir（显式配置的 skillDir）</li>
     *   <li>{root}/{skillName}/（约定路径，目录存在时）</li>
     *   <li>null（无目录，回退数据库）</li>
     * </ol>
     */
    public Path resolveEffectivePath(String skillName, String configuredDir, Long workspaceId) {
        // 1. 显式配置
        if (configuredDir != null && !configuredDir.isBlank()) {
            Path explicit = Paths.get(configuredDir);
            if (Files.exists(explicit) && Files.isDirectory(explicit)) {
                return explicit;
            }
        }
        // 2. 约定路径
        Path convention = resolveConventionPath(skillName, workspaceId);
        if (Files.exists(convention) && Files.isDirectory(convention)) {
            return convention;
        }
        // 3. 无目录
        return null;
    }

    /**
     * 检查约定路径的 workspace 是否存在
     */
    public boolean conventionWorkspaceExists(String skillName, Long workspaceId) {
        Path convention = resolveConventionPath(skillName, workspaceId);
        return Files.exists(convention) && Files.isDirectory(convention);
    }

    /**
     * One-time layout migration: the legacy scheme stored every skill flat at
     * {@code {root}/{name}}; the workspace-scoped scheme stores it at
     * {@code {root}/{workspaceId}/{name}}. Move a pre-existing flat directory
     * into its scoped location so the skill's scripts/references survive the
     * scheme change instead of being silently orphaned (the runtime would
     * otherwise fall back to DB content and lose on-disk-only files).
     *
     * <p>Idempotent and safe to run on every startup:
     * <ul>
     *   <li>no-op if the flat directory is absent (already migrated, or new install);</li>
     *   <li>no-op if the scoped target already exists (never overwrites);</li>
     *   <li>skips anything without a top-level {@code SKILL.md} so a workspace-scoped
     *       root like {@code {root}/1} (whose children are skills, not a skill itself)
     *       is never mistaken for a legacy flat skill directory.</li>
     * </ul>
     *
     * @return {@code true} only when a move actually happened.
     */
    public boolean migrateLegacyFlatDir(String skillName, Long workspaceId) {
        Path legacy = getWorkspaceRoot().resolve(sanitizeNameForFs(skillName));
        Path scoped = resolveConventionPath(skillName, workspaceId);
        if (legacy.equals(scoped)) {
            return false; // scoped always adds a {workspaceId} segment; defensive only
        }
        if (!Files.isDirectory(legacy) || !Files.exists(legacy.resolve("SKILL.md"))) {
            return false; // absent, or not a real flat skill workspace
        }
        if (Files.exists(scoped)) {
            return false; // already migrated / target present — never overwrite
        }
        try {
            Files.createDirectories(scoped.getParent());
            Files.move(legacy, scoped, StandardCopyOption.ATOMIC_MOVE);
            log.info("Migrated legacy skill workspace {} -> {}", legacy, scoped);
            return true;
        } catch (IOException e) {
            log.warn("Failed to migrate legacy skill workspace {} -> {}: {}", legacy, scoped, e.getMessage());
            return false;
        }
    }

    // ==================== 生命周期操作 ====================

    /**
     * 初始化 skill 工作区目录（兼容旧调用：overwrite=false）
     *
     * @param skillName      skill 名称
     * @param initialContent SKILL.md 初始内容（可为 null）
     * @return 创建的工作区路径
     */
    public Path initWorkspace(String skillName, String initialContent, Long workspaceId) {
        return initWorkspace(skillName, initialContent, false, workspaceId);
    }

    /**
     * 初始化 skill 工作区目录
     *
     * @param skillName      skill 名称
     * @param initialContent SKILL.md 初始内容（可为 null）
     * @param overwrite      true 时无条件覆写 SKILL.md（用于重装 / 导出场景），
     *                       false 时仅在 SKILL.md 不存在时写入（用于首次创建）
     * @return 创建的工作区路径
     */
    public Path initWorkspace(String skillName, String initialContent, boolean overwrite, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        try {
            Files.createDirectories(workspaceDir);
            Files.createDirectories(workspaceDir.resolve("references"));
            Files.createDirectories(workspaceDir.resolve("scripts"));

            Path skillMd = workspaceDir.resolve("SKILL.md");
            String content = (initialContent != null && !initialContent.isBlank())
                    ? initialContent
                    : buildDefaultSkillMd(skillName);
            if (overwrite) {
                Files.writeString(skillMd, content);
            } else {
                // 原子创建，避免并发上传时的 TOCTOU 竞态
                try {
                    Files.writeString(skillMd, content, StandardOpenOption.CREATE_NEW);
                } catch (FileAlreadyExistsException e) {
                    // 另一线程已创建，跳过写入
                }
            }

            log.info("Initialized skill workspace: {} (overwrite={})", workspaceDir, overwrite);
            eventPublisher.publishEvent(new SkillWorkspaceEvent(skillName, SkillWorkspaceEvent.Type.CREATED, workspaceDir));
            return workspaceDir;
        } catch (IOException e) {
            log.warn("Failed to initialize workspace for skill '{}': {}", skillName, e.getMessage());
            return null;
        }
    }

    /**
     * RFC-090 §14.5 — physically remove the workspace directory. Used
     * by hard-delete only; uninstall still calls
     * {@link #archiveWorkspace} so users can recover by re-installing.
     */
    public void purgeWorkspace(String skillName, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        if (!Files.exists(workspaceDir)) return;
        try {
            // Walk and delete bottom-up so non-empty dirs go away too.
            try (var stream = Files.walk(workspaceDir)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        /* leave partial cleanup; best effort */
                    }
                });
            }
            log.info("Purged skill workspace: {}", workspaceDir);
            eventPublisher.publishEvent(new SkillWorkspaceEvent(skillName,
                    SkillWorkspaceEvent.Type.ARCHIVED, workspaceDir));
        } catch (IOException e) {
            log.warn("Failed to purge workspace for skill '{}': {}", skillName, e.getMessage());
        }
    }

    /**
     * Tri-state outcome of {@link #archiveWorkspace}. {@code MISSING} is a
     * commit-safe no-op — the runtime accepts skills that live only in
     * {@code mate_skill.skill_content} with no convention workspace — while
     * {@code FAILED} is a real error callers requiring atomicity must honor.
     */
    public enum ArchiveResult {
        /** Workspace directory existed and was moved to {@code .archived/}. */
        MOVED,
        /** No convention workspace directory — commit-safe no-op. */
        MISSING,
        /** Workspace existed but the move failed (IOException). */
        FAILED
    }

    /** Symmetric tri-state outcome of {@link #restoreWorkspace}. */
    public enum RestoreResult {
        /** Archive directory existed and was moved back into place. */
        MOVED,
        /** No archive directory found — DB-only skill or nothing to restore. */
        MISSING,
        /** Archive directory existed but the move-back failed (IOException). */
        FAILED
    }

    /**
     * Move {@code {root}/{workspaceId}/{name}/} to
     * {@code {root}/{workspaceId}/.archived/{name}-{ts}/}.
     *
     * <p>Returns {@link ArchiveResult#MISSING} when the workspace doesn't
     * exist — callers may treat this as a successful no-op since the runtime
     * accepts skills that live only in {@code mate_skill.skill_content}.
     * Returns {@link ArchiveResult#FAILED} on IOException; callers requiring
     * atomicity must refuse to commit derived state. Returns
     * {@link ArchiveResult#MOVED} on success, having already published
     * {@link SkillWorkspaceEvent.Type#ARCHIVED}.
     */
    public ArchiveResult archiveWorkspace(String skillName, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        if (!Files.exists(workspaceDir)) {
            return ArchiveResult.MISSING;
        }

        try {
            Path archiveRoot = workspaceScopedRoot(workspaceId).resolve(".archived");
            Files.createDirectories(archiveRoot);

            String archiveName = sanitizeName(skillName) + "-" + LocalDateTime.now().format(ARCHIVE_TS);
            Path archiveDir = archiveRoot.resolve(archiveName);

            Files.move(workspaceDir, archiveDir, StandardCopyOption.ATOMIC_MOVE);
            log.info("Archived skill workspace: {} → {}", workspaceDir, archiveDir);
            eventPublisher.publishEvent(new SkillWorkspaceEvent(skillName, SkillWorkspaceEvent.Type.ARCHIVED, archiveDir));
            return ArchiveResult.MOVED;
        } catch (IOException e) {
            log.warn("Failed to archive workspace for skill '{}': {}", skillName, e.getMessage());
            return ArchiveResult.FAILED;
        }
    }

    /**
     * Move the most recent {@code .archived/{name}-{ts}/} directory back to
     * the convention path. Symmetric to {@link #archiveWorkspace}.
     *
     * <p>Returns {@link RestoreResult#MISSING} when there is no archive
     * directory to restore (a DB-only skill, or the convention path is
     * already populated) — callers treat this as a no-op. Returns
     * {@link RestoreResult#FAILED} when an archive directory exists but the
     * move-back fails.
     */
    public RestoreResult restoreWorkspace(String skillName, Long workspaceId) {
        Path target = resolveConventionPath(skillName, workspaceId);
        if (Files.exists(target)) {
            log.warn("restoreWorkspace skipped: target {} already exists", target);
            return RestoreResult.MISSING;
        }
        Path archiveRoot = workspaceScopedRoot(workspaceId).resolve(".archived");
        if (!Files.exists(archiveRoot)) {
            return RestoreResult.MISSING;
        }

        Optional<Path> newest = listArchivedFor(archiveRoot, sanitizeName(skillName));
        if (newest.isEmpty()) {
            return RestoreResult.MISSING;
        }

        try {
            Files.move(newest.get(), target, StandardCopyOption.ATOMIC_MOVE);
            log.info("Restored skill workspace: {} → {}", newest.get(), target);
            eventPublisher.publishEvent(new SkillWorkspaceEvent(
                    skillName, SkillWorkspaceEvent.Type.CREATED, target));
            return RestoreResult.MOVED;
        } catch (IOException e) {
            log.warn("Failed to restore workspace for skill '{}': {}", skillName, e.getMessage());
            return RestoreResult.FAILED;
        }
    }

    /**
     * Most recent archive directory for {@code sanitizedName}. Archive names
     * are {@code {sanitizedName}-{yyyyMMdd-HHmmss}}; the timestamp suffix is
     * matched exactly so a name like {@code foo} never picks up an archive of
     * {@code foo-bar}. Lexical order on the fixed-width timestamp equals
     * chronological order.
     */
    private Optional<Path> listArchivedFor(Path archiveRoot, String sanitizedName) {
        java.util.regex.Pattern suffix =
                java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(sanitizedName) + "-\\d{8}-\\d{6}");
        try (var stream = Files.list(archiveRoot)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(p -> suffix.matcher(p.getFileName().toString()).matches())
                    .max(Comparator.comparing(p -> p.getFileName().toString()));
        } catch (IOException e) {
            log.warn("Failed to list archive directory {}: {}", archiveRoot, e.getMessage());
            return Optional.empty();
        }
    }

    /** Model mutations cannot use a per-workspace/skill symlink to alias a protected package. */
    public void requireAgentMutationPath(String name, Long workspaceId, String action, String relative) {
        Path trustedRoot = getWorkspaceRoot().toAbsolutePath().normalize();
        Path skillRoot = resolveConventionPath(name, workspaceId).toAbsolutePath().normalize();
        Path target = "write_file".equals(action) ? validateWritePath(skillRoot, relative) : skillRoot.resolve("SKILL.md");
        if (target == null || !target.startsWith(trustedRoot))
            throw new vip.mate.skill.service.SkillEvolutionPolicy.Denied("Unsafe skill mutation path");
        // The configured parent root is trusted and may itself be a deployment symlink.
        // Every convention component below it belongs to an agent-addressable package.
        for (Path checked : List.of(target, skillRoot.resolve(vip.mate.skill.runtime.SkillContentReconciler.SYNC_MARKER))) {
            for (Path part = checked; part != null && !part.equals(trustedRoot); part = part.getParent()) {
                if (Files.isSymbolicLink(part)) throw new vip.mate.skill.service.SkillEvolutionPolicy.Denied(
                        "Skill mutation path contains a symbolic link; repair the package through user management");
            }
        }
    }

    /** Target-only rollback backup for a reviewed mutation. Backups always live outside skill packages. */
    public EvolutionPreimage captureEvolutionPreimage(String name, Long workspaceId, String action, String relative) {
        requireAgentMutationPath(name, workspaceId, action, relative);
        Path configuredRoot = getWorkspaceRoot().toAbsolutePath().normalize();
        Path convention = resolveConventionPath(name, workspaceId).toAbsolutePath().normalize();
        if (!convention.startsWith(configuredRoot)) throw new IllegalArgumentException("Unsafe reviewed skill package");
        // Only the configured deployment root is trusted to contain symlinks. Keep every
        // agent-addressable component lexical so a post-guard alias cannot retarget recovery.
        Path root = vip.mate.skill.service.SkillMutationPathPolicy.canonical(configuredRoot)
                .resolve(configuredRoot.relativize(convention));
        Path target = "write_file".equals(action) ? validateWritePath(root, relative) : root.resolve("SKILL.md");
        if (target == null) throw new IllegalArgumentException("Unsafe reviewed mutation path");
        if (!target.startsWith(root)) throw new IllegalArgumentException("Reviewed mutation may not escape its skill package");
        try { return new EvolutionPreimage(root, target, !"write_file".equals(action)); }
        catch (IOException e) { throw new IllegalStateException("Cannot capture reviewed mutation rollback preimage", e); }
    }

    public static final class EvolutionPreimage {
        private final Path target;
        private final Path backup;
        private final Map<Path, Path> copies = new LinkedHashMap<>();
        private final List<Path> missingDirectories = new ArrayList<>();
        private final boolean protocol;

        private EvolutionPreimage(Path root, Path target, boolean protocol) throws IOException {
            this.target = target; this.protocol = protocol;
            backup = Files.createTempDirectory("mc_skill_rollback_");
            List<Path> paths = new ArrayList<>(List.of(target));
            if (protocol) paths.add(root.resolve(vip.mate.skill.runtime.SkillContentReconciler.SYNC_MARKER));
            StringBuilder manifest = new StringBuilder();
            for (Path path : paths) {
                Path saved = null;
                if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Rollback target must be a regular file: " + path);
                    saved = backup.resolve(copies.size() + ".before");
                    Files.copy(path, saved, StandardCopyOption.COPY_ATTRIBUTES);
                }
                copies.put(path, saved);
                manifest.append(path).append(" -> ").append(saved == null ? "ABSENT" : saved.getFileName()).append('\n');
                for (Path parent = path.getParent(); parent != null && parent.startsWith(root) && !Files.exists(parent); parent = parent.getParent()) {
                    if (!missingDirectories.contains(parent)) missingDirectories.add(parent);
                }
            }
            Files.writeString(backup.resolve("manifest.txt"), manifest);
        }

        public Path backupLocation() { return backup; }

        public void restore() throws IOException {
            for (var copy : copies.entrySet()) {
                replaceSafely(copy.getKey(), copy.getValue() == null ? null : Files.readAllBytes(copy.getValue()), copy.getValue());
            }
            // Only initially absent, still empty directories may be removed, through their parent handle.
            missingDirectories.sort(Comparator.comparingInt(Path::getNameCount).reversed());
            for (Path directory : missingDirectories) {
                try (SecureParent parent = SecureParent.open(directory)) {
                    parent.requirePlainEntry(false);
                    try { parent.directory.deleteDirectory(parent.name); }
                    catch (NoSuchFileException | DirectoryNotEmptyException ignored) { }
                } catch (UnsupportedSecureDirectoryException unsupported) {
                    MacRecovery.run("rmdir", directory, null, null);
                }
            }
        }

        /** A newer committed canonical target wins over the failed mutation's old preimage. */
        public void materializeCurrent(byte[] bytes) throws IOException {
            replaceSafely(target, bytes, null);
            if (protocol) replaceSafely(target.getParent().resolve(
                    vip.mate.skill.runtime.SkillContentReconciler.SYNC_MARKER), null, null);
        }

        private static void replaceSafely(Path target, byte[] bytes, Path attributes) throws IOException {
            try (SecureParent parent = SecureParent.open(target)) { parent.replace(bytes, attributes); }
            catch (UnsupportedSecureDirectoryException unsupported) { MacRecovery.run("replace", target, bytes, attributes); }
        }

        static final class UnsupportedSecureDirectoryException extends IOException {
            UnsupportedSecureDirectoryException() { super("Secure directory recovery is unsupported by this filesystem"); }
        }

        /**
         * macOS NIO does not expose SecureDirectoryStream. Its system Python exposes the same
         * openat/renameat/unlinkat operations through dir_fd. Isolated, fixed code and JSON stdin
         * avoid shell evaluation or loading caller-controlled Python modules.
         */
        private static final class MacRecovery {
            private static final String SCRIPT = """
                    import os, sys, json, base64, stat, uuid, errno
                    p = json.load(sys.stdin)
                    parts = p['target'].split('/')
                    if not parts or parts[0] != '' or any(x in ('', '.', '..') for x in parts[1:]):
                        raise ValueError('Recovery requires a canonical absolute path')
                    fd = os.open('/', os.O_RDONLY | os.O_DIRECTORY)
                    temp = None
                    try:
                        for component in parts[1:-1]:
                            child = os.open(component, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=fd)
                            os.close(fd)
                            fd = child
                        name = parts[-1]
                        try:
                            previous = os.stat(name, dir_fd=fd, follow_symlinks=False)
                        except FileNotFoundError:
                            previous = None
                        if previous and (stat.S_ISLNK(previous.st_mode) or
                            (p['operation'] != 'rmdir' and not stat.S_ISREG(previous.st_mode))):
                            raise OSError('Unsafe recovery target')
                        if p['operation'] == 'rmdir':
                            try:
                                os.rmdir(name, dir_fd=fd)
                            except OSError as e:
                                if e.errno not in (errno.ENOENT, errno.ENOTEMPTY):
                                    raise
                        elif p['bytes'] is None:
                            try:
                                os.unlink(name, dir_fd=fd)
                            except FileNotFoundError:
                                pass
                        else:
                            temp = '.mc-recovery-' + uuid.uuid4().hex
                            out = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=fd)
                            try:
                                data = memoryview(base64.b64decode(p['bytes'], validate=True))
                                while data:
                                    written = os.write(out, data)
                                    if written <= 0:
                                        raise OSError('Recovery write made no progress')
                                    data = data[written:]
                                source = os.stat(p['attributes'], follow_symlinks=False) if p['attributes'] else previous
                                os.fchmod(out, stat.S_IMODE(source.st_mode) if source else 0o600)
                                if p['attributes']:
                                    os.utime(out, ns=(source.st_atime_ns, source.st_mtime_ns))
                            finally:
                                os.close(out)
                            os.rename(temp, name, src_dir_fd=fd, dst_dir_fd=fd)
                            temp = None
                    finally:
                        if temp is not None:
                            try:
                                os.unlink(temp, dir_fd=fd)
                            except FileNotFoundError:
                                pass
                        os.close(fd)
                    """;

            private static void run(String operation, Path target, byte[] bytes, Path attributes) throws IOException {
                if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")
                        || !Files.isExecutable(Path.of("/usr/bin/python3"))) {
                    throw new IOException("Secure recovery requires directory-stream support or macOS system Python");
                }
                Map<String, Object> input = new LinkedHashMap<>();
                input.put("operation", operation); input.put("target", target.toString());
                input.put("bytes", bytes == null ? null : Base64.getEncoder().encodeToString(bytes));
                input.put("attributes", attributes == null ? null : attributes.toString());
                Process process = new ProcessBuilder("/usr/bin/python3", "-I", "-c", SCRIPT).redirectErrorStream(true).start();
                try {
                    try (var stdin = process.getOutputStream()) {
                        stdin.write(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(input));
                    }
                    if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
                        throw new IOException("Secure recovery helper timed out");
                    if (process.exitValue() != 0) throw new IOException("Secure recovery refused: "
                            + new String(process.getInputStream().readNBytes(8192), java.nio.charset.StandardCharsets.UTF_8));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Secure recovery interrupted", e);
                } finally {
                    if (process.isAlive()) process.destroyForcibly();
                    process.getInputStream().close();
                }
            }
        }

        /** Walk from the canonical filesystem root, retaining directory descriptors throughout recovery.
         * NOFOLLOW applies to every component; a rename after opening cannot redirect subsequent IO.
         * Unsupported providers and missing parents fail closed, leaving the rollback backup intact.
         */
        static final class SecureParent implements AutoCloseable {
            private final List<DirectoryStream<Path>> handles = new ArrayList<>();
            private SecureDirectoryStream<Path> directory;
            private final Path name;

            private SecureParent(Path target) { this.name = target.getFileName(); }

            static SecureParent open(Path target) throws IOException {
                if (!target.isAbsolute() || !target.equals(target.normalize()))
                    throw new IOException("Recovery requires a canonical absolute path");
                SecureParent result = new SecureParent(target);
                try {
                    DirectoryStream<Path> root = Files.newDirectoryStream(target.getRoot());
                    result.handles.add(root);
                    if (!(root instanceof SecureDirectoryStream<Path> secure))
                        throw new UnsupportedSecureDirectoryException();
                    result.directory = secure;
                    for (Path component : target.getParent()) {
                        result.directory = result.directory.newDirectoryStream(component, LinkOption.NOFOLLOW_LINKS);
                        result.handles.add(result.directory);
                    }
                    return result;
                } catch (IOException | RuntimeException e) {
                    try { result.close(); } catch (IOException close) { e.addSuppressed(close); }
                    throw e;
                }
            }

            private void requirePlainEntry(boolean regular) throws IOException {
                try {
                    BasicFileAttributes attrs = directory.getFileAttributeView(name, BasicFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS).readAttributes();
                    if (attrs.isSymbolicLink() || (regular && !attrs.isRegularFile()))
                        throw new IOException("Unsafe recovery target: " + name);
                } catch (NoSuchFileException ignored) { }
            }

            void replace(byte[] bytes, Path attributesSource) throws IOException {
                requirePlainEntry(true);
                if (bytes == null) {
                    // unlinkat semantics: even a final-component swap cannot follow a new symlink.
                    try { directory.deleteFile(name); } catch (NoSuchFileException ignored) { }
                    return;
                }
                Set<PosixFilePermission> currentPermissions = null;
                if (attributesSource == null) {
                    var current = directory.getFileAttributeView(name, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                    if (current != null) {
                        try {
                            var attributes = current.readAttributes();
                            if (!attributes.isRegularFile()) throw new IOException("Unsafe recovery target: " + name);
                            currentPermissions = attributes.permissions();
                        } catch (NoSuchFileException ignored) { }
                    }
                }
                Path temporary = Path.of(".mc-recovery-" + UUID.randomUUID());
                boolean created = false;
                try {
                    try (var channel = directory.newByteChannel(temporary,
                            Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS),
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                        created = true;
                        ByteBuffer buffer = ByteBuffer.wrap(bytes);
                        while (buffer.hasRemaining()) channel.write(buffer);
                    }
                    if (attributesSource != null) {
                        var source = Files.readAttributes(attributesSource, BasicFileAttributes.class);
                        directory.getFileAttributeView(temporary, BasicFileAttributeView.class,
                                LinkOption.NOFOLLOW_LINKS).setTimes(source.lastModifiedTime(), source.lastAccessTime(), source.creationTime());
                        var posix = directory.getFileAttributeView(temporary, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
                        if (posix != null) posix.setPermissions(Files.getPosixFilePermissions(attributesSource));
                    }
                    if (currentPermissions != null) {
                        directory.getFileAttributeView(temporary, PosixFileAttributeView.class,
                                LinkOption.NOFOLLOW_LINKS).setPermissions(currentPermissions);
                    }
                    // A relative atomic rename replaces the entry itself, never its symlink referent.
                    directory.move(temporary, directory, name);
                    created = false;
                } finally {
                    if (created) directory.deleteFile(temporary);
                }
            }

            @Override public void close() throws IOException {
                IOException failure = null;
                for (int i = handles.size() - 1; i >= 0; i--) {
                    try { handles.get(i).close(); }
                    catch (IOException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
                }
                if (failure != null) throw failure;
            }
        }

        public void discard() throws IOException {
            try (var files = Files.list(backup)) { for (Path file : files.toList()) Files.deleteIfExists(file); }
            Files.deleteIfExists(backup);
        }
    }

    /**
     * 将数据库 skill 内容导出到工作区目录
     */
    public Path exportToWorkspace(String skillName, String skillContent, Long workspaceId) {
        // 始终覆写 SKILL.md（initWorkspace 内部已写入），无需再做一次冗余 IO
        Path workspaceDir = initWorkspace(skillName, skillContent, true, workspaceId);
        if (workspaceDir != null) {
            log.info("Exported skill '{}' to workspace: {}", skillName, workspaceDir);
            eventPublisher.publishEvent(new SkillWorkspaceEvent(skillName, SkillWorkspaceEvent.Type.EXPORTED, workspaceDir));
        }
        return workspaceDir;
    }

    /**
     * 将文件写入 skill 工作区（用于安装时写入 references/scripts）
     * <p>
     * 安全边界：
     * <ul>
     *   <li>relativePath 必须以 references/ 或 scripts/ 开头</li>
     *   <li>禁止 .. 路径遍历</li>
     *   <li>normalize 后必须仍在 workspace 目录内</li>
     * </ul>
     *
     * @param skillName    skill 名称
     * @param relativePath 相对路径（如 references/config.md）
     * @param content      文件内容
     * @throws IllegalArgumentException 如果路径不安全
     */
    public void writeWorkspaceFile(String skillName, String relativePath, String content, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);

        // 路径安全校验
        Path safePath = validateWritePath(workspaceDir, relativePath);
        if (safePath == null) {
            log.error("Rejected unsafe write path for skill '{}': {}", skillName, relativePath);
            throw new IllegalArgumentException("Unsafe file path rejected: " + relativePath);
        }

        try {
            Files.createDirectories(safePath.getParent());
            Files.writeString(safePath, content);
        } catch (IOException e) {
            log.warn("Failed to write workspace file {}/{}: {}", skillName, relativePath, e.getMessage());
        }
    }

    /**
     * 从 skill 工作区删除单个文件（与 {@link #writeWorkspaceFile} 相同的
     * 路径安全约束）。文件不存在时为 no-op。顺带清理删空的父目录，
     * 避免目录树里残留空壳。
     *
     * @throws IllegalArgumentException 如果路径不安全
     */
    public void deleteWorkspaceFile(String skillName, String relativePath, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        Path safePath = validateWritePath(workspaceDir, relativePath);
        if (safePath == null) {
            throw new IllegalArgumentException("Unsafe file path rejected: " + relativePath);
        }
        try {
            Files.deleteIfExists(safePath);
            // Prune emptied parent dirs up to (not including) the bucket root.
            Path parent = safePath.getParent();
            Path scriptsRoot = workspaceDir.resolve("scripts");
            Path referencesRoot = workspaceDir.resolve("references");
            Path templatesRoot = workspaceDir.resolve("templates");
            while (parent != null && !parent.equals(scriptsRoot) && !parent.equals(referencesRoot)
                    && !parent.equals(templatesRoot)
                    && parent.startsWith(workspaceDir) && !parent.equals(workspaceDir)) {
                try (var children = Files.list(parent)) {
                    if (children.findAny().isPresent()) break;
                }
                Files.delete(parent);
                parent = parent.getParent();
            }
        } catch (IOException e) {
            log.warn("Failed to delete workspace file {}/{}: {}", skillName, relativePath, e.getMessage());
        }
    }

    /**
     * 清空 skill 工作区中的 references/ 和 scripts/ 目录内容（保留目录本身）
     * 用于 overwrite 安装前清除旧版本残留文件
     */
    public void cleanWorkspaceDataDirs(String skillName, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        cleanDirectoryContents(workspaceDir.resolve("references"));
        cleanDirectoryContents(workspaceDir.resolve("scripts"));
    }

    /**
     * Outcome of {@link #applyBundleFiles}, exposing per-bucket counters so
     * the installer can log a meaningful summary and the admin UI can show
     * what actually changed.
     */
    public record ApplyBundleResult(
            int referencesWritten,
            int referencesPruned,
            boolean referencesPreservedDueToEmptyBundle,
            int scriptsWritten,
            int scriptsPruned,
            boolean scriptsPreservedDueToEmptyBundle
    ) {}

    /**
     * Apply a bundle's references/ + scripts/ to the workspace using
     * write-then-prune semantics:
     * <ol>
     *   <li>Write every entry from the bundle (overwrites same paths).</li>
     *   <li>Delete any pre-existing file under references/ or scripts/ that
     *       is NOT in the bundle.</li>
     * </ol>
     *
     * <p>Empty-bundle safety: if the bundle has zero entries for a bucket
     * AND the workspace already has files in that bucket, the bucket is
     * left untouched (no pruning) unless {@code force=true}. This protects
     * against malformed uploads, network truncation, and parser bugs that
     * would otherwise wipe a user's scripts on reinstall — the same class
     * of regression that an earlier patch fixed for SKILL.md.
     *
     * @param skillName  workspace owner
     * @param references new bundle's references map (key = path under references/)
     * @param scripts    new bundle's scripts map (key = path under scripts/)
     * @param force      bypass the empty-bundle guard (admin-only switch)
     * @return per-bucket apply summary (never null)
     */
    public ApplyBundleResult applyBundleFiles(String skillName,
                                              Map<String, String> references,
                                              Map<String, String> scripts,
                                              boolean force,
                                              Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        try {
            Files.createDirectories(workspaceDir.resolve("references"));
            Files.createDirectories(workspaceDir.resolve("scripts"));
        } catch (IOException e) {
            log.warn("Failed to ensure data dirs for skill '{}': {}", skillName, e.getMessage());
        }

        int refsWritten = applyBucket(skillName, "references/", references, workspaceId);
        int scriptsWritten = applyBucket(skillName, "scripts/", scripts, workspaceId);

        var refsPrune = pruneBucket(workspaceDir.resolve("references"),
                normalizeKeys(references), force, skillName, "references");
        var scriptsPrune = pruneBucket(workspaceDir.resolve("scripts"),
                normalizeKeys(scripts), force, skillName, "scripts");

        return new ApplyBundleResult(
                refsWritten, refsPrune.deleted(), refsPrune.preservedDueToEmpty(),
                scriptsWritten, scriptsPrune.deleted(), scriptsPrune.preservedDueToEmpty()
        );
    }

    /** Materialize byte-preserving imports using the same empty-bucket pruning guard. */
    public ApplyBundleResult applyBundleBytes(String skillName, Map<String, byte[]> files,
                                              boolean force, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        int refsWritten = 0, scriptsWritten = 0;
        Map<String, Set<String>> keep = new HashMap<>();
        for (String prefix : vip.mate.skill.workspace.bundle.SkillBundleFiles.DB_BUCKET_PREFIXES)
            keep.put(prefix, new HashSet<>());
        for (var entry : files.entrySet()) {
            String relative = entry.getKey().replace('\\', '/');
            String prefix = keep.keySet().stream().filter(relative::startsWith).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unsupported bundle path: " + relative));
            Path target = validateWritePath(workspaceDir, relative);
            if (target == null) throw new IllegalArgumentException("Unsafe file path rejected: " + relative);
            try {
                for (Path part = target; part != null && part.startsWith(workspaceDir); part = part.getParent()) {
                    if (Files.isSymbolicLink(part)) throw new IllegalArgumentException("Symlink in bundle path: " + relative);
                }
                Files.createDirectories(target.getParent());
                Files.write(target, entry.getValue());
            } catch (IOException e) {
                throw new IllegalStateException("Failed to materialize skill attachment: " + relative, e);
            }
            keep.get(prefix).add(relative.substring(prefix.length()));
            if (prefix.equals("references/")) refsWritten++;
            if (prefix.equals("scripts/")) scriptsWritten++;
        }
        var refs = pruneBucket(workspaceDir.resolve("references"), keep.get("references/"), force, skillName, "references");
        var scripts = pruneBucket(workspaceDir.resolve("scripts"), keep.get("scripts/"), force, skillName, "scripts");
        pruneBucket(workspaceDir.resolve("templates"), keep.get("templates/"), force, skillName, "templates");
        return new ApplyBundleResult(refsWritten, refs.deleted(), refs.preservedDueToEmpty(),
                scriptsWritten, scripts.deleted(), scripts.preservedDueToEmpty());
    }

    private int applyBucket(String skillName, String bucketPrefix, Map<String, String> entries, Long workspaceId) {
        if (entries == null || entries.isEmpty()) return 0;
        int written = 0;
        for (var e : entries.entrySet()) {
            String key = e.getKey();
            String relative = key.startsWith(bucketPrefix) ? key : (bucketPrefix + key);
            try {
                writeWorkspaceFile(skillName, relative, e.getValue(), workspaceId);
                written++;
            } catch (RuntimeException ex) {
                log.warn("Failed to write {} for skill '{}': {}", relative, skillName, ex.getMessage());
            }
        }
        return written;
    }

    /** Strip a leading "<bucket>/" prefix so the key matches the path relative to the bucket dir. */
    private Set<String> normalizeKeys(Map<String, String> entries) {
        if (entries == null || entries.isEmpty()) return Collections.emptySet();
        Set<String> out = new HashSet<>(entries.size() * 2);
        for (String key : entries.keySet()) {
            String k = key.replace('\\', '/');
            int firstSlash = k.indexOf('/');
            if (firstSlash > 0 && (k.startsWith("references/") || k.startsWith("scripts/"))) {
                out.add(k.substring(firstSlash + 1));
            } else {
                out.add(k);
            }
        }
        return out;
    }

    private record PruneOutcome(int deleted, boolean preservedDueToEmpty) {}

    private PruneOutcome pruneBucket(Path bucketDir, Set<String> keep, boolean force,
                                     String skillName, String bucketLabel) {
        if (!Files.exists(bucketDir) || !Files.isDirectory(bucketDir)) {
            return new PruneOutcome(0, false);
        }

        // Empty-bundle guard: if the new bundle has nothing for this bucket
        // and there's at least one file on disk, refuse to prune unless the
        // caller explicitly asked for it. Logged so the operator can see why
        // their "clean install" didn't actually clean.
        if (keep.isEmpty() && !force) {
            try (var stream = Files.walk(bucketDir)) {
                boolean hasAny = stream.filter(Files::isRegularFile).findFirst().isPresent();
                if (hasAny) {
                    log.warn("Refusing to prune {}/{}/ — new bundle is empty and would wipe existing files. " +
                            "Pass force=true to override.", skillName, bucketLabel);
                    return new PruneOutcome(0, true);
                }
            } catch (IOException e) {
                log.warn("Failed to inspect {}/{}/: {}", skillName, bucketLabel, e.getMessage());
                return new PruneOutcome(0, false);
            }
        }

        int deleted = 0;
        try (var stream = Files.walk(bucketDir)) {
            List<Path> files = stream.filter(Files::isRegularFile).toList();
            for (Path file : files) {
                String relative = bucketDir.relativize(file).toString().replace('\\', '/');
                if (!keep.contains(relative)) {
                    try {
                        Files.delete(file);
                        deleted++;
                    } catch (IOException e) {
                        log.warn("Failed to prune {}/{}/{}: {}", skillName, bucketLabel, relative, e.getMessage());
                    }
                }
            }
            // Best-effort: tidy up emptied subdirs (leave the bucket root in place).
            try (var dirs = Files.walk(bucketDir)) {
                dirs.sorted(java.util.Comparator.reverseOrder())
                        .filter(p -> Files.isDirectory(p) && !p.equals(bucketDir))
                        .forEach(p -> {
                            try (var children = Files.list(p)) {
                                if (children.findAny().isEmpty()) Files.delete(p);
                            } catch (IOException ignored) {
                                /* leave non-empty / locked dirs in place */
                            }
                        });
            }
        } catch (IOException e) {
            log.warn("Failed to prune {}/{}/: {}", skillName, bucketLabel, e.getMessage());
        }
        return new PruneOutcome(deleted, false);
    }

    /**
     * 验证写入路径安全性，防止路径逃逸
     *
     * @return 安全的绝对路径，不安全返回 null
     */
    private Path validateWritePath(Path workspaceDir, String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return null;
        }

        // 归一化分隔符
        String normalized = relativePath.replace("\\", "/");

        // 必须以 references/、scripts/ 或 templates/ 开头
        if (!normalized.startsWith("references/") && !normalized.startsWith("scripts/")
                && !normalized.startsWith("templates/")) {
            return null;
        }

        // 禁止路径遍历元素
        if (normalized.contains("..") || normalized.startsWith("/")) {
            return null;
        }

        // resolve + normalize，然后检查是否仍在 workspace 内
        Path resolved = workspaceDir.resolve(normalized).normalize();
        if (!resolved.startsWith(workspaceDir.normalize())) {
            return null;
        }

        return resolved;
    }

    /**
     * 递归清空目录内容（保留目录本身）
     */
    private void cleanDirectoryContents(Path dir) {
        if (!Files.exists(dir) || !Files.isDirectory(dir)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    if (!d.equals(dir)) {
                        Files.delete(d);
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("Failed to clean directory {}: {}", dir, e.getMessage());
        }
    }

    // ==================== 状态查询 ====================

    /**
     * 获取 skill 工作区信息
     */
    public Map<String, Object> getWorkspaceInfo(String skillName, Long workspaceId) {
        Path workspaceDir = resolveConventionPath(skillName, workspaceId);
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("skillName", skillName);
        info.put("conventionPath", workspaceDir.toString());
        info.put("exists", Files.exists(workspaceDir));

        if (Files.exists(workspaceDir)) {
            info.put("hasSkillMd", Files.exists(workspaceDir.resolve("SKILL.md")));
            info.put("hasReferences", Files.exists(workspaceDir.resolve("references")));
            info.put("hasScripts", Files.exists(workspaceDir.resolve("scripts")));

            // 计算目录大小
            try {
                AtomicLong size = new AtomicLong(0);
                List<String> files = new ArrayList<>();
                Files.walkFileTree(workspaceDir, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        size.addAndGet(attrs.size());
                        files.add(workspaceDir.relativize(file).toString());
                        return FileVisitResult.CONTINUE;
                    }
                });
                info.put("totalSizeBytes", size.get());
                info.put("files", files);
            } catch (IOException e) {
                info.put("error", "Failed to scan directory: " + e.getMessage());
            }
        }

        return info;
    }

    // ==================== 工具方法 ====================

    private String sanitizeName(String name) {
        // 移除不安全字符，只保留字母数字、下划线、短横线、点
        return name.replaceAll("[^a-zA-Z0-9_\\-.]", "_");
    }

    private String buildDefaultSkillMd(String skillName) {
        return """
                ---
                name: %s
                description: ""
                ---

                # %s

                """.formatted(skillName, skillName);
    }
}
