package vip.mate.agentgraph.service;

import vip.mate.agentgraph.dto.PreviewDtos.Frame;
import vip.mate.agentgraph.dto.PreviewDtos.Node;
import vip.mate.agentgraph.dto.PreviewDtos.Snapshot;
import vip.mate.agentgraph.engine.GraphExecution.Change;
import vip.mate.agentgraph.engine.GraphExecution.Hooks;
import vip.mate.agentgraph.engine.GraphExecution.Result;
import vip.mate.agentgraph.engine.GraphExecution.Trace;
import vip.mate.agentgraph.engine.GraphPlan;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Retain a diagnostic projection only. Never serialize the plan, tool arguments or the checkpoint. */
final class PreviewTrace implements Hooks {
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)bearer\\s+|basic\\s+|enc:v1:|private key|password|passwd|secret|token|authorization|cookie"
                    + "|api[-_ ]?key|credential|密码|密钥|令牌|sk-[\\w-]{8,}|https?://\\S+[@?]");
    private final List<Frame> frames = new ArrayList<>();
    private final Map<String, Integer> active = new HashMap<>();
    private final Map<String, Long> starts = new HashMap<>();
    private final Set<String> environment = new HashSet<>();
    final Snapshot snapshot;
    private boolean sealed;

    PreviewTrace(GraphPlan plan, String input) {
        collectEnvironment(plan);
        var nodes = new ArrayList<Node>();
        collectNodes(plan, "", nodes);
        snapshot = new Snapshot(safe(input), List.copyOf(nodes));
    }

    private void collectEnvironment(GraphPlan plan) {
        plan.environment().values().stream().filter(s -> !s.isBlank()).forEach(environment::add);
        plan.children().values().forEach(this::collectEnvironment);
    }

    private void collectNodes(GraphPlan plan, String prefix, List<Node> nodes) {
        plan.steps().values().stream().sorted((a, b) -> a.id().compareTo(b.id())).forEach(step -> {
            String path = prefix + step.id();
            nodes.add(new Node(path, step.type(), safe(step.option("label")), plan.routes().get(step.id())));
            var child = plan.children().get(step.id());
            if (child != null) collectNodes(child, path + "/", nodes);
        });
    }

    String safe(String text) {
        if (text == null || text.isEmpty()) return "";
        if (PRIVATE.matcher(text).find() || environment.stream().anyMatch(text::contains)) return "***";
        return text.length() > 16000 ? text.substring(0, 16000) + "…" : text;
    }

    private Change sanitize(Change change) {
        return new Change(change.key(), change.type(), change.operation(), safe(change.before()), safe(change.after()));
    }

    @Override
    public boolean streaming() {
        return true;
    }

    @Override
    public synchronized void starting(String path, Step step) {
        if (sealed) return;
        starts.put(path, System.nanoTime());
        active.put(path, frames.size());
        List<String> tools = switch (step.type()) {
            case "HTTP" -> List.of("HTTP " + step.option("method"));
            case "MCP" -> List.of("MCP " + safe(step.option("serverId") + " / " + step.option("tool")));
            default -> List.of();
        };
        frames.add(new Frame(path, "RUNNING", "", 0, "", "", List.of(), tools));
    }

    @Override
    public synchronized void input(String path, String input) {
        Integer index = active.get(path);
        if (index == null) return;
        var frame = frames.get(index);
        frames.set(index, new Frame(path, "RUNNING", "", 0, safe(input), "", List.of(), frame.tools()));
    }

    @Override
    public synchronized void tool(String path, String name) {
        Integer index = active.get(path);
        if (index == null) return;
        var frame = frames.get(index);
        if (frame.tools().size() >= 64) return;
        var tools = new ArrayList<>(frame.tools());
        tools.add(name.matches("[a-zA-Z0-9_.-]{1,128}") ? safe(name) : "***");
        frames.set(index, new Frame(path, "RUNNING", "", 0, frame.input(), "", List.of(), List.copyOf(tools)));
    }

    private long elapsed(String path) {
        Long start = starts.get(path);
        return start == null ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    @Override
    public synchronized void recorded(Trace trace) {
        if (sealed) return;
        String path = trace.path();
        Integer index = active.remove(path);
        var tools = index == null ? List.<String>of() : frames.get(index).tools();
        String status = switch (trace.branch()) {
            case "wait" -> "WAITING";
            case "error" -> "FAILED";
            default -> "SUCCEEDED";
        };
        var frame = new Frame(path, status, trace.branch(), elapsed(path), safe(trace.input()), safe(trace.output()),
                trace.changes().stream().map(this::sanitize).toList(), tools);
        if (index == null) frames.add(frame);
        else frames.set(index, frame);
        starts.remove(path);
    }

    synchronized void finish(Result result) {
        sealed = true;
        active.forEach((path, index) -> {
            var frame = frames.get(index);
            var issue = result.failure();
            String status = result.status().name();
            if (issue != null && issue.nodeId() != null && !path.equals(issue.nodeId())
                    && !path.endsWith("/" + issue.nodeId())) status = "CANCELLED";
            frames.set(index, new Frame(path, status, "", elapsed(path), frame.input(), "", List.of(), frame.tools()));
        });
        starts.clear();
        active.clear();
    }

    synchronized void resume() {
        sealed = false;
    }

    synchronized List<Frame> view() {
        var copy = new ArrayList<>(frames);
        active.forEach((path, index) -> {
            var frame = frames.get(index);
            copy.set(index, new Frame(path, frame.status(), "", elapsed(path), frame.input(), "", List.of(), frame.tools()));
        });
        return List.copyOf(copy);
    }
}
