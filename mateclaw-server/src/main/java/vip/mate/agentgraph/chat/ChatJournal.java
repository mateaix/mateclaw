package vip.mate.agentgraph.chat;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.agentgraph.chat.ChatDtos.Actor;
import vip.mate.agentgraph.chat.ChatDtos.Message;
import vip.mate.agentgraph.chat.ChatDtos.Reply;
import vip.mate.agentgraph.chat.ChatDtos.Send;
import vip.mate.agentgraph.chat.ChatDtos.Transcript;
import vip.mate.agentgraph.config.AgentGraphProperties;
import vip.mate.agentgraph.engine.AgentGraphExecutor.Remaining;
import vip.mate.agentgraph.engine.GraphExecution.Checkpoint;
import vip.mate.agentgraph.engine.GraphExecution.Result;
import vip.mate.agentgraph.engine.GraphExecution.Status;
import vip.mate.agentgraph.engine.GraphExecution.Trace;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.engine.GraphPlan;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.model.AgentGraphCheckpoint;
import vip.mate.agentgraph.model.AgentGraphConversation;
import vip.mate.agentgraph.model.AgentGraphRun;
import vip.mate.agentgraph.model.AgentGraphRunStep;
import vip.mate.agentgraph.model.AgentGraphTurn;
import vip.mate.agentgraph.repository.AgentGraphStore;
import vip.mate.workspace.core.service.WorkspaceService;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import static vip.mate.agentgraph.chat.ChatDtos.conflict;
import static vip.mate.agentgraph.chat.ChatDtos.id;

@Service
@RequiredArgsConstructor
@ConditionalOnExpression("${mateclaw.agent-graph.enabled:false} && "
        + "(${mateclaw.agent-graph.chat-enabled:false} || ${mateclaw.agent-graph.open-api.enabled:false})")
public class ChatJournal {
    private static final Pattern INDEX = Pattern.compile("\\[(\\d+)]");
    private final JdbcTemplate db;
    private final ChatConversations chats;
    private final AgentGraphStore store;
    private final WorkspaceService workspaces;
    private final AgentGraphProperties properties;

    record Work(Actor owner, long chat, long run, GraphPlan plan, Turn turn, String question,
                Transcript log, Checkpoint prior, int version, String answer) {}
    private record Context(Remaining remaining, int turn, String revision, String subject, String resumedBy) {}
    private record Completed(List<Trace> steps) {}
    private record Exchange(String question, String answer) {}

    private String history(AgentGraphConversation row) {
        var recent = db.query("""
                SELECT question,answer FROM mate_agent_graph_turn
                WHERE workspace_id=? AND conversation_id=? AND created_by=? AND status='SUCCEEDED'
                ORDER BY turn_number DESC LIMIT 8
                """, (rs, i) -> new Exchange(rs.getString(1), rs.getString(2)),
                row.getWorkspaceId(), row.getId(), row.getCreatedBy());
        var selected = new ArrayList<Exchange>();
        for (var pair : recent) {
            selected.addFirst(pair);
            if (chats.encode(selected).length() > 8000) {
                selected.removeFirst();
                break;
            }
        }
        return chats.encode(selected);
    }

    private Turn turn(AgentGraphConversation row, long run, int number, String history) {
        return new Turn(Long.toString(run), row.getCreatedBy().toString(), row.getId().toString(), number,
                chats.decode(row.getVariablesJson(), Values.class).entries(), history);
    }

    private record Values(Map<String, String> entries) {
        Values {
            if (entries == null) entries = Map.of();
        }
    }

    private void valid(String text) {
        if (text == null || text.isBlank() || text.length() > 16000) throw AgentGraphProblem.invalid("message");
    }

    Work start(Actor actor, long chat, Send send) {
        return start(actor, chat, send, null);
    }

