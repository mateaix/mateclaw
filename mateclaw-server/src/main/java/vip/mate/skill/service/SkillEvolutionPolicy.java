package vip.mate.skill.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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
        return transactions.execute(status -> {
            SkillEntity fresh = mapper.selectNamedForEvolution(name, workspaceId);
            if (fresh != null || !allowMissing) requireAllowed(fresh, workspaceId, autonomous);
            return mutation.apply(fresh);
        });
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
