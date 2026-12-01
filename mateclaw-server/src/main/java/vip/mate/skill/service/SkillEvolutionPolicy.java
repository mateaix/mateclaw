package vip.mate.skill.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import vip.mate.exception.MateClawException;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.model.SkillOrigin;
import vip.mate.skill.repository.SkillMapper;

import java.util.Objects;
import java.util.function.Function;

/** Canonical agent-write boundary. Row locks remain held through filesystem and database mutations. */
@Service
public class SkillEvolutionPolicy {
    private final SkillMapper mapper;
    private final TransactionTemplate transactions;

    public SkillEvolutionPolicy(SkillMapper mapper, org.springframework.transaction.PlatformTransactionManager manager) {
        this.mapper = mapper;
        this.transactions = new TransactionTemplate(manager);
    }

    private vip.mate.skill.lifecycle.SkillLifecycleProperties learningProperties;
    private vip.mate.workspace.core.repository.WorkspaceMapper workspaces;
    private vip.mate.audit.repository.AuditEventMapper audit;

    @Autowired
    public void configureLearningBudget(vip.mate.skill.lifecycle.SkillLifecycleProperties properties,
            vip.mate.workspace.core.repository.WorkspaceMapper workspaces,
            vip.mate.audit.repository.AuditEventMapper audit) {
        this.learningProperties = properties;
        this.workspaces = workspaces;
        this.audit = audit;
    }

    /** Shared creation boundary, also used by explicit user creates without applying a budget. */
    public <T> T executeCreation(Long workspaceId, java.util.function.Supplier<T> create) {
        return transactions.execute(status -> {
            requireCreationWorkspace(workspaceId);
            return create.get();
        });
    }

    private void requireCreationWorkspace(Long workspaceId) {
        if (workspaceId == null || workspaceId <= 0) throw new Denied("Workspace context is required");
        if (workspaces == null) throw new IllegalStateException("Creation policy is not configured");
        if (workspaces.lockForSkillLearning(workspaceId) == null) throw new Denied("Workspace no longer exists");
    }

    public record LearningBudget(int limit, long used, boolean reached) {}

