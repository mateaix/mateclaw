package vip.mate.memory.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import vip.mate.memory.MemoryProperties;
import vip.mate.memory.scheduler.DreamingScheduler;
import vip.mate.memory.service.MemoryEmergenceService;
import vip.mate.memory.service.MemoryRecallService;
import vip.mate.memory.service.MemorySummarizationService;
import vip.mate.memory.service.StructuredMemoryConsolidationService;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.document.WorkspaceFileService;

import java.util.List;

import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

@ExtendWith(MockitoExtension.class)
class MemorySummarizationAuthorizationTest {
    @Mock private MemoryEmergenceService emergence;
    @Mock private MemorySummarizationService summaries;
    @Mock private MemoryRecallService recall;
    @Mock private MemoryProperties properties;
    @Mock private DreamingScheduler scheduler;
    @Mock private WorkspaceFileService files;
    @Mock private StructuredMemoryConsolidationService consolidation;
    @Mock private ConversationService conversations;
    @InjectMocks private MemoryController controller;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void unauthenticatedRequestIsDeniedBeforeExtraction() throws Exception {
        mvc.perform(post("/api/v1/memory/7/summarize/source"))
                .andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(conversations, summaries);
    }

    @Test
    void anonymousAuthenticationIsDeniedBeforeExtraction() throws Exception {
        var anonymous = new AnonymousAuthenticationToken("test", "anonymousUser",
                List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS")));
        mvc.perform(post("/api/v1/memory/7/summarize/source").principal(anonymous))
                .andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(conversations, summaries);
    }

    @Test
    void foreignConversationIsDeniedBeforeExtraction() throws Exception {
        mvc.perform(post("/api/v1/memory/7/summarize/source").principal(auth("bob")))
                .andExpect(jsonPath("$.code").value(403));
        verify(conversations).isConversationOwner("source", "bob");
        verifyNoInteractions(summaries);
    }

    @Test
    void ownerRequestUsesSourceResolvingEntryPoint() throws Exception {
        when(conversations.isConversationOwner("source", "alice")).thenReturn(true);
        mvc.perform(post("/api/v1/memory/7/summarize/source").principal(auth("alice")))
                .andExpect(jsonPath("$.data.status").value("completed"));
        verify(summaries).analyzeAndUpdateMemory(7L, "source");
    }

    @Test
    void authorizedAdministratorDoesNotSupplyDestinationOwner() throws Exception {
        when(conversations.isConversationOwner("source", "admin")).thenReturn(true);
        mvc.perform(post("/api/v1/memory/7/summarize/source").principal(auth("admin")))
                .andExpect(jsonPath("$.data.status").value("completed"));
        verify(summaries).analyzeAndUpdateMemory(7L, "source");
    }

    @Test
    void invalidSourceReturnsValidationFailure() throws Exception {
        when(conversations.isConversationOwner("source", "alice")).thenReturn(true);
        doThrow(new IllegalArgumentException("private routing detail"))
                .when(summaries).analyzeAndUpdateMemory(7L, "source");
        mvc.perform(post("/api/v1/memory/7/summarize/source").principal(auth("alice")))
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.msg").value("会话不可用于该智能体的记忆提取"));
    }

    @Test
    void unauthenticatedPrincipalObjectIsDeniedBeforeExtraction() throws Exception {
        var unauthenticated = UsernamePasswordAuthenticationToken.unauthenticated("alice", "");
        mvc.perform(post("/api/v1/memory/7/summarize/source").principal(unauthenticated))
                .andExpect(jsonPath("$.code").value(403));
        verifyNoInteractions(conversations, summaries);
    }

    private UsernamePasswordAuthenticationToken auth(String username) {
        return UsernamePasswordAuthenticationToken.authenticated(username, "", List.of());
    }
}