    Work start(Actor actor, long chat, Send send, String fingerprint) {
        valid(send.message());
        if (send.requestId() == null || !send.requestId().matches("[a-zA-Z0-9_-]{1,96}")) {
            throw AgentGraphProblem.invalid("requestId");
        }
        var row = chats.lock(actor, chat, false);
        if (row.getCurrentRunId() != null) throw conflict("busy");
        var plan = chats.plan(row);
        var run = new AgentGraphRun();
        run.setGraphId(row.getGraphId());
        run.setRevisionId(row.getRevisionId());
        run.setSubjectKey(actor.subject());
        run.setConversationId(chat);
        run.setSourceType(actor.external() ? "API" : "CHAT");
        run.setRequestId(actor.external() ? send.requestId() : chat + "-" + send.requestId());
        run.setRequestHash(fingerprint);
        run.setStartedAt(LocalDateTime.now());
        run.setStatus("RUNNING");
        long runId = store.getRun().insert(actor.workspace(), actor.user(), run);

        int number = db.queryForObject("""
                SELECT COALESCE(MAX(turn_number),0)+1 FROM mate_agent_graph_turn WHERE workspace_id=? AND conversation_id=?
                """, Integer.class, actor.workspace(), chat);
        var log = new Transcript(1, List.of());
        var next = new AgentGraphTurn();
        next.setConversationId(chat);
        next.setRunId(runId);
        next.setTurnNumber(number);
        next.setQuestion(send.message());
        next.setIntermediateJson(chats.encode(log));
        next.setStatus("RUNNING");
        store.getTurn().insert(actor.workspace(), actor.user(), next);
        db.update("""
                UPDATE mate_agent_graph_conversation SET current_run_id=?,status='RUNNING',update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND id=? AND subject_key=?
                """, runId, actor.workspace(), chat, actor.subject());
        return new Work(actor, chat, runId, plan, turn(row, runId, number, history(row)),
                send.message(), log, null, 0, null);
    }

    private void admin(Actor actor) {
        if (!workspaces.hasPermission(actor.workspace(), actor.user(), "admin")) {
            throw new AgentGraphProblem(403, "approvalDenied", null, "actor");
        }
    }

    Work resume(Actor actor, long chat, Reply reply, boolean review) {
        valid(reply.answer());
        if (review) admin(actor);
        var row = chats.lock(actor, chat, review);
        long ws = actor.workspace();
        long run = id(reply.runId());
        if (!Objects.equals(row.getCurrentRunId(), run) || !row.getStatus().startsWith("WAITING_")) {
            throw conflict("staleWait");
        }
        if (row.getStatus().equals("WAITING_APPROVAL")) {
            if (actor.external()) {
                if (!actor.mayApprove()) throw new AgentGraphProblem(403, "approvalDenied", null, "actor");
            } else admin(actor);
            if (!List.of("yes", "no").contains(reply.answer())) throw AgentGraphProblem.invalid("answer");
        } else if (review) throw AgentGraphProblem.missing();
        var waiting = store.getCheckpoint().find(ws, id(reply.waitId()))
                .filter(k -> k.getRunId() == run && k.getStatus().equals("WAITING"))
                .orElseThrow(() -> conflict("staleWait"));
        var ctx = chats.decode(waiting.getContextJson(), Context.class);
        if (ctx.turn() != reply.turn() || !ctx.revision().equals(row.getRevisionId().toString())
                || !ctx.subject().equals(row.getSubjectKey())) throw conflict("staleWait");
        var plan = chats.plan(row);
        var values = chats.decode(waiting.getVariablesJson(), Values.class).entries();
        var prior = new Checkpoint(reply.runId(), waiting.getWaitingNode(), Status.valueOf(row.getStatus()),
                values, chats.decode(waiting.getCompletedStepsJson(), Completed.class).steps(), ctx.remaining());
        var owner = actor.external() ? actor : new Actor(ws, row.getCreatedBy());
        var log = transcript(ws, run);
        var messages = new ArrayList<>(log.messages());
        messages.add(new Message(prior.status() == Status.WAITING_APPROVAL ? "decision" : "input", reply.answer()));
        var next = new Transcript(log.sequence(), messages);
        var accepted = new Context(ctx.remaining(), ctx.turn(), ctx.revision(), ctx.subject(), actor.subject());
        if (db.update("""
                UPDATE mate_agent_graph_checkpoint SET status='RESUMED',resumed_at=CURRENT_TIMESTAMP,
                    context_json=?,update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND run_id=? AND id=? AND status='WAITING' AND resume_version=?
                """, chats.encode(accepted), ws, run, waiting.getId(), waiting.getResumeVersion()) != 1) throw conflict("staleWait");
        update(row, run, "RUNNING", next, null, null, null);
        return new Work(owner, chat, run, plan, turn(row, run, ctx.turn(), values.get("sys.history")),
                values.get("sys.query"), next, prior, waiting.getResumeVersion(), reply.answer());
    }

    private Transcript transcript(long ws, long run) {
        return chats.decode(db.queryForObject("""
                SELECT intermediate_json FROM mate_agent_graph_turn WHERE workspace_id=? AND run_id=?
                """, String.class, ws, run), Transcript.class);
    }