    /** One canonical counting rule for admission and the operator's status view. */
    public LearningBudget learningBudget(Long workspaceId) {
        if (workspaceId == null || workspaceId <= 0) throw new Denied("Workspace context is required");
        if (learningProperties == null) throw new IllegalStateException("Learning budget is not configured");
        int limit = learningProperties.getMaxAgentCreated();
        Long used = mapper.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SkillEntity>()
                .eq(SkillEntity::getWorkspaceId, workspaceId)
                .eq(SkillEntity::getDeleted, 0)
                .and(q -> q.eq(SkillEntity::getBuiltin, false).or().isNull(SkillEntity::getBuiltin))
                .in(SkillEntity::getOrigin, SkillOrigin.curatorManagedCodes())
                .and(q -> q.ne(SkillEntity::getLifecycleState, "archived").or().isNull(SkillEntity::getLifecycleState)));
        if (used == null) throw new IllegalStateException("Skill pool count is unavailable");
        return new LearningBudget(limit, used, limit > 0 && used >= limit);
    }

    /** Trusted Java background entry only. Workspace mutex precedes every target-skill lock. */
    public SkillLearningResult executeBackgroundCreate(Long workspaceId,
            java.util.function.Supplier<SkillLearningResult> create) {
        if (workspaceId == null || workspaceId <= 0) throw new Denied("Workspace context is required");
        if (learningProperties == null) throw new IllegalStateException("Learning budget is not configured");
        return transactions.execute(status -> {
            requireCreationWorkspace(workspaceId);
            if (learningProperties.getMaxAgentCreated() > 0) {
                LearningBudget budget = learningBudget(workspaceId);
                if (budget.reached()) {
                    var event = new vip.mate.audit.model.AuditEventEntity();
                    event.setWorkspaceId(workspaceId); event.setUserId(0L); event.setUsername("background-learning");
                    event.setResourceType("SKILL"); event.setResourceId("learning-budget");
                    event.setResourceName("Background skill admission"); event.setAction("EVOLUTION_DEFERRED");
                    event.setCreateTime(java.time.LocalDateTime.now());
                    event.setDetailJson("{\"reason\":\"budget_reached\",\"limit\":" + budget.limit()
                            + ",\"used\":" + budget.used() + "}");
                    if (audit.insert(event) != 1) throw new IllegalStateException("Learning deferral was not persisted");
                    return new SkillLearningResult(SkillLearningResult.Status.DEFERRED,
                            "Background skill budget reached (" + budget.used() + "/" + budget.limit()
                            + "); improve an existing skill or keep this candidate for review.");
                }
            }
            SkillLearningResult result = create.get();
            if (result == null) throw new IllegalStateException("Background create returned no outcome");
            if (result.status() == SkillLearningResult.Status.REJECTED) status.setRollbackOnly();
            return result;
        });
    }

    /** Post-completion disk repair holds a fresh admission/name lock rather than an ended transaction. */
    public <T> T executeBackgroundRecovery(String name, Long workspaceId, Function<SkillEntity,T> repair) {
        TransactionTemplate recovery = new TransactionTemplate(transactions.getTransactionManager());
        recovery.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return recovery.execute(status -> {
            requireCreationWorkspace(workspaceId);
            return repair.apply(mapper.selectNamedForEvolution(name, workspaceId));
        });
    }

    public static String denial(SkillEntity skill, Long workspaceId, boolean autonomous) {
        if (skill == null) return "Skill no longer exists";
        if (!Objects.equals(workspaceId, skill.getWorkspaceId())) return "Skill belongs to another workspace";
        if (Boolean.TRUE.equals(skill.getLocked())) return "Skill is locked; agent changes are protected";
        if (Boolean.TRUE.equals(skill.getBuiltin())) return "builtin skill is protected";
        if (autonomous && (skill.getOrigin() == null || !SkillOrigin.curatorManagedCodes().contains(skill.getOrigin()))) {
            return "Skill is protected: not entrusted to autonomous maintenance";
        }
        return null;
    }

    public static class Denied extends RuntimeException {
        public Denied(String reason) { super(reason); }
    }

    public <T> T executeProtected(Long id, Long workspaceId, boolean autonomous, Function<SkillEntity, T> mutation) {
        return transactions.execute(status -> {
            SkillEntity fresh = mapper.selectForEvolution(id);
            requireAllowed(fresh, workspaceId, autonomous);
            return mutation.apply(fresh);
        });
    }

    /** Missing rows are allowed only for create; existing names, including builtins, are locked and checked. */
    public <T> T executeProtectedByName(String name, Long workspaceId, boolean autonomous,
                                      boolean allowMissing, Function<SkillEntity, T> mutation) {
        // Eligibility refusal is a read-only outcome. Throw it after the participating
        // template returns, so a caller can persist an audit-only suggestion in its transaction.
        record Outcome<T>(T value, String refusal) {}
        Outcome<T> outcome = transactions.execute(status -> {
            if (allowMissing) requireCreationWorkspace(workspaceId);
            SkillEntity fresh = mapper.selectNamedForEvolution(name, workspaceId);
            String refusal = fresh != null || !allowMissing ? denial(fresh, workspaceId, autonomous) : null;
            return refusal != null ? new Outcome<T>(null, refusal) : new Outcome<T>(mutation.apply(fresh), null);
        });
        if (outcome.refusal() != null) throw new Denied(outcome.refusal());
        return outcome.value();
    }

    /** Lessons are separate learning notes: unlocked builtin skills retain their existing Lesson capability. */
    public <T> T executeLessonWrite(String name, Long workspaceId, Function<SkillEntity, T> mutation) {
        return transactions.execute(status -> {
            SkillEntity fresh = mapper.selectNamedForEvolution(name, workspaceId);
            if (fresh == null) throw new Denied("Skill no longer exists");
            if (!Boolean.TRUE.equals(fresh.getBuiltin()) && !Objects.equals(workspaceId, fresh.getWorkspaceId())) {
                throw new Denied("Skill belongs to another workspace");
            }
            if (Boolean.TRUE.equals(fresh.getLocked())) throw new Denied("Skill is locked; Lesson changes are protected");
            return mutation.apply(fresh);
        });
    }

    public void requireAllowed(SkillEntity skill, Long workspaceId, boolean autonomous) {
        String reason = denial(skill, workspaceId, autonomous);
        if (reason != null) throw new Denied(reason);
    }

    /** Rollback repair runs after JDBC completion, with a new row lock protecting newer committed writes. */
    public <T> T executeRecovery(Long id, Function<SkillEntity,T> repair) {
        TransactionTemplate recovery = new TransactionTemplate(transactions.getTransactionManager());
        recovery.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return recovery.execute(status -> repair.apply(mapper.selectForEvolution(id)));
    }

    /** System cache reconciliation may restore canonical files, but never ingest locked disk changes. */
    public <T> T executeDiskIngest(Long id, Function<SkillEntity,T> ingestion, Function<SkillEntity,T> protectedResult) {
        return transactions.execute(status -> {
            SkillEntity fresh = mapper.selectForEvolution(id);
            return fresh == null || Boolean.TRUE.equals(fresh.getLocked())
                    ? protectedResult.apply(fresh) : ingestion.apply(fresh);
        });
    }

    /** Explicit user management is the sole lock setter; it serializes with every protected write. */
    public SkillEntity setLocked(Long id, Long workspaceId, boolean locked) {
        return transactions.execute(status -> {
            SkillEntity fresh = mapper.selectForEvolution(id);
            if (fresh == null || !Objects.equals(workspaceId, fresh.getWorkspaceId())) {
                throw new MateClawException("err.skill.not_found", 404, "Skill not found: " + id);
            }
            mapper.update(null, new LambdaUpdateWrapper<SkillEntity>()
                    .eq(SkillEntity::getId, id).set(SkillEntity::getLocked, locked));
            fresh.setLocked(locked);
            return fresh;
        });
    }
}
