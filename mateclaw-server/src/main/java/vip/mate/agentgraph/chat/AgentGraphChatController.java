package vip.mate.agentgraph.chat;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import vip.mate.agentgraph.chat.ChatDtos.Actor;
import vip.mate.agentgraph.chat.ChatDtos.Approval;
import vip.mate.agentgraph.chat.ChatDtos.Conversation;
import vip.mate.agentgraph.chat.ChatDtos.Create;
import vip.mate.agentgraph.chat.ChatDtos.Edit;
import vip.mate.agentgraph.chat.ChatDtos.History;
import vip.mate.agentgraph.chat.ChatDtos.Reply;
import vip.mate.agentgraph.chat.ChatDtos.Send;
import vip.mate.agentgraph.chat.ChatDtos.Target;
import vip.mate.agentgraph.dto.AgentGraphDtos.Page;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.common.result.R;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static vip.mate.agentgraph.chat.ChatDtos.id;

@RestController
@RequestMapping("/api/v1/agent-graph-chats")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = {"enabled", "chat-enabled"}, havingValue = "true")
public class AgentGraphChatController {
    private final ChatConversations chats;
    private final ChatRuntime runtime;

    private Actor actor(String workspace, Authentication auth) {
        if (auth != null && auth.getDetails() instanceof Long user) return new Actor(id(workspace), user);
        throw new AgentGraphProblem(403, "forbidden", null, "actor");
    }

    @ExceptionHandler(AgentGraphProblem.class)
    public ResponseEntity<R<Void>> problem(AgentGraphProblem error) {
        return ResponseEntity.status(error.getStatus()).contentType(MediaType.APPLICATION_JSON)
                .body(R.fail(error.getStatus(), error.getMessage()));
    }

    @ExceptionHandler(GraphFault.class)
    public ResponseEntity<R<Void>> unavailable() {
        return problem(new AgentGraphProblem(409, "unavailable", null, "graph"));
    }

    @GetMapping
    @RequireWorkspaceRole("member")
    public R<Page<Conversation>> list(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @RequestParam(defaultValue = "false") boolean archived, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return R.ok(chats.list(actor(ws, auth), archived, page, size));
    }

    @PostMapping
    @RequireWorkspaceRole("member")
    public R<Conversation> create(@RequestHeader("X-Workspace-Id") String ws, Authentication auth, @RequestBody Create request) {
        return R.ok(chats.create(actor(ws, auth), request));
    }

    @GetMapping("/{chat}")
    @RequireWorkspaceRole("member")
    public R<Conversation> get(@RequestHeader("X-Workspace-Id") String ws, Authentication auth, @PathVariable long chat) {
        return R.ok(chats.get(actor(ws, auth), chat));
    }

    @PutMapping("/{chat}")
    @RequireWorkspaceRole("member")
    public R<Void> edit(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @PathVariable long chat, @RequestBody Edit edit) {
        chats.edit(actor(ws, auth), chat, edit, false);
        return R.ok();
    }

    @DeleteMapping("/{chat}")
    @RequireWorkspaceRole("member")
    public R<Void> delete(@RequestHeader("X-Workspace-Id") String ws, Authentication auth, @PathVariable long chat) {
        chats.edit(actor(ws, auth), chat, new Edit(null, null, null), true);
        return R.ok();
    }

    @GetMapping("/{chat}/messages")
    @RequireWorkspaceRole("member")
    public R<Page<History>> history(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @PathVariable long chat,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return R.ok(chats.history(actor(ws, auth), chat, page, size));
    }

    @PostMapping(value = "/{chat}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequireWorkspaceRole("member")
    public ResponseEntity<SseEmitter> stream(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @PathVariable long chat, @RequestBody Send request) {
        return events(runtime.start(actor(ws, auth), chat, request));
    }

    @PostMapping(value = "/{chat}/resume", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @RequireWorkspaceRole("member")
    public ResponseEntity<SseEmitter> resume(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @PathVariable long chat, @RequestBody Reply request) {
        return events(runtime.resume(actor(ws, auth), chat, request, false));
    }

    private ResponseEntity<SseEmitter> events(SseEmitter emitter) {
        return ResponseEntity.ok().contentType(new MediaType(MediaType.TEXT_EVENT_STREAM, StandardCharsets.UTF_8))
                .body(emitter);
    }

    @PostMapping("/{chat}/stop")
    @RequireWorkspaceRole("member")
    public R<Void> stop(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @PathVariable long chat, @RequestBody Target target) {
        runtime.stop(actor(ws, auth), chat, id(target.runId()));
        return R.ok();
    }

    @GetMapping("/approvals")
    @RequireWorkspaceRole("admin")
    public R<List<Approval>> approvals(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        return R.ok(chats.approvals(actor(ws, auth).workspace(), page, size));
    }

    @PostMapping("/{chat}/approve")
    @RequireWorkspaceRole("admin")
    public R<Void> approve(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @PathVariable long chat, @RequestBody Reply request) {
        runtime.resume(actor(ws, auth), chat, request, true);
        return R.ok();
    }

    @PostMapping("/{chat}/confirm-interrupted")
    @RequireWorkspaceRole("admin")
    public R<Void> confirmInterrupted(@RequestHeader("X-Workspace-Id") String ws, Authentication auth,
            @PathVariable long chat,
            @RequestBody Target target) {
        runtime.confirmInterrupted(actor(ws, auth), chat, id(target.runId()));
        return R.ok();
    }
}
