package vip.mate.skill.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ai.chat.model.ToolContext;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.audit.model.AuditEventEntity;
import vip.mate.audit.repository.AuditEventMapper;
import vip.mate.exception.MateClawException;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.model.SkillOrigin;
import vip.mate.skill.repository.SkillMapper;
import vip.mate.skill.runtime.SkillSecurityService;
import vip.mate.skill.lifecycle.SkillSnapshotService;
import vip.mate.tool.builtin.SkillManageTool;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;

/** Synchronous, append-only proposals in the existing audit store, outside protected packages. */
@Service
@RequiredArgsConstructor
public class SkillEvolutionSuggestionService {
    private final AuditEventMapper audit;
    private final SkillMapper skills;
    private final ObjectMapper json;
    private final SkillSecurityService security;
    private final SkillFileService files;
    private final SkillSnapshotService snapshots;
    private final ObjectProvider<SkillManageTool> tools;
    public record Suggestion(String id, String action, String reason, String content, String oldText,
            String newText, String filePath, String baseHash, String status, String createTime, boolean applicable) {}
    private record Payload(String action, String reason, String content, String oldText, String newText,
            String filePath, String baseHash, boolean applicable, String conversationId, String actor) {}

    public static String sanitize(String value) {
        if (value == null) return null;
        String safe = value.replaceAll("(?i)((?:[\"']?)(?:api[_-]?key|password|passwd|secret|token)[\"']?\\s*[:=]\\s*)(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^\\s,;]{6,})", "$1[REDACTED]")
                .replaceAll("(?i)bearer\\s+[a-z0-9._~+/-]{12,}|sk-[a-z0-9_-]{12,}", "[REDACTED]")
                .replaceAll("(?s)-----BEGIN [^-]*PRIVATE KEY-----.*?-----END [^-]*PRIVATE KEY-----", "[REDACTED]");
        safe = safe.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
        if (safe.getBytes(StandardCharsets.UTF_8).length <= 6000) return safe;
        int end = Math.min(safe.length(), 6000);
        while (safe.substring(0, end).getBytes(StandardCharsets.UTF_8).length > 6000) end--;
        return safe.substring(0, end) + "[TRUNCATED]";
    }
    private static String metadata(String value) {
        String safe = sanitize(value); return safe != null && safe.length() > 512 ? safe.substring(0, 512) + "[TRUNCATED]" : safe;
    }
    public static String hash(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                Objects.toString(text, "").getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    @Transactional
    public String propose(SkillEntity skill, String action, String content, String oldText, String newText,
            String filePath, String reason, ChatOrigin origin) {
        if (skill == null || !Objects.equals(skill.getWorkspaceId(), origin.workspaceId()))
            return "Error: skill is outside the calling workspace";
        // Capture a stable baseline while serialized with canonical mutations and lock changes.
        SkillEntity fresh = skills.selectForEvolution(skill.getId());
        requireScoped(fresh, origin.workspaceId());
        String safeContent = sanitize(content), safeOld = sanitize(oldText), safeNew = sanitize(newText);
        boolean intact = Objects.equals(content, safeContent) && Objects.equals(oldText, safeOld) && Objects.equals(newText, safeNew);
        boolean supported = Set.of("edit", "patch", "write_file").contains(action);
        if ("write_file".equals(action) && !validFilePath(filePath)) supported = false;
        intact &= Objects.equals(filePath, metadata(filePath)) && Objects.equals(action, metadata(action));
        String scan = Objects.toString(safeContent, "") + "\n" + Objects.toString(safeNew, "");
        boolean scanned = security.scanContent(scan, fresh.getName()).isPassed();
        String baseline = baseline(fresh, action, filePath);
        Payload payload = new Payload(metadata(action), metadata(reason), safeContent, safeOld, safeNew, metadata(filePath),
                baseline, intact && supported && scanned, metadata(origin.conversationId()), "agent:" + origin.agentId());
        AuditEventEntity event = event(fresh, "EVOLUTION_SUGGESTED", encode(payload), payload.actor());
        audit.insert(event); // Must fail the invocation if persistence fails; never best-effort/async.
        audit.insert(event(fresh, "EVOLUTION_BLOCKED", encode(Map.of("suggestionId", event.getId().toString(), "reason", payload.reason())), payload.actor()));
        return "Error: " + sanitize(reason) + "; suggestion " + event.getId() + " saved for user review (not applied)";
    }
    public List<Suggestion> list(Long id, Long workspace) {
        SkillEntity skill = skills.selectById(id); requireScoped(skill, workspace);
        List<AuditEventEntity> events = audit.selectList(scope(id, workspace).orderByAsc(AuditEventEntity::getCreateTime).orderByAsc(AuditEventEntity::getId));
        Map<String, String> decisions = new HashMap<>();
        for (AuditEventEntity event : events) if (Set.of("EVOLUTION_APPLIED", "EVOLUTION_DISMISSED").contains(event.getAction())) {
            try { decisions.put(json.readTree(event.getDetailJson()).path("suggestionId").asText(), event.getAction().equals("EVOLUTION_APPLIED") ? "applied" : "dismissed"); }
            catch (Exception e) { throw new IllegalStateException("Invalid evolution decision audit", e); }
        }
        return events.stream().filter(e -> "EVOLUTION_SUGGESTED".equals(e.getAction())).map(e -> dto(e, decisions.getOrDefault(e.getId().toString(), "pending"))).toList();
    }
    @Transactional
    public Suggestion decide(Long id, Long suggestionId, Long workspace, boolean apply) {
        AuditEventEntity proposal = audit.selectEvolutionForUpdate(suggestionId);
        if (proposal == null || !Objects.equals(workspace, proposal.getWorkspaceId()) || !id.toString().equals(proposal.getResourceId()) || !"EVOLUTION_SUGGESTED".equals(proposal.getAction()))
            throw failure("Suggestion not found");
        SkillEntity skill = skills.selectForEvolution(id); requireScoped(skill, workspace);
        Suggestion current = list(id, workspace).stream().filter(s -> s.id().equals(suggestionId.toString())).findFirst().orElseThrow();
        if (!current.status().equals("pending")) return current;
        if (apply) {
            if (Boolean.TRUE.equals(skill.getLocked())) throw failure("Unlock the skill explicitly before applying a suggestion");
            if (!current.applicable()) throw failure("This descriptive or sanitized suggestion requires manual review");
            if (!current.baseHash().equals(baseline(skill, current.action(), current.filePath()))) throw failure("Suggestion baseline is stale; review the current skill and propose again");
            snapshots.captureRequired("evolution-suggestion:" + suggestionId, workspace);
            String result = tools.getObject().applyReviewedSuggestion(skill, current.action(),
                    current.content(), current.oldText(), current.newText(), current.filePath());
            if (result == null || result.startsWith("Error") || result.startsWith("Security scan BLOCKED")) throw failure(Objects.toString(result, "Skill mutation returned no result"));
        }
        String actor = Optional.ofNullable(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()).map(a -> a.getName()).orElse("user");
        audit.insert(event(skill, apply ? "EVOLUTION_APPLIED" : "EVOLUTION_DISMISSED", encode(Map.of("suggestionId", suggestionId.toString())), actor));
        return dto(proposal, apply ? "applied" : "dismissed");
    }
    private String baseline(SkillEntity skill, String action, String filePath) {
        if (!"write_file".equals(action)) return hash(skill.getSkillContent());
        if (!validFilePath(filePath)) return hash("invalid-path");
        var file = files.getFile(skill.getId(), filePath);
        return file == null ? hash("missing-file:" + filePath) : hash("present-file:" + file.getContentEncoding() + ":" + file.getContent());
    }
    private static boolean validFilePath(String value) {
        if (value == null || value.isBlank() || value.indexOf('\\') >= 0) return false;
        try {
            Path path = Path.of(value);
            return !path.isAbsolute() && path.normalize().toString().equals(value)
                    && !value.contains("..") && (value.startsWith("references/") || value.startsWith("scripts/") || value.startsWith("templates/"));
        } catch (InvalidPathException e) { return false; }
    }
    private Suggestion dto(AuditEventEntity e, String status) {
        try { Payload p = json.readValue(e.getDetailJson(), Payload.class); return new Suggestion(e.getId().toString(), p.action(), p.reason(), p.content(), p.oldText(), p.newText(), p.filePath(), p.baseHash(), status, Objects.toString(e.getCreateTime(), ""), p.applicable()); }
        catch (Exception ex) { throw new IllegalStateException("Invalid evolution proposal audit", ex); }
    }
    private LambdaQueryWrapper<AuditEventEntity> scope(Long id, Long workspace) { return new LambdaQueryWrapper<AuditEventEntity>().eq(AuditEventEntity::getWorkspaceId, workspace).eq(AuditEventEntity::getResourceType, "SKILL").eq(AuditEventEntity::getResourceId, id.toString()).in(AuditEventEntity::getAction, List.of("EVOLUTION_SUGGESTED", "EVOLUTION_APPLIED", "EVOLUTION_DISMISSED")); }
    private void requireScoped(SkillEntity s, Long workspace) { if (s == null || workspace == null || !Objects.equals(s.getWorkspaceId(), workspace)) throw failure("Skill not found"); }
    private MateClawException failure(String message) { return new MateClawException("err.skill.evolution", 409, message); }
    private String encode(Object value) { try { return json.writeValueAsString(value); } catch (Exception e) { throw new IllegalStateException(e); } }
    private AuditEventEntity event(SkillEntity s, String action, String detail, String actor) { AuditEventEntity e = new AuditEventEntity(); e.setWorkspaceId(s.getWorkspaceId()); e.setUserId(0L); e.setUsername(actor); e.setResourceType("SKILL"); e.setResourceId(s.getId().toString()); e.setResourceName(s.getName()); e.setAction(action); e.setDetailJson(detail); e.setCreateTime(LocalDateTime.now()); return e; }
}
