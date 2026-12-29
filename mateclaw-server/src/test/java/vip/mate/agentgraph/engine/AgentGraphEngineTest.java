package vip.mate.agentgraph.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import vip.mate.agentgraph.config.AgentGraphProperties.Execution;
import vip.mate.agentgraph.engine.GraphCompiler.Resources;
import vip.mate.agentgraph.engine.GraphExecution.Checkpoint;
import vip.mate.agentgraph.engine.GraphExecution.Hooks;
import vip.mate.agentgraph.engine.GraphExecution.Result;
import vip.mate.agentgraph.engine.GraphExecution.Run;
import vip.mate.agentgraph.engine.GraphExecution.Status;
import vip.mate.agentgraph.engine.GraphExecution.Turn;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentGraphEngineTest {
    private static final Turn FIRST = new Turn("run", "u", "c", 1, Map.of());
    private static final Hooks NOOP = new Hooks() {};
    private final Map<Long, JsonNode> children = new HashMap<>();
    private final GraphCompiler compiler = new GraphCompiler(new Resources() {
        public JsonNode revision(long workspace, long graphId, int revision) {
            return workspace == 1 && revision == 7 ? children.get(graphId) : null;
        }

        public String environment(long workspace, String name) {
            return name.equals("city") ? "Paris" : null;
        }
    });
    private final AgentGraphExecutor pool = new AgentGraphExecutor(new Execution(2, 64, 10, 8));
    private final GraphExecution engine = new GraphExecution(pool);

    @AfterEach
    void close() {
        pool.close();
    }

    static final class Flow {
        final ObjectNode data = GraphVariables.JSON.createObjectNode();
        final ArrayNode nodes = data.putArray("nodes");
        final ArrayNode edges = data.putArray("edges");
        final ArrayNode variables = data.putArray("variables");

        Flow(String... types) {
            node("s", "START", "");
            String last = "s";
            for (String type : types) {
                String id = "n" + nodes.size();
                node(id, type, "");
                edge(last, id, "");
                last = id;
            }
            node("e", "END", "");
            edge(last, "e", "");
        }

        ObjectNode node(String id, String type, String text) {
            return nodes.addObject().put("id", id).put("type", type).put("value", text);
        }

        ObjectNode at(int index) {
            return (ObjectNode) nodes.get(index);
        }

        void edge(String from, String to, String branch) {
            edges.addObject().put("source", from).put("target", to).put("branch", branch);
        }

        void variable(String key, String type, String initial) {
            int dot = key.indexOf('.');
            variables.addObject().put("name", key.substring(dot + 1)).put("scope", key.substring(0, dot))
                    .put("type", type).put("defaultValue", initial);
        }

        void assign(int index, String target, String operation, String value) {
            at(index).withArray("assignments").addObject().put("target", target).put("operation", operation).put("value", value);
        }

        void sub(int index, long id) {
            at(index).putObject("config").put("workflowId", Long.toString(id)).put("revision", "7");
        }
    }

    private GraphPlan compile(Flow flow) {
        return compiler.compile(1, 1, flow.data);
    }

    private void reject(Flow flow, String code) {
        var issue = assertThrows(GraphFault.class, () -> compile(flow)).issue();
        assertEquals(code, issue.code(), issue.toString());
        assertFalse(issue.field().isBlank());
        assertEquals("graphCompiler." + code, issue.hint());
    }

    private Result await(Run run) throws Exception {
        return run.completion().toCompletableFuture().get(12, TimeUnit.SECONDS);
    }

    private Result execute(Flow flow, String input) throws Exception {
        return await(engine.start(compile(flow), FIRST, input, NOOP));
    }

    @Test
    void legacyBindingIsVisibleOnlyAfterItsAssignment() throws Exception {
        var f = new Flow("TEMPLATE", "ASSIGN", "TEMPLATE");
        f.at(1).put("value", "{{input}}");
        f.at(2).put("value", "ticket");
        f.at(3).put("value", "Ticket: {{vars.ticket}}");
        assertEquals("Ticket: ABC", execute(f, "ABC").output());
        assertEquals("Ticket: DEF", execute(f, "DEF").output());
        f.at(1).put("value", "{{vars.ticket}}");
        reject(f, "variable");
        f.at(1).put("value", "{{input}}");
        f.variable("vars.ticket", "String", "conflict");
        reject(f, "variable");
    }

    @Test
    void rejectsInvalidTopologyAndUnavailableAdapters() {
        var f = new Flow();
        f.node("dup", "START", "");
        reject(f, "terminal");
        f.nodes.remove(2);
        f.node("s", "END", "");
        reject(f, "id");
        f.nodes.remove(2);
        f.node("x", "OUTPUT", "x");
        f.edge("x", "e", "");
        reject(f, "orphan");
        f.node("y", "OUTPUT", "y");
        f.edges.remove(1);
        f.edge("x", "y", "");
        f.edge("y", "x", "");
        reject(f, "cycle");
        var missing = new Flow();
        missing.nodes.remove(1);
        reject(missing, "terminal");
        var split = new Flow("CONDITION");
        reject(split, "port");
        ((ObjectNode) split.edges.get(1)).put("branch", "yes");
        reject(split, "incomplete");
        split.edge("n1", "unknown", "no");
        reject(split, "edge");
        reject(new Flow("AGENT"), "unsupported");
        reject(new Flow("UNKNOWN"), "unsupported");
    }

    private Flow split(String type, String merge) {
        Flow flow = new Flow(type, merge);
        flow.edges.remove(1);
        flow.at(1).put("value", "ok");
        flow.node("a", "TEMPLATE", "A");
        flow.node("b", "TEMPLATE", "B");
        flow.edge("n1", "b", "no");
        flow.edge("n1", "a", "yes");
        flow.edge("a", "n2", "");
        flow.edge("b", "n2", "");
        return flow;
    }

    @Test
    void validatesOptionalBranchesPathsAndEnvironment() throws Exception {
        var f = split("CONDITION", "OUTPUT");
        f.at(2).put("value", "{{a.output}}");
        reject(f, "optional");
        f.at(2).put("value", "{{a.output?}}{{b.output?}}/{{env.city}}/{{n1.branch}}/{{s.output}}");
        assertEquals("A/Paris/yes/ok", execute(f, "ok").output());
        assertEquals("B/Paris/no/x", execute(f, "x").output());
        f.at(2).put("value", "{{env.private?}}");
        reject(f, "environment");
        f.at(2).put("value", "{{e.output?}}");
        reject(f, "reference");
        f.at(2).put("value", "{{sys.query}}");
        assertEquals("{{env.private}}", execute(f, "{{env.private}}").output());
    }

    @Test
    void parallelArmsJoinInPortOrderAndRejectInvalidMergesAndRaces() throws Exception {
        Flow f = split("PARALLEL", "JOIN");
        f.at(2).putObject("config").put("separator", "|");
        var arrived = new CountDownLatch(2);
        var result = await(engine.start(compile(f), FIRST, "", new Hooks() {
            public void beforeStep(String path) throws InterruptedException {
                if (!path.equals("a") && !path.equals("b")) return;
                arrived.countDown();
                if (!arrived.await(3, TimeUnit.SECONDS)) throw new IllegalStateException();
                if (path.equals("a")) Thread.sleep(40);
            }
        }));
        assertEquals("A|B", result.output());
        f.at(2).put("type", "OUTPUT");
        reject(f, "parallel");
        f.at(2).put("type", "JOIN");
        f.variable("vars.a", "String", "");
        f.variable("vars.b", "String", "");
        f.at(4).put("type", "ASSIGN");
        f.assign(4, "vars.a", "SET", "left");
        f.at(5).put("value", "{{vars.a}}");
        reject(f, "conflict");
        f.at(5).put("type", "ASSIGN").put("value", "");
        f.assign(5, "vars.a", "SET", "right");
        reject(f, "conflict");
        ((ObjectNode) f.at(5).at("/assignments/0")).put("target", "vars.b");
        f.at(2).put("value", "{{vars.a}}-{{vars.b}}");
        assertEquals("left-right", execute(f, "").output());
    }

    @Test
    void typedAssignmentsAreAtomicAndTraced() throws Exception {
        var f = new Flow("ASSIGN", "TEMPLATE");
        f.variable("vars.list", "Array", "[]");
        f.variable("vars.obj", "Object", "{\"items\":[{\"k\":\"v\"}]}");
        f.variable("vars.text", "String", "initial");
        f.variable("vars.bool", "Boolean", "false");
        f.assign(1, "vars.list", "APPEND", "{{vars.obj.items.0}}");
        f.assign(1, "vars.text", "CLEAR", "");
        f.assign(1, "vars.text", "RESET", "");
        f.assign(1, "vars.text", "APPEND", "{{vars.list.0.k}}");
        f.assign(1, "vars.bool", "SET", "{{input}}");
        f.at(2).put("value", "{{vars.bool}}/{{vars.text}}/{{sys.user_id}}/{{sys.conversation_id}}/{{sys.run_id}}");
        var ok = execute(f, "true");
        assertEquals("true/initialv/u/c/run", ok.output());
        var changes = ok.steps().get(1).changes();
        assertEquals(5, changes.size());
        assertEquals("", changes.get(2).before());
        assertEquals("initial", changes.get(2).after());
        var invalid = execute(f, "bad");
        assertEquals("type", invalid.failure().code());
        assertEquals(1, invalid.steps().size());
        f.assign(1, "vars.obj", "ADD", "2");
        reject(f, "operation");
    }

    private Flow counter() {
        var f = new Flow("ASSIGN", "OUTPUT");
        f.variable("conversation.count", "Number", "0");
        f.variable("vars.round", "Number", "0");
        f.assign(1, "conversation.count", "ADD", "{{input}}");
        f.assign(1, "vars.round", "ADD", "1");
        f.at(2).put("value", "{{conversation.count}}/{{vars.round}}/{{sys.turn_number}}");
        return f;
    }

    @Test
    void turnsCommitOnlyOnSuccessAndNeverShareMutableState() throws Exception {
        var f = counter();
        var plan = compile(f);
        var both = new CountDownLatch(2);
        Hooks barrier = new Hooks() {
            public void beforeStep(String path) throws InterruptedException {
                if (path.equals("n2")) {
                    both.countDown();
                    if (!both.await(3, TimeUnit.SECONDS)) throw new IllegalStateException();
                }
            }
        };
        var one = engine.start(plan, FIRST, "0.1", barrier);
        var two = engine.start(plan, new Turn("other", "u2", "c2", 1, Map.of()), "3", barrier);
        var first = await(one);
        assertEquals("0.1/1/1", first.output());
        assertEquals("3/1/1", await(two).output());
        var next = new Turn("next", "u", "c", 2, first.conversation());
        assertEquals("0.3/1/2", await(engine.start(plan, next, "0.2", NOOP)).output());
        assertEquals(first.conversation(), await(engine.preview(plan, next, "2")).conversation());
        f.at(2).put("value", "{{input.missing}}");
        var failed = await(engine.start(compile(f), next, "2", NOOP));
        assertEquals(Status.FAILED, failed.status());
        assertEquals("missingValue", failed.failure().code());
        assertEquals(first.conversation(), failed.conversation());
    }

    @Test
    void loopIterationAndOutputLimits() throws Exception {
        var loop = new Flow("LOOP");
        loop.at(1).put("value", "{{previous}}{{index}}").putObject("config").put("limit", "5").put("until", "2");
        assertEquals("x12", execute(loop, "x").output());
        loop.at(1).putObject("config").put("limit", "51");
        reject(loop, "limit");
        var each = new Flow("ITERATE");
        each.at(1).put("value", "{{index}}:{{item.k}}").putObject("config").put("limit", "2");
        assertEquals("[\"1:a\",\"2:b\"]", execute(each, "[{\"k\":\"a\"},{\"k\":\"b\"}]").output());
        assertEquals("iterations", execute(each, "[1,2,3]").failure().code());
        assertEquals("outputLimit", execute(new Flow(), "x".repeat(16001)).failure().code());
        var wide = new Flow("OUTPUT");
        wide.at(1).put("value", "{{input}}{{input}}");
        assertEquals("outputLimit", execute(wide, "x".repeat(8001)).failure().code());
    }

    @Test
    void pinnedChildrenAreIsolatedAndShareStepBudget() throws Exception {
        var child = counter();
        var root = new Flow("SUBFLOW", "OUTPUT");
        root.variable("conversation.count", "Number", "10");
        root.at(2).put("value", "{{n1.output}}/{{conversation.count}}");
        children.put(2L, child.data);
        reject(root, "revision");
        root.sub(1, 2);
        assertEquals("2/1/1/10", execute(root, "2").output());
        try (var small = new AgentGraphExecutor(new Execution(1, 4, 10, 5))) {
            var limited = new GraphExecution(small);
            assertEquals("steps", await(limited.start(compile(root), FIRST, "1", NOOP)).failure().code());
            assertEquals("steps", await(limited.start(compile(new Flow("LOOP")), FIRST, "1", NOOP)).failure().code());
        }
        children.put(2L, new Flow("INPUT").data);
        reject(root, "childWait");
        for (long id = 2; id <= 5; id++) {
            var nested = new Flow("SUBFLOW");
            nested.sub(1, id + 1);
            children.put(id, nested.data);
        }
        reject(root, "subgraphLimit");
        children.put(2L, root.data);
        reject(root, "recursive");
        var many = new Flow(Collections.nCopies(32, "SUBFLOW").toArray(String[]::new));
        for (int i = 1; i <= 32; i++) many.sub(i, 2);
        children.put(2L, child.data);
        reject(many, "subgraphLimit");
    }

    @Test
    void childRevisionIsCheckedAgainBeforeResume() throws Exception {
        var flow = new Flow("INPUT", "SUBFLOW");
        flow.at(1).put("value", "question");
        flow.sub(2, 2);
        children.put(2L, new Flow().data);
        var waiting = engine.start(compile(flow), FIRST, "start", NOOP);
        assertEquals(Status.WAITING_INPUT, await(waiting).status());
        children.remove(2L);
        var failure = assertThrows(GraphFault.class, () -> engine.resume(waiting, "reply", NOOP));
        assertEquals("revision", failure.issue().code());
        children.put(2L, new Flow().data);
        assertEquals("reply", await(engine.resume(waiting, "reply", NOOP)).output());
    }

    @Test
    void waitsSaveSnapshotsAndReleaseOnlyWorker() throws Exception {
        try (var single = new AgentGraphExecutor(new Execution(1, 20, 10, 5))) {
            var service = new GraphExecution(single);
            var checkpoint = new AtomicReference<Checkpoint>();
            Hooks hooks = new Hooks() {
                public void checkpoint(Checkpoint value) {
                    checkpoint.set(value);
                }
            };
            var ask = counter();
            ask.at(2).put("type", "INPUT").put("value", "question");
            var wait = await(service.start(compile(ask), FIRST, "1", hooks));
            assertEquals(Status.WAITING_INPUT, wait.status());
            assertEquals(wait.checkpoint(), checkpoint.get());
            assertEquals("1", checkpoint.get().values().get("conversation.count"));
            assertTrue(wait.conversation().isEmpty());
            var approval = split("APPROVAL", "OUTPUT");
            approval.at(2).put("value", "done");
            assertEquals(Status.WAITING_APPROVAL, await(service.start(compile(approval), FIRST, "", hooks)).status());
            assertEquals(Status.SUCCEEDED, await(service.start(compile(new Flow()), FIRST, "", hooks)).status());
        }
    }

    @Test
    void cancellationAndTimeoutPreventFollowingStepsAndCommit() throws Exception {
        try (var single = new AgentGraphExecutor(new Execution(1, 20, 6, 1))) {
            var service = new GraphExecution(single);
            var started = new CountDownLatch(1);
            var end = new CountDownLatch(1);
            Hooks slow = new Hooks() {
                public void beforeStep(String path) throws InterruptedException {
                    if (path.equals("e")) end.countDown();
                    if (path.equals("n2")) {
                        started.countDown();
                        new CountDownLatch(1).await();
                    }
                }
            };
            var plan = compile(counter());
            var running = service.start(plan, FIRST, "3", slow);
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertEquals(Status.RUNNING, running.status());
            var pending = service.start(plan, FIRST, "1", NOOP);
            assertEquals(Status.PENDING, pending.status());
            assertTrue(pending.cancel());
            assertEquals(Status.CANCELLED, await(pending).status());
            assertTrue(running.cancel());
            var result = await(running);
            assertEquals(Status.CANCELLED, result.status());
            assertTrue(result.conversation().isEmpty());
            var timeout = await(service.start(plan, FIRST, "4", slow));
            assertEquals(Status.TIMEOUT, timeout.status());
            assertTrue(timeout.conversation().isEmpty());
            assertEquals(1, end.getCount());
        }
    }
}
