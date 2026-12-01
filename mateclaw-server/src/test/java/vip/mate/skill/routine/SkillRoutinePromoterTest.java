package vip.mate.skill.routine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.session.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.core.JdbcTemplate;
import vip.mate.skill.service.SkillLearningResult;
import vip.mate.skill.service.SkillEvolutionPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.skill.model.SkillOrigin;
import vip.mate.skill.routine.model.SkillRoutineCandidateEntity;
import vip.mate.skill.routine.repository.SkillRoutineCandidateMapper;
import vip.mate.tool.builtin.SkillManageTool;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.model.MessageEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SkillRoutinePromoterTest {
    private SkillRoutineCandidateMapper mapper;
    private ConversationService conversations;
    private SkillManageTool tool;
    private ChatModel model;
    private SkillRoutinePromoter promoter;
    private SkillRoutineCandidateEntity candidate;
    private SkillRoutineProperties properties;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new Configuration(), ""), SkillRoutineCandidateEntity.class);
    }

    @BeforeEach
    void setUp() {
        mapper = mock(SkillRoutineCandidateMapper.class);
        conversations = mock(ConversationService.class);
        tool = mock(SkillManageTool.class);
        model = mock(ChatModel.class);
        AgentGraphBuilder builder = mock(AgentGraphBuilder.class);
        when(builder.buildRuntimeChatModel(any())).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("{\"name\":\"sample\",\"content\":\"Reusable workflow\"}")))));
        properties = new SkillRoutineProperties();
        promoter = new SkillRoutinePromoter(mapper, conversations, tool,
                mock(ModelConfigService.class), builder, properties, new ObjectMapper());
        candidate = new SkillRoutineCandidateEntity();
        candidate.setId(1L);
        candidate.setWorkspaceId(7L);
        candidate.setAgentId(2L);
        candidate.setSignature("weekly report");
        candidate.setStatus(SkillRoutineCandidateEntity.STATUS_OBSERVING);
        candidate.setOccurrenceCount(5);
        candidate.setDistinctDayCount(3);
        candidate.setSampleConversations("[\"conversation\"]");
        when(mapper.selectForPromotion(1L, 7L, 2L)).thenReturn(candidate);
        configurePolicy();
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        promoter.setTransactionManager(transactions);
        ConversationEntity conversation = new ConversationEntity();
        conversation.setWorkspaceId(7L);
        when(conversations.findByConversationId("conversation")).thenReturn(conversation);
        MessageEntity message = new MessageEntity();
        message.setRole("user");
        message.setContent("Prepare my weekly report");
        when(conversations.listMessages("conversation")).thenReturn(List.of(message));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "Error: skill 'sample' already exists.",
            "Error: creation rejected",
            "Security scan BLOCKED: unsafe content",
            "Error: EVOLUTION_SUGGESTED pending approval",
            "Suggestion recorded for review",
            ""
    })
    void unsuccessfulCreationLeavesCandidateObserving(String result) {
        creationReturns(result);
        assertFalse(promoter.promoteCandidate(candidate));
        verify(mapper, never()).markPromotedIfStatus(any(), any(), any(), any(), any(), any());
        assertObserving();
    }

    @Test
    void successfulCreationPersistsPromotionOnce() {
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenReturn(1);
        assertTrue(promoter.promoteCandidate(candidate));
        ArgumentCaptor<java.time.LocalDateTime> written = ArgumentCaptor.forClass(java.time.LocalDateTime.class);
        verify(mapper).markPromotedIfStatus(eq(1L), eq(7L), eq(2L), eq("observing"), eq("sample"), written.capture());
        assertNotNull(written.getValue());
        assertEquals(SkillRoutineCandidateEntity.STATUS_PROMOTED, candidate.getStatus());
        verify(tool).skillManageAs(eq(SkillOrigin.ROUTINE), eq("create"), eq("sample"),
                eq("Reusable workflow"), isNull(), isNull(), isNull(), any(ToolContext.class));
    }

    @Test
    void zeroRowUpdateDoesNotReportOrMutatePromotion() {
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenReturn(0);
        assertFalse(promoter.promoteCandidate(candidate));
        assertObserving();
    }

    @Test
    void thrownCreationDoesNotPersistPromotion() {
        when(tool.skillManageAs(any(), anyString(), anyString(), anyString(), isNull(), isNull(), isNull(), any()))
                .thenThrow(new IllegalStateException("write failed"));
        assertThrows(IllegalStateException.class, () -> promoter.promoteCandidate(candidate));
        verify(mapper, never()).markPromotedIfStatus(any(), any(), any(), any(), any(), any());
        assertObserving();
    }

    @Test
    void thrownCandidateUpdateDoesNotMutateCandidate() {
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("write failed"));
        assertThrows(IllegalStateException.class, () -> promoter.promoteCandidate(candidate));
        assertObserving();
    }

    @Test
    void foreignWorkspaceEvidenceNeverReachesModelOrTool() {
        ConversationEntity foreign = new ConversationEntity();
        foreign.setWorkspaceId(8L);
        when(conversations.findByConversationId("conversation")).thenReturn(foreign);
        assertFalse(promoter.promoteCandidate(candidate));
        verify(conversations, never()).listMessages(anyString());
        verifyNoInteractions(model, tool, mapper);
        assertObserving();
    }

    @Test
    void automaticPromotionUsesBudgetedEntryAndRetainsDeferredCandidate() {
        automaticTransaction();
        doReturn(new SkillLearningResult(SkillLearningResult.Status.DEFERRED, "budget reached"))
                .when(tool).learnAs(any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, promoter.promoteQualified());
        verify(tool).learnAs(eq(SkillOrigin.ROUTINE), eq("create"), eq("sample"), any(), isNull(), isNull(), any());
        verify(tool, never()).skillManageAs(any(), any(), any(), any(), any(), any(), any(), any());
        verify(mapper, never()).markPromotedIfStatus(any(), any(), any(), any(), any(), any());
        assertObserving();
    }

    @Test
    void explicitPromotionAllowsDismissedCandidate() {
        candidate.setStatus(SkillRoutineCandidateEntity.STATUS_DISMISSED);
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenReturn(1);
        assertTrue(promoter.promoteCandidate(candidate));
        verify(mapper).markPromotedIfStatus(eq(1L), eq(7L), eq(2L), eq("dismissed"), eq("sample"), any());
    }

    @Test
    void explicitPromotionDoesNotOverwriteAnAlreadyPromotedCandidate() {
        SkillRoutineCandidateEntity fresh = new SkillRoutineCandidateEntity();
        fresh.setStatus(SkillRoutineCandidateEntity.STATUS_PROMOTED);
        fresh.setPromotedSkillName("other");
        when(mapper.selectForPromotion(1L, 7L, 2L)).thenReturn(fresh);
        assertFalse(promoter.promoteCandidate(candidate));
        verifyNoInteractions(tool);
        assertObserving();
    }

    @Test
    void manualPromotionBypassesBackgroundEntry() {
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenReturn(1);
        assertTrue(promoter.promoteCandidate(candidate));
        verify(tool, never()).learnAs(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void automaticCreateAndCandidateWriteCommitTogether() {
        JdbcTemplate jdbc = automaticTransaction();
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            assertObserving(); // caller state is only changed after commit
            return jdbc.update("insert into promoted_candidate values (1)");
        });
        assertEquals(1, promoter.promoteQualified());
        assertEquals(1, jdbc.queryForObject("select count(*) from learned_skill", Integer.class));
        assertEquals(1, jdbc.queryForObject("select count(*) from promoted_candidate", Integer.class));
        assertEquals(SkillRoutineCandidateEntity.STATUS_PROMOTED, candidate.getStatus());
    }

    @Test
    void automaticCandidateWriteFailureRollsBackCreatedSkill() {
        JdbcTemplate jdbc = automaticTransaction();
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenReturn(0);
        assertEquals(0, promoter.promoteQualified());
        assertEquals(0, jdbc.queryForObject("select count(*) from learned_skill", Integer.class));
        assertObserving();
    }

    @Test
    void budgetDeferralCommitsDecisionWithoutPromotingCandidate() {
        JdbcTemplate jdbc = automaticTransaction();
        jdbc.execute("create table budget_decision (id int primary key)");
        doAnswer(invocation -> {
            jdbc.update("insert into budget_decision values (1)");
            return new SkillLearningResult(SkillLearningResult.Status.DEFERRED, "budget reached");
        }).when(tool).learnAs(any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, promoter.promoteQualified());
        assertEquals(1, jdbc.queryForObject("select count(*) from budget_decision", Integer.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from learned_skill", Integer.class));
        verify(mapper, never()).markPromotedIfStatus(any(), any(), any(), any(), any(), any());
        assertObserving();
    }

    @Test
    void automaticRejectedCreationRollsBackItsWrites() {
        JdbcTemplate jdbc = automaticTransaction();
        doAnswer(invocation -> {
            jdbc.update("insert into learned_skill values (1)");
            return new SkillLearningResult(SkillLearningResult.Status.REJECTED, "write rejected");
        }).when(tool).learnAs(any(), any(), any(), any(), any(), any(), any());
        assertEquals(0, promoter.promoteQualified());
        assertEquals(0, jdbc.queryForObject("select count(*) from learned_skill", Integer.class));
        verify(mapper, never()).markPromotedIfStatus(any(), any(), any(), any(), any(), any());
        assertObserving();
    }

    @Test
    void commitFailureLeavesCandidateObserving() {
        properties.setEnabled(true);
        when(mapper.selectList(any())).thenReturn(List.of(candidate));
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        doThrow(new IllegalStateException("commit failed")).when(manager).commit(any());
        promoter.setTransactionManager(manager);
        when(tool.learnAs(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new SkillLearningResult(SkillLearningResult.Status.APPLIED, "created"));
        when(mapper.markPromotedIfStatus(any(), any(), any(), any(), any(), any())).thenReturn(1);
        assertEquals(0, promoter.promoteQualified());
        verify(manager).commit(any());
        assertObserving();
    }

    @ParameterizedTest
    @ValueSource(strings = {"status='dismissed'", "status='promoted', promoted_skill_name='other'",
            "workspace_id=8", "agent_id=3", "deleted=1", "DELETE"})
    void changedCandidateDuringSynthesisPreventsAutomaticCreation(String change) throws Exception {
        concurrentCandidateChange(change, false, false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"status='dismissed'", "status='promoted', promoted_skill_name='other'",
            "workspace_id=8", "agent_id=3", "deleted=1", "DELETE"})
    void changedCandidateDuringCreationRollsBackSkill(String change) throws Exception {
        concurrentCandidateChange(change, true, false);
    }

    @Test
    void concurrentEvidenceUpdateIsPreserved() throws Exception {
        concurrentCandidateChange("occurrence_count=9, representative_text='new evidence'", true, true);
    }

    private void concurrentCandidateChange(String change, boolean duringCreation, boolean succeeds) throws Exception {
        DriverManagerDataSource ds = new DriverManagerDataSource("jdbc:h2:mem:dismiss_probe-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        java.util.List<String> columns = new java.util.ArrayList<>();
        for (var f : SkillRoutineCandidateEntity.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            String col = f.getName().replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
            String type = f.getType() == Long.class ? "BIGINT" : f.getType() == Integer.class ? "INT" : f.getType() == java.time.LocalDateTime.class ? "TIMESTAMP" : "VARCHAR(4096)";
            columns.add(col + " " + type + (col.equals("id") ? " PRIMARY KEY" : ""));
        }
        jdbc.execute("create table mate_skill_routine_candidate (" + String.join(",", columns) + ")");
        jdbc.execute("create table learned_skill(id int primary key)");
        var config = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(SkillRoutineCandidateMapper.class);
        var factory = new com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean();
        factory.setDataSource(ds); factory.setConfiguration(config);
        var realMapper = new org.mybatis.spring.SqlSessionTemplate(factory.getObject()).getMapper(SkillRoutineCandidateMapper.class);
        candidate.setLastSeenAt(java.time.LocalDateTime.now());
        candidate.setDeleted(0);
        realMapper.insert(candidate);
        var builder = mock(AgentGraphBuilder.class);
        when(builder.buildRuntimeChatModel(any())).thenReturn(model);
        properties.setEnabled(true);
        properties.setMinOccurrences(1); properties.setMinDistinctDays(1);
        promoter = new SkillRoutinePromoter(realMapper, conversations, tool, mock(ModelConfigService.class), builder, properties, new ObjectMapper());
        promoter.setTransactionManager(new DataSourceTransactionManager(ds));
        configurePolicy();
        Runnable mutate = () -> {
            java.util.concurrent.ExecutorService worker = java.util.concurrent.Executors.newSingleThreadExecutor();
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            try {
                var write = worker.submit(() -> {
                    start.countDown();
                    return jdbc.update(change.equals("DELETE") ? "delete from mate_skill_routine_candidate where id=1"
                            : "update mate_skill_routine_candidate set " + change + " where id=1");
                });
                assertTrue(start.await(5, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(1, write.get(5, java.util.concurrent.TimeUnit.SECONDS));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            } finally {
                worker.shutdownNow();
            }
        };
        when(model.call(any(Prompt.class))).thenAnswer(inv -> {
            if (!duringCreation) mutate.run();
            return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"name\":\"sample\",\"content\":\"Reusable workflow\"}"))));
        });
        when(tool.learnAs(any(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            jdbc.update("insert into learned_skill values(1)");
            if (duringCreation) mutate.run();
            return new SkillLearningResult(SkillLearningResult.Status.APPLIED, "created");
        });
        assertEquals(succeeds ? 1 : 0, promoter.promoteQualified());
        assertEquals(succeeds ? 1 : 0, jdbc.queryForObject("select count(*) from learned_skill", Integer.class));
        if (succeeds) {
            assertEquals(9, realMapper.selectById(1L).getOccurrenceCount());
            assertEquals("new evidence", realMapper.selectById(1L).getRepresentativeText());
            assertEquals("promoted", realMapper.selectById(1L).getStatus());
        } else {
            assertEquals(SkillRoutineCandidateEntity.STATUS_OBSERVING, candidate.getStatus());
            if (change.startsWith("status='promoted'")) {
                assertEquals("other", realMapper.selectById(1L).getPromotedSkillName());
            }
        }
    }

    private void configurePolicy() {
        SkillEvolutionPolicy policy = mock(SkillEvolutionPolicy.class);
        doAnswer(invocation -> ((java.util.function.Supplier<?>) invocation.getArgument(1)).get())
                .when(policy).executeCreation(any(), any());
        promoter.setEvolutionPolicy(policy);
    }

    private JdbcTemplate automaticTransaction() {
        properties.setEnabled(true);
        when(mapper.selectList(any())).thenReturn(List.of(candidate));
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:routine-" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table learned_skill (id int primary key)");
        jdbc.execute("create table promoted_candidate (id int primary key)");
        promoter.setTransactionManager(new DataSourceTransactionManager(dataSource));
        when(tool.learnAs(any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            jdbc.update("insert into learned_skill values (1)");
            return new SkillLearningResult(SkillLearningResult.Status.APPLIED, "created");
        });
        return jdbc;
    }

    private void creationReturns(String result) {
        when(tool.skillManageAs(any(), anyString(), anyString(), anyString(), isNull(), isNull(), isNull(), any()))
                .thenReturn(result);
    }

    private void assertObserving() {
        assertEquals(SkillRoutineCandidateEntity.STATUS_OBSERVING, candidate.getStatus());
        assertNull(candidate.getPromotedSkillName());
        assertNull(candidate.getPromotedAt());
    }
}
