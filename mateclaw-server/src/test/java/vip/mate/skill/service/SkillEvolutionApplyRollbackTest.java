package vip.mate.skill.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.DefaultTransactionStatus;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.audit.model.AuditEventEntity;
import vip.mate.audit.repository.AuditEventMapper;
import vip.mate.skill.lifecycle.SkillLifecycleService;
import vip.mate.skill.lifecycle.SkillSnapshotService;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.model.SkillFileEntity;
import vip.mate.skill.repository.SkillFileMapper;
import vip.mate.skill.repository.SkillMapper;
import vip.mate.skill.secret.SkillSecretService;
import vip.mate.skill.runtime.SkillRuntimeService;
import vip.mate.skill.runtime.SkillSecurityService;
import vip.mate.skill.workspace.SkillWorkspaceManager;
import vip.mate.skill.workspace.SkillWorkspaceProperties;
import vip.mate.tool.builtin.SkillManageTool;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SkillEvolutionApplyRollbackTest {
    @TempDir Path directory;
    private JdbcTemplate jdbc;
    private SkillEvolutionSuggestionService suggestions;
    private SkillEvolutionPolicy policy;
    private SkillMapper skills;
    private SkillFileService files;
    private SkillManageTool tool;
    private SkillRuntimeService runtime;
    private SkillWorkspaceProperties workspaceProperties;
    private Path root;
    private SkillSnapshotService snapshots;
    private DataSourceTransactionManager transactionManager;
    private boolean failDecision;
    private boolean failCommit;

    @BeforeEach
    void setup() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:apply_rollback_" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        createEntityTable("mate_skill", SkillEntity.class);
        createEntityTable("mate_skill_file", SkillFileEntity.class);
        createEntityTable("mate_audit_event", AuditEventEntity.class);
        MybatisConfiguration config = new MybatisConfiguration();
        config.addMapper(SkillMapper.class); config.addMapper(SkillFileMapper.class); config.addMapper(AuditEventMapper.class);
        config.addMapper(vip.mate.workspace.core.repository.WorkspaceMapper.class);
        jdbc.execute("CREATE TABLE mate_workspace(id BIGINT PRIMARY KEY,deleted INT DEFAULT 0)");
        jdbc.execute("INSERT INTO mate_workspace(id) VALUES(1)");
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source); factory.setConfiguration(config);
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        skills = session.getMapper(SkillMapper.class);
        files = spy(new SkillFileService(session.getMapper(SkillFileMapper.class)));
        AuditEventMapper storedAudit = session.getMapper(AuditEventMapper.class);
        AuditEventMapper audit = mock(AuditEventMapper.class, org.mockito.AdditionalAnswers.delegatesTo(storedAudit));
        doAnswer(call -> {
            AuditEventEntity event = call.getArgument(0);
            if (failDecision && event.getAction().equals("EVOLUTION_APPLIED")) throw new IllegalStateException("decision persistence failed");
            return storedAudit.insert(event);
        }).when(audit).insert(any(AuditEventEntity.class));
        DataSourceTransactionManager manager = new DataSourceTransactionManager(source) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                if (failCommit) {
                    failCommit = false; // only the rejected outer commit; recovery uses a healthy new transaction
                    // A database-rejected commit whose transaction has been rolled back by the database.
                    super.doRollback(status);
                    throw new org.springframework.transaction.TransactionSystemException("database rejected commit");
                }
                super.doCommit(status);
            }
        };
        transactionManager = manager;
        policy = new SkillEvolutionPolicy(skills, manager);
        var learning = new vip.mate.skill.lifecycle.SkillLifecycleProperties(); learning.setMaxAgentCreated(10);
        policy.configureLearningBudget(learning, session.getMapper(vip.mate.workspace.core.repository.WorkspaceMapper.class), audit);
        SkillWorkspaceProperties properties = new SkillWorkspaceProperties(); properties.setRoot(directory.toString());
        workspaceProperties = properties;
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        SkillWorkspaceManager workspace = new SkillWorkspaceManager(properties, events);
        SkillService skillService = new SkillService(skills, session.getMapper(SkillFileMapper.class), workspace,
                properties, mock(SkillSecretService.class), events, mock(SkillLifecycleService.class));
        runtime = mock(SkillRuntimeService.class);
        tool = new SkillManageTool(skillService, files, new SkillSecurityService(), workspace, runtime, events);
        tool.setEvolutionPolicy(policy);
        ObjectProvider<SkillManageTool> provider = mock(ObjectProvider.class); when(provider.getObject()).thenReturn(tool);
        snapshots = mock(SkillSnapshotService.class);
        var target = new SkillEvolutionSuggestionService(audit, skills, new ObjectMapper(), new SkillSecurityService(),
                files, snapshots, provider);
        ProxyFactory proxy = new ProxyFactory(target); proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        suggestions = (SkillEvolutionSuggestionService) proxy.getProxy();
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "suggestions", suggestions);
        SkillEntity skill = new SkillEntity(); skill.setId(1L); skill.setWorkspaceId(1L); skill.setName("sample");
        skill.setSkillContent("before"); skill.setOrigin("agent"); skill.setBuiltin(false); skill.setLocked(true);
        skills.insert(skill);
        root = workspace.resolveConventionPath("sample", 1L);
        Files.createDirectories(root); Files.writeString(root.resolve("SKILL.md"), "before");
    }

    private void createEntityTable(String name, Class<?> entity) {
        List<String> columns = new ArrayList<>();
        for (var field : entity.getDeclaredFields()) {
            String column = field.getName().replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
            String type = field.getType() == Long.class ? "BIGINT" : field.getType() == Boolean.class ? "BOOLEAN"
                    : field.getType() == Integer.class ? "INT" : field.getType() == LocalDateTime.class ? "TIMESTAMP" : "TEXT";
            columns.add(column + " " + type + (column.equals("id") ? " PRIMARY KEY" : column.equals("deleted") ? " DEFAULT 0" : ""));
        }
        jdbc.execute("CREATE TABLE " + name + "(" + String.join(",", columns) + ")");
    }

    private long propose(String action, String path) {
        suggestions.propose(skills.selectById(1L), action, "after", null, null, path, "locked",
                ChatOrigin.from(new org.springframework.ai.chat.model.ToolContext(Map.of())).withWorkspace(1L, directory.toString()));
        long id = Long.parseLong(suggestions.list(1L, 1L).getLast().id());
        policy.setLocked(1L, 1L, false);
        return id;
    }

    private Path lockedVictim() throws Exception {
        SkillEntity victim = new SkillEntity(); victim.setId(2L); victim.setWorkspaceId(1L); victim.setName("locked-victim");
        victim.setSkillContent("locked protocol"); victim.setOrigin("agent"); victim.setBuiltin(false); victim.setLocked(true);
        skills.insert(victim);
        Path victimRoot = directory.resolve("1/locked-victim");
        Files.createDirectories(victimRoot.resolve("scripts"));
        Files.writeString(victimRoot.resolve("SKILL.md"), "locked protocol");
        Files.writeString(victimRoot.resolve("scripts/run.sh"), "locked script");
        return victimRoot;
    }

    private org.springframework.ai.chat.model.ToolContext agentContext() {
        return ChatOrigin.from(new org.springframework.ai.chat.model.ToolContext(Map.of()))
                .withWorkspace(1L, directory.toString()).toToolContext();
    }

    @Test
    void automaticProtectedCreateKeepsReliableSuggestionWithoutApplying() {
        var result = tool.learnAs(vip.mate.skill.model.SkillOrigin.ROUTINE, "create", "sample", "better workflow",
                null, null, agentContext());
        assertFalse(result.applied());
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
        assertEquals("before", skills.selectById(1L).getSkillContent());
    }

    @Test
    void automaticPathRefusalKeepsSuggestionWithoutMutatingAlias() throws Exception {
        policy.setLocked(1L, 1L, false);
        Path victim = directory.resolve("victim.md"); Files.writeString(victim, "protected");
        Files.delete(root.resolve("SKILL.md")); Files.createSymbolicLink(root.resolve("SKILL.md"), victim);
        var result = tool.learnAs(vip.mate.skill.model.SkillOrigin.ROUTINE, "create", "sample", "better workflow",
                null, null, agentContext());
        assertFalse(result.applied());
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
        assertEquals("protected", Files.readString(victim));
    }

    @Test
    void failedAutomaticPromotionRestoresCreatedDiskProjectionAndCanonicalRow() throws Exception {
        Path created = root.getParent().resolve("learned");
        assertThrows(IllegalStateException.class, () -> new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(status -> {
            assertTrue(tool.learnAs(vip.mate.skill.model.SkillOrigin.ROUTINE, "create", "learned", "reusable workflow",
                    null, null, agentContext()).applied());
            assertTrue(Files.exists(created.resolve("SKILL.md")));
            throw new IllegalStateException("candidate write failed");
        }));
        assertNull(skills.selectNamedForEvolution("learned", 1L));
        assertFalse(Files.exists(created.resolve("SKILL.md")));
    }

    @Test
    void reviewedProtocolEditMustReachDiskBeforeBeingApplied() throws Exception {
        Path target = root.resolve("SKILL.md");
        long id = propose("edit", null);
        Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("r--------"));
        try {
            assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
            assertEquals("before", Files.readString(target));
            assertEquals("before", skills.selectById(1L).getSkillContent());
            assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
        } finally {
            Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void reviewedWriteMustReachDiskBeforeBeingApplied() throws Exception {
        Path target = root.resolve("scripts/run.sh");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "disk before");
        long id = propose("write_file", "scripts/run.sh");
        Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("r--------"));
        try {
            assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
            assertEquals("disk before", Files.readString(target));
            assertNull(files.getFile(1L, "scripts/run.sh"));
            assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM mate_audit_event WHERE action='EVOLUTION_APPLIED'", Integer.class));
        } finally {
            Files.setPosixFilePermissions(target, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void modelSupportingWriteCannotFollowSymlinkIntoLockedPackage() throws Exception {
        Path victim = lockedVictim(); policy.setLocked(1L, 1L, false);
        Files.createSymbolicLink(root.resolve("scripts"), victim.resolve("scripts"));
        String result = tool.skill_manage("write_file", "sample", "after", null, null, "scripts/run.sh", agentContext());
        assertTrue(result.startsWith("Error:"), result);
        assertEquals("locked script", Files.readString(victim.resolve("scripts/run.sh")));
        assertNull(files.getFile(1L, "scripts/run.sh"));
    }

    @Test
    void modelEditCannotFollowSymlinkSkillRootIntoLockedPackage() throws Exception {
        Path victim = lockedVictim(); policy.setLocked(1L, 1L, false);
        Files.delete(root.resolve("SKILL.md")); Files.delete(root); Files.createSymbolicLink(root, victim);
        String result = tool.skill_manage("edit", "sample", "after", null, null, null, agentContext());
        assertTrue(result.startsWith("Error:"), result);
        assertEquals("before", skills.selectById(1L).getSkillContent());
        assertEquals("locked protocol", Files.readString(victim.resolve("SKILL.md")));
    }

    @Test
    void modelCreateCannotFollowSymlinkAtMissingSkillRoot() throws Exception {
        Path victim = lockedVictim();
        Files.createSymbolicLink(directory.resolve("1/new-skill"), victim);
        String result = tool.skill_manage("create", "new-skill", "after", null, null, null, agentContext());
        assertTrue(result.startsWith("Error:"), result);
        assertNull(skills.selectNamedForEvolution("new-skill", 1L));
        assertEquals("locked protocol", Files.readString(victim.resolve("SKILL.md")));
    }

    @Test
    void reviewedSupportingWriteCannotFollowSymlinkIntoLockedPackage() throws Exception {
        Path victim = lockedVictim();
        long id = propose("write_file", "scripts/run.sh");
        Files.createSymbolicLink(root.resolve("scripts"), victim.resolve("scripts"));
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertEquals("locked script", Files.readString(victim.resolve("scripts/run.sh")));
        assertNull(files.getFile(1L, "scripts/run.sh"));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }

    @Test
    void reviewedEditCannotFollowSymlinkSkillRootIntoLockedPackage() throws Exception {
        Path victim = lockedVictim(); long id = propose("edit", null);
        Files.delete(root.resolve("SKILL.md")); Files.delete(root); Files.createSymbolicLink(root, victim);
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertEquals("before", skills.selectById(1L).getSkillContent());
        assertEquals("locked protocol", Files.readString(victim.resolve("SKILL.md")));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }

    @Test
    void configuredDeploymentRootMayRemainASymlink() throws Exception {
        Path alias = directory.resolve("deployment-root"); Files.createSymbolicLink(alias, directory);
        workspaceProperties.setRoot(alias.toString()); policy.setLocked(1L, 1L, false);
        String result = tool.skill_manage("edit", "sample", "after", null, null, null, agentContext());
        assertFalse(result.startsWith("Error:"), result);
        assertEquals("after", skills.selectById(1L).getSkillContent());
        assertEquals("after", Files.readString(root.resolve("SKILL.md")));
    }

    @Test
    void failedCanonicalSupportingUpsertCannotBeReportedAsApplied() {
        long id = propose("write_file", "references/new/note.md");
        doThrow(new IllegalStateException("injected canonical upsert failure")).when(files)
                .upsertFile(1L, "references/new/note.md", "after");
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertNull(files.getFile(1L, "references/new/note.md"));
        assertFalse(Files.exists(root.resolve("references/new/note.md")));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }

    @Test
    void mismatchedCanonicalSupportingBytesCannotBeReportedAsApplied() {
        long id = propose("write_file", "references/new/note.md");
        doAnswer(call -> {
            Object row = call.callRealMethod();
            jdbc.update("UPDATE mate_skill_file SET content='mismatched bytes' WHERE skill_id=1 AND file_path='references/new/note.md'");
            return row;
        }).when(files).upsertFile(1L, "references/new/note.md", "after");
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertNull(files.getFile(1L, "references/new/note.md"));
        assertFalse(Files.exists(root.resolve("references/new/note.md")));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }

    @Test
    void protocolMarkerSymlinkCannotAliasLockedPackageFile() throws Exception {
        Path victim = lockedVictim(); policy.setLocked(1L, 1L, false);
        Files.createSymbolicLink(root.resolve(vip.mate.skill.runtime.SkillContentReconciler.SYNC_MARKER), victim.resolve("SKILL.md"));
        doAnswer(call -> {
            new vip.mate.skill.runtime.SkillContentReconciler(skills).reconcile(call.getArgument(0), root);
            return null;
        }).when(runtime).rescanSingle(any(SkillEntity.class));
        String result = tool.skill_manage("edit", "sample", "after", null, null, null, agentContext());
        assertTrue(result.startsWith("Error:"), result);
        assertEquals("before", skills.selectById(1L).getSkillContent());
        assertEquals("locked protocol", Files.readString(victim.resolve("SKILL.md")));
        String supporting = tool.skill_manage("write_file", "sample", "after", null, null, "references/note.md", agentContext());
        assertTrue(supporting.startsWith("Error:"), supporting);
        assertNull(files.getFile(1L, "references/note.md"));
    }

    @Test
    void decisionFailureRestoresExistingCanonicalSkillAndLeavesUnrelatedFiles() throws Exception {
        Path unrelated = Files.createDirectories(directory.resolve("1/other")).resolve("SKILL.md");
        Files.writeString(unrelated, "unrelated");
        long id = propose("edit", null); failDecision = true;
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertEquals("before", skills.selectById(1L).getSkillContent());
        assertEquals("before", Files.readString(root.resolve("SKILL.md")));
        assertEquals("unrelated", Files.readString(unrelated));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
        assertFalse(skills.selectById(1L).getLocked());
    }

    @Test
    void decisionFailureRestoresExistingSupportingFile() throws Exception {
        Path file = root.resolve("references/existing.md"); Files.createDirectories(file.getParent()); Files.writeString(file, "before file");
        files.upsertFile(1L, "references/existing.md", "before file");
        long id = propose("write_file", "references/existing.md"); failDecision = true;
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertEquals("before file", files.getFile(1L, "references/existing.md").getContent());
        assertEquals("before file", Files.readString(file));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }

    @Test
    void decisionFailureRemovesNewSupportingFile() {
        long id = propose("write_file", "references/new/note.md"); failDecision = true;
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertNull(files.getFile(1L, "references/new/note.md"));
        assertFalse(Files.exists(root.resolve("references/new/note.md")));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }

    @Test
    void rollbackRepairPreservesNewerCommittedCanonicalContent() throws Exception {
        long id = propose("edit", null);
        when(snapshots.captureRequired(any(), any())).thenAnswer(call -> {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override public void afterCompletion(int status) {
                            if (status == STATUS_COMMITTED) return;
                            var transaction = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
                            transaction.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                            transaction.execute(ignored -> {
                                skills.selectForEvolution(1L);
                                jdbc.update("UPDATE mate_skill SET skill_content='newer committed' WHERE id=1");
                                return null;
                            });
                        }
                    });
            return null;
        });
        failDecision = true;
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        assertEquals("newer committed", skills.selectById(1L).getSkillContent());
        assertEquals("newer committed", Files.readString(root.resolve("SKILL.md")));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }

    @Test
    void rejectedDatabaseCommitAlsoRestoresDiskAndLeavesSuggestionPending() throws Exception {
        long id = propose("edit", null); failCommit = true;
        assertThrows(RuntimeException.class, () -> suggestions.decide(1L, id, 1L, true));
        failCommit = false;
        assertEquals("before", skills.selectById(1L).getSkillContent());
        assertEquals("before", Files.readString(root.resolve("SKILL.md")));
        assertEquals("pending", suggestions.list(1L, 1L).getFirst().status());
    }
}
