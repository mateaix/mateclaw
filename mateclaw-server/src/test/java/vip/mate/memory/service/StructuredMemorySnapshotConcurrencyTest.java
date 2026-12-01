package vip.mate.memory.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import vip.mate.workspace.document.event.WorkspaceFileChangedEvent;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.memory.MemoryProperties;
import vip.mate.workspace.document.WorkspaceFileService;
import vip.mate.workspace.document.repository.WorkspaceFileMapper;

import java.util.List;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@Timeout(15)
class StructuredMemorySnapshotConcurrencyTest {
    private static final String BASELINE = "## language\nEnglish\n> Source: user | Updated: 2026-01-01\n\n"
            + "## style\nConcise\n> Source: user | Updated: 2026-01-02";
    private JdbcTemplate jdbc;
    private WorkspaceFileService workspace;
    private MemoryProperties properties;
    private DataSourceTransactionManager transactions;
    private ApplicationEventPublisher publisher;
    private ExecutorService workers;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:snapshot_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("""
                CREATE TABLE mate_workspace_file (
                  id BIGINT PRIMARY KEY, agent_id BIGINT NOT NULL, filename VARCHAR(256) NOT NULL,
                  content CLOB, file_size BIGINT DEFAULT 0, enabled BOOLEAN DEFAULT FALSE,
                  sort_order INT DEFAULT 0, owner_key VARCHAR(256) DEFAULT '', scope VARCHAR(16) DEFAULT 'TEAM',
                  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP, update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                  deleted INT DEFAULT 0, UNIQUE(agent_id, filename, owner_key))
                """);
        var configuration = new MybatisConfiguration();
        configuration.addMapper(WorkspaceFileMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var template = new SqlSessionTemplate(factory.getObject());
        publisher = mock(ApplicationEventPublisher.class);
        var target = new WorkspaceFileService(template.getMapper(WorkspaceFileMapper.class), publisher);
        transactions = new DataSourceTransactionManager(source);
        var proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(transactions,
                new AnnotationTransactionAttributeSource()));
        workspace = (WorkspaceFileService) proxy.getProxy();
        properties = new MemoryProperties();
        properties.setStructuredConsolidationMinEntries(2);
        workers = Executors.newFixedThreadPool(2);
    }

    @AfterEach
    void close() {
        workers.shutdownNow();
        jdbc.execute("DROP ALL OBJECTS");
    }

    @ParameterizedTest
    @CsvSource({"add,shared", "correct,shared", "forget,shared", "delete,shared", "recreate,shared",
            "case,shared", "space,shared", "add,personal", "correct,personal", "forget,personal",
            "delete,personal", "recreate,personal", "case,personal", "space,personal"})
    void concurrentUserChangeSurvivesStaleModelResult(String operation, String bucket) {
        String owner = "personal".equals(bucket) ? "user:alice" : null;
        seed(owner);
        var writer = memory();
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            // A separate service/thread must finish while the model call is still running.
            workers.submit(() -> mutate(writer, owner, operation)).get(3, TimeUnit.SECONDS);
            return reply();
        });
        var stats = consolidator(memory(), model).consolidateAgent(7L);
        assertEquals(0, stats.updated);
        assertEquals(0, stats.failed);
        assertEquals(1, stats.skippedConflict);
        String current = jdbc.query("SELECT content FROM mate_workspace_file", result ->
                result.next() ? result.getString(1) : null);
        switch (operation) {
            case "add" -> assertTrue(current.contains("new-fact"));
            case "correct" -> assertTrue(current.contains("Chinese"));
            case "forget" -> assertFalse(current.contains("## language"));
            case "delete" -> assertEquals(null, current);
            case "recreate" -> {
                assertEquals(BASELINE, current);
                assertEquals(2L, jdbc.queryForObject("SELECT id FROM mate_workspace_file", Long.class));
            }
            case "case" -> assertEquals(BASELINE.replace("English", "english"), current);
            case "space" -> assertEquals(BASELINE + " ", current);
            default -> throw new AssertionError(operation);
        }
    }

    @Test
    void twoIndependentConsolidatorsHaveOneWinner() throws Exception {
        seed(null);
        var ready = new CyclicBarrier(2);
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            ready.await(3, TimeUnit.SECONDS);
            return reply();
        });
        var first = workers.submit(() -> consolidator(memory(), model).consolidateAgent(7L));
        var second = workers.submit(() -> consolidator(memory(), model).consolidateAgent(7L));
        assertEquals(1, first.get(5, TimeUnit.SECONDS).updated + second.get(5, TimeUnit.SECONDS).updated);
    }

    @Test
    void unchangedBaselineIsConsolidatedAndKeepsDates() {
        seed(null);
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(reply());
        var stats = consolidator(memory(), model).consolidateAgent(7L);
        assertEquals(1, stats.updated);
        String result = workspace.getFile(7L, "structured/user.md").getContent();
        assertTrue(result.contains("Updated: 2026-01-01"));
        assertEquals(1, memory().countEntries(result));
    }

    @Test
    void rollbackRestoresContentAndDoesNotPublishChange() {
        seed(null);
        var baseline = workspace.readSnapshot(7L, "structured/user.md", null);
        new TransactionTemplate(transactions).execute(status -> {
            assertTrue(workspace.replaceSnapshotContent(baseline, "tentative content"));
            verifyNoInteractions(publisher);
            status.setRollbackOnly();
            return null;
        });
        assertEquals(BASELINE, workspace.getFile(7L, "structured/user.md").getContent());
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @CsvSource({"shared,true", "personal,false"})
    void changeEventIsPublishedOnlyAfterCommitAndPreservesMetadata(String bucket, boolean shared) {
        String owner = shared ? null : "user:alice";
        seed(owner);
        jdbc.update("UPDATE mate_workspace_file SET enabled=TRUE, sort_order=19 WHERE id=1");
        var baseline = workspace.readSnapshot(7L, "structured/user.md", owner);
        new TransactionTemplate(transactions).execute(status -> {
            assertTrue(workspace.replaceSnapshotContent(baseline, "中文"));
            verifyNoInteractions(publisher);
            return null;
        });
        verify(publisher).publishEvent(argThat((Object event) -> event instanceof WorkspaceFileChangedEvent changed
                && changed.agentId().equals(7L) && changed.filename().equals("structured/user.md")
                && changed.affectsSystemPrompt() == shared));
        assertEquals(6L, jdbc.queryForObject("SELECT file_size FROM mate_workspace_file", Long.class));
        assertEquals(true, jdbc.queryForObject("SELECT enabled FROM mate_workspace_file", Boolean.class));
        assertEquals(19, jdbc.queryForObject("SELECT sort_order FROM mate_workspace_file", Integer.class));
        assertEquals(baseline.scope(), jdbc.queryForObject("SELECT scope FROM mate_workspace_file", String.class));
        assertEquals(baseline.ownerKey(), jdbc.queryForObject("SELECT owner_key FROM mate_workspace_file", String.class));
    }

    @Test
    void databaseWriteFailureRollsBackWithoutPublishing() {
        seed(null);
        var baseline = workspace.readSnapshot(7L, "structured/user.md", null);
        jdbc.execute("ALTER TABLE mate_workspace_file ADD CONSTRAINT small_size CHECK (file_size < 100)");
        assertThrows(RuntimeException.class, () -> workspace.replaceSnapshotContent(baseline, "x".repeat(200)));
        assertEquals(BASELINE, workspace.getFile(7L, "structured/user.md").getContent());
        verifyNoInteractions(publisher);
    }

    @ParameterizedTest
    @CsvSource({"owner_key,'user:bob'", "scope,GLOBAL", "filename,other.md", "agent_id,99", "deleted,1"})
    void reattributedOrDeletedRowCannotBeReplaced(String field, String value) {
        seed("user:alice");
        var baseline = workspace.readSnapshot(7L, "structured/user.md", "user:alice");
        // Field names are fixed test cases, not application input.
        jdbc.update("UPDATE mate_workspace_file SET " + field + "=? WHERE id=1", value);
        assertFalse(workspace.replaceSnapshotContent(baseline, "stale model result"));
        assertEquals(BASELINE, jdbc.queryForObject("SELECT content FROM mate_workspace_file", String.class));
        verifyNoInteractions(publisher);
    }

    @Test
    void aDifferentOwnersUpdateDoesNotInvalidateThisBucket() {
        seed("user:alice");
        var baseline = workspace.readSnapshot(7L, "structured/user.md", "user:alice");
        jdbc.update("INSERT INTO mate_workspace_file(id,agent_id,filename,owner_key,scope,content) VALUES(2,7,?,?,?,?)",
                "structured/user.md", "user:bob", "PERSONAL", "bob's unrelated memory");
        assertTrue(workspace.replaceSnapshotContent(baseline, "alice's consolidated memory"));
        assertEquals("bob's unrelated memory", workspace.getMemoryFile(7L, "structured/user.md", "user:bob").getContent());
    }

    @Test
    void snapshotCannotBeAppliedToADifferentTypeOrOwner() {
        seed("user:alice");
        var baseline = workspace.readSnapshot(7L, "structured/user.md", "user:alice");
        var entries = new LinkedHashMap<String, String>();
        entries.put("k", "v");
        assertFalse(memory().replaceTypeEntriesIfUnchanged(7L, "user", "user:bob", entries, "test", baseline));
        assertFalse(memory().replaceTypeEntriesIfUnchanged(7L, "feedback", "user:alice", entries, "test", baseline));
        assertEquals(BASELINE, workspace.getMemoryFile(7L, "structured/user.md", "user:alice").getContent());
        verifyNoInteractions(publisher);
    }

    @Test
    void competingReplacementWaitsForCommitThenRejectsStaleSnapshot() throws Exception {
        seed(null);
        var baseline = workspace.readSnapshot(7L, "structured/user.md", null);
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var first = workers.submit(() -> new TransactionTemplate(transactions).execute(status -> {
            boolean changed = workspace.replaceSnapshotContent(baseline, "first committed result");
            written.countDown();
            try {
                assertTrue(release.await(3, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return changed;
        }));
        assertTrue(written.await(3, TimeUnit.SECONDS));
        var second = workers.submit(() -> {
            started.countDown();
            return workspace.replaceSnapshotContent(baseline, "second stale result");
        });
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(150, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(first.get(3, TimeUnit.SECONDS));
        assertFalse(second.get(3, TimeUnit.SECONDS));
        assertEquals("first committed result", workspace.getFile(7L, "structured/user.md").getContent());
    }

    private void seed(String owner) {
        jdbc.update("INSERT INTO mate_workspace_file(id,agent_id,filename,owner_key,scope,content) VALUES(1,7,?,?,?,?)",
                "structured/user.md", owner == null ? "" : owner, owner == null ? "TEAM" : "PERSONAL", BASELINE);
    }

    private void mutate(StructuredMemoryService writer, String owner, String operation) {
        switch (operation) {
            case "add" -> writer.remember(7L, "user", "new-fact", "Newest preference", "user", owner);
            case "correct" -> writer.remember(7L, "user", "language", "Chinese", "user", owner);
            case "forget" -> writer.forget(7L, "user", "language", owner);
            case "delete" -> jdbc.update("DELETE FROM mate_workspace_file WHERE id=1");
            case "recreate" -> {
                jdbc.update("DELETE FROM mate_workspace_file WHERE id=1");
                jdbc.update("INSERT INTO mate_workspace_file(id,agent_id,filename,owner_key,scope,content) VALUES(2,7,?,?,?,?)",
                        "structured/user.md", owner == null ? "" : owner, owner == null ? "TEAM" : "PERSONAL", BASELINE);
            }
            case "case" -> jdbc.update("UPDATE mate_workspace_file SET content=? WHERE id=1", BASELINE.replace("English", "english"));
            case "space" -> jdbc.update("UPDATE mate_workspace_file SET content=? WHERE id=1", BASELINE + " ");
            default -> throw new AssertionError(operation);
        }
    }

    private StructuredMemoryService memory() {
        return new StructuredMemoryService(workspace, mock(ApplicationEventPublisher.class), properties);
    }

    private StructuredMemoryConsolidationService consolidator(StructuredMemoryService memory, ChatModel model) {
        var builder = mock(AgentGraphBuilder.class);
        when(builder.buildRuntimeChatModel(any())).thenReturn(model);
        return new StructuredMemoryConsolidationService(memory, mock(ModelConfigService.class), builder, properties);
    }

    private ChatResponse reply() {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(
                "{\"shouldUpdate\":true,\"entries\":[{\"key\":\"language\",\"content\":\"English\"}],\"reason\":\"merge\"}"))));
    }
}