    @Transactional
    public String finish(Work work, Result result, Transcript log, long elapsed) {
        var row = chats.lock(work.owner(), work.chat(), false);
        if (!Objects.equals(row.getCurrentRunId(), work.run()) || !"RUNNING".equals(row.getStatus())) {
            throw conflict("staleRun");
        }
        String waitId = null;
        if (result.checkpoint() != null) {
            var wait = result.checkpoint();
            long last = 0;
            int start = work.prior() == null ? 0 : work.prior().steps().size();
            for (var trace : wait.steps().subList(start, wait.steps().size())) {
                var step = new AgentGraphRunStep();
                step.setRunId(work.run());
                step.setNodePath(trace.path());
                var iteration = INDEX.matcher(trace.path());
                while (iteration.find()) step.setIterationIndex(Integer.valueOf(iteration.group(1)));
                step.setBranchName(trace.branch());
                step.setStatus(trace.branch().equals("wait") ? "WAITING" : trace.branch().equals("error") ? "FAILED" : "SUCCEEDED");
                last = store.getRunStep().insert(work.owner().workspace(), work.owner().user(), step);
            }
            var point = new AgentGraphCheckpoint();
            point.setRunId(work.run());
            point.setStepId(last);
            point.setWaitingNode(wait.nodeId());
            point.setContextJson(chats.encode(new Context(wait.remaining(), work.turn().number(),
                    row.getRevisionId().toString(), row.getSubjectKey(), null)));
            point.setCompletedStepsJson(chats.encode(new Completed(wait.steps())));
            point.setVariablesJson(chats.encode(new Values(wait.values())));
            point.setResumeVersion(work.version() + 1);
            point.setStatus("WAITING");
            waitId = Long.toString(store.getCheckpoint().insert(work.owner().workspace(), work.owner().user(), point));
        }
        boolean success = result.status() == Status.SUCCEEDED;
        update(row, work.run(), result.status().name(), log, success ? result.output() : null,
                success ? chats.encode(new Values(result.conversation())) : null, elapsed);
        return waitId;
    }

    private void update(AgentGraphConversation row, long run, String status, Transcript log,
                        String answer, String variables, Long elapsed) {
        boolean active = status.startsWith("WAITING_") || status.equals("RUNNING");
        long ws = row.getWorkspaceId();
        int updated = db.update("""
                UPDATE mate_agent_graph_conversation SET status=?,current_run_id=?,variables_json=?,update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND id=? AND current_run_id=? AND subject_key=?
                """, status, active ? run : null, variables == null ? row.getVariablesJson() : variables,
                ws, row.getId(), run, row.getSubjectKey());
        int runs = db.update("""
                UPDATE mate_agent_graph_run SET status=?,completed_at=?,elapsed_ms=COALESCE(elapsed_ms,0)+?,update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND id=? AND conversation_id=? AND subject_key=? AND source_type IN ('CHAT','API')
                """, status, active ? null : LocalDateTime.now(), elapsed == null ? 0L : elapsed,
                ws, run, row.getId(), row.getSubjectKey());
        int turns = db.update("""
                UPDATE mate_agent_graph_turn SET status=?,answer=?,intermediate_json=?,update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND run_id=? AND conversation_id=? AND created_by=?
                """, status, answer, chats.encode(log), ws, run, row.getId(), row.getCreatedBy());
        if (updated != 1 || runs != 1 || turns != 1) throw conflict("staleRun");
    }

    @Transactional
    public void stopWaiting(Actor actor, long chat, long run) {
        var row = chats.lock(actor, chat, false);
        if (!Objects.equals(row.getCurrentRunId(), run) || db.update("""
                UPDATE mate_agent_graph_checkpoint SET status='CANCELLED',update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND run_id=? AND status='WAITING'
                """, actor.workspace(), run) != 1) throw conflict("staleRun");
        update(row, run, "CANCELLED", transcript(actor.workspace(), run), null, null, null);
    }

    // A process crash between dispatch and commit must never trigger an automatic replay.
    @Transactional
    public void confirmInterrupted(Actor actor, long chat, long run) {
        admin(actor);
        var row = chats.lockInWorkspace(actor.workspace(), chat);
        var state = store.getRun().find(actor.workspace(), run).orElseThrow(AgentGraphProblem::missing);
        if (!Objects.equals(row.getCurrentRunId(), run) || !"RUNNING".equals(row.getStatus())
                || state.getUpdateTime().plusSeconds(properties.execution().timeoutSeconds() + 30L).isAfter(LocalDateTime.now())) {
            throw conflict("notInterrupted");
        }
        var log = transcript(actor.workspace(), run);
        var messages = new ArrayList<>(log.messages());
        messages.add(new Message("reviewed", Long.toString(actor.user())));
        update(row, run, "FAILED", new Transcript(log.sequence(), messages), null, null, null);
    }
}
