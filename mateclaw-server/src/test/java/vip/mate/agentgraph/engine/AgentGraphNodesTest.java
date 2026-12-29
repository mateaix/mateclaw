package vip.mate.agentgraph.engine;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import vip.mate.agentgraph.config.AgentGraphProperties.Execution;
import vip.mate.agentgraph.engine.AgentGraphEngineTest.Flow;
import vip.mate.agentgraph.engine.GraphCompiler.Resources;
import vip.mate.agentgraph.engine.GraphExecution.Hooks;
import vip.mate.agentgraph.engine.GraphExecution.Result;
import vip.mate.agentgraph.engine.GraphExecution.Run;
import vip.mate.agentgraph.engine.GraphExecution.Status;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AgentGraphNodesTest {
    private final AgentGraphExecutor pool = new AgentGraphExecutor(new Execution(2, 64, 12, 5));
    private final GraphExecution engine = new GraphExecution(pool);
    private final Turn turn = new Turn("r", "5", "c", 1, Map.of());
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> message = new AtomicReference<>();
    private String response = "ok";
    private boolean revoked;
    private final Hooks hooks = new Hooks() {
        public void output(String path, String content) {
            message.set(content);
        }
    };
    private final GraphCompiler compiler = new GraphCompiler(mock(Resources.class), new NodeAccess() {
        public void check(long ws, Step step) {
            if (revoked && NodeActions.external(step)) throw new GraphFault(step.id(), "type", "denied");
        }

        public String invoke(long ws, Turn actor, Step step, String input, String parameter, Consumer<String> delta) {
            calls.incrementAndGet();
            if (response == null) throw new GraphFault(step.id(), "run", "remote");
            if (step.type().equals("HTTP")) return parameter;
            return response;
        }
    });

    @AfterEach
    void close() {
        pool.close();
    }

    private Flow node(String type, String value) {
        var flow = new Flow(type);
        flow.at(1).put("value", value);
        return flow;
    }

    private GraphPlan plan(Flow flow) {
        return compiler.compile(1, 1, flow.data);
    }

    private Result await(Run run) throws Exception {
        return run.completion().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private Result run(Flow flow, String input) throws Exception {
        return await(engine.start(plan(flow), turn, input, hooks));
    }

    private Flow split(String kind) {
        var flow = node(kind, "yes,no");
        flow.edges.remove(1);
        flow.node("a", "OUTPUT", "accepted");
        flow.node("b", "OUTPUT", "rejected");
        flow.edge("n1", "a", "yes");
        flow.edge("n1", "b", "no");
        flow.edge("a", "e", "");
        flow.edge("b", "e", "");
        return flow;
    }

    @Test
    void classifyAndExtractValidateModelOutputBeforeRouting() throws Exception {
        var classify = split("CLASSIFY");
        response = "yes";
        assertEquals("accepted", run(classify, "x").output());
        response = "no";
        assertEquals("rejected", run(classify, "x").output());
        response = "unknown";
        assertEquals("classification", run(classify, "x").failure().code());
        classify.at(1).put("value", "a,a");
        assertThrows(GraphFault.class, () -> plan(classify));
        var extract = node("EXTRACT", "amount,city");
        response = "{\"city\":\"x\",\"amount\":12,\"extra\":true}";
        assertEquals("{\"amount\":12,\"city\":\"x\"}", run(extract, "x").output());
        response = "{}";
        assertEquals("fields", run(extract, "x").failure().code());
        assertThrows(GraphFault.class, () -> plan(node("EXTRACT", "field.invalid")));
    }

    @Test
    void localKnowledgeAndDocuments() throws Exception {
        var knowledge = node("KNOWLEDGE", "广州天气\n北京交通\n广州交通");
        knowledge.at(1).putObject("config").put("limit", "1");
        assertEquals("广州交通", run(knowledge, "广州交通").output());
        assertEquals("", run(knowledge, "unknown").output());
        var doc = node("DOCUMENT", "");
        assertEquals("hello", run(doc, "<div>hello<script>ignored()</script></div>").output());
        assertEquals("doc", run(doc, "# **doc**").output());
        assertEquals("{\"n\":1}", run(doc, "{ \"n\" : 1 }").output());
        assertEquals("", run(doc, " ").output());
        assertEquals("type", run(doc, "{oops").failure().code());
    }

    @Test
    void listsAggregatesAndIterationBoundaries() throws Exception {
        var list = node("LIST", "b");
        for (var entry : Map.of("sort", "[\"a\",\"b\",\"b\"]", "unique", "[\"b\",\"a\"]", "count", "3",
                "filter", "[\"b\",\"b\"]", "join", "b\na\nb", "first", "b", "last", "b",
                "reverse", "[\"b\",\"a\",\"b\"]").entrySet()) {
            list.at(1).putObject("config").put("mode", entry.getKey());
            assertEquals(entry.getValue(), run(list, "b\na\nb").output());
        }
        list.at(1).putObject("config").put("mode", "first");
        assertEquals("", run(list, "[]").output());
        var group = node("AGGREGATE", "{{input.a?}}\n{{input.b?}}\n{{input.c?}}");
        assertEquals("a\nc", run(group, "{\"a\":\"a\",\"c\":\"c\"}").output());
        assertEquals("", run(group, "{}").output());
        group.at(1).putObject("config").put("mode", "first");
        assertEquals("c", run(group, "{\"c\":\"c\"}").output());
        assertEquals("[]", run(new Flow("ITERATE"), "[]").output());
        assertEquals("type", run(new Flow("ITERATE"), "[broken").failure().code());
        var condition = split("CONDITION");
        condition.at(1).put("value", "5").putObject("config").put("operator", "gt");
        assertEquals("accepted", run(condition, "6").output());
        assertEquals("type", run(condition, "not numeric").failure().code());
    }

    @Test
    void expressionsOnlyPermitBoundedScalarOperations() throws Exception {
        assertEquals("true", run(node("CODE", "#number * 2 + 1 > 6"), "3").output());
        assertEquals("4", run(node("CODE", "#length"), "abcd").output());
        assertEquals("expression", run(node("CODE", "#number + 1"), "abc").failure().code());
        for (String value : List.of("T(String)", "#input.length()", "#input.class", "#input='x'",
                "#other", "new String()", "#input * 999999")) {
            assertThrows(GraphFault.class, () -> plan(node("CODE", value)), value);
        }
    }

    @Test
    void approvalBranchesAndInputResumeOnlyOnceWithoutRepeatingPriorCalls() throws Exception {
        var approval = split("APPROVAL");
        for (String answer : List.of("yes", "no")) {
            var run = engine.start(plan(approval), turn, "payload", hooks);
            assertEquals(Status.WAITING_APPROVAL, await(run).status());
            assertThrows(GraphFault.class, () -> engine.resume(run, "maybe", hooks));
            String expected = answer.equals("yes") ? "accepted" : "rejected";
            assertEquals(expected, await(engine.resume(run, answer, hooks)).output());
            assertEquals(expected, message.get());
            assertThrows(GraphFault.class, () -> engine.resume(run, answer, hooks));
        }
        var flow = new Flow("LLM", "INPUT", "OUTPUT");
        flow.at(1).put("value", "first");
        flow.at(2).put("value", "reply");
        flow.at(3).put("value", "{{n1.output}}-{{n2.output}}");
        var run = engine.start(plan(flow), turn, "payload", hooks);
        assertEquals(Status.WAITING_INPUT, await(run).status());
        assertThrows(GraphFault.class, () -> engine.resume(run, "  ", hooks));
        revoked = true;
        assertThrows(GraphFault.class, () -> engine.resume(run, "text", hooks));
        revoked = false;
        assertEquals("ok-text", await(engine.resume(run, "text", hooks)).output());
        assertEquals(1, calls.get());
        assertThrows(GraphFault.class, () -> plan(node("OUTPUT", "{{vars.unknown}}")));
    }

    @Test
    void parametersAreEscapedAndErrorsDoNotBypassResourceChecks() throws Exception {
        var http = node("HTTP", "{\"x\":\"{{input}}\"}");
        http.at(1).putObject("config").put("method", "POST").put("onError", "continue");
        var output = run(http, "a\"b\n").output();
        assertEquals("a\"b\n", GraphVariables.JSON.readTree(output).path("x").asText());
        response = null;
        var recovered = run(http, "");
        assertEquals(Status.SUCCEEDED, recovered.status());
        assertEquals("error", recovered.steps().get(1).branch());
        var frozen = plan(http);
        revoked = true;
        var failed = await(engine.start(frozen, turn, "input", hooks));
        assertEquals("denied", failed.failure().code());
        assertFalse(failed.conversation().containsKey("x"));
    }

    @Test
    void agentAndToolDeadlinesInterruptCallsEvenWhenContinueIsSelected() throws Exception {
        for (String type : List.of("AGENT", "MCP")) {
            var flow = node(type, type.equals("MCP") ? "{}" : "");
            flow.at(1).putObject("config").put("timeoutSeconds", "1").put("onError", "continue");
            if (type.equals("MCP")) {
                flow.at(1).putArray("mcpTools").addObject().put("serverId", "1").put("name", "read");
            }
            var interrupted = new CountDownLatch(1);
            var slow = new GraphCompiler(mock(Resources.class), new NodeAccess() {
                public void check(long ws, Step step) {}

                public String invoke(long ws, Turn caller, Step step, String input, String parameter, Consumer<String> delta) {
                    try {
                        new CountDownLatch(1).await();
                    } catch (InterruptedException cancelled) {
                        interrupted.countDown();
                        Thread.currentThread().interrupt();
                    }
                    return "late";
                }
            });
            var result = await(engine.start(slow.compile(1, 1, flow.data), turn, "x", hooks));
            assertEquals(Status.TIMEOUT, result.status());
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
            assertTrue(result.steps().stream().noneMatch(t -> "e".equals(t.path())));
        }
    }

    @Test
    void invalidParallelArmNeverExecutesJoinOrEnd() throws Exception {
        var flow = new Flow("PARALLEL", "JOIN");
        flow.edges.remove(1);
        flow.node("a", "DOCUMENT", "");
        flow.node("b", "TEMPLATE", "ok");
        flow.edge("n1", "a", "yes");
        flow.edge("n1", "b", "no");
        flow.edge("a", "n2", "");
        flow.edge("b", "n2", "");
        var result = run(flow, "[broken");
        assertEquals(Status.FAILED, result.status());
        assertEquals("type", result.failure().code());
        assertTrue(result.steps().stream().noneMatch(t -> List.of("n2", "e").contains(t.path())));
    }
}
