package vip.mate.agentgraph.openapi;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.openapi.OpenCalls.Message;
import vip.mate.agentgraph.openapi.OpenCalls.Request;
import vip.mate.agentgraph.openapi.OpenCalls.Resume;
import vip.mate.agentgraph.openapi.OpenCalls.State;
import vip.mate.agentgraph.openapi.OpenCalls.Summary;
import vip.mate.agentgraph.openapi.OpenKeys.Client;
import vip.mate.common.result.R;

import java.io.IOException;
import java.util.List;

import static vip.mate.agentgraph.openapi.OpenSecurity.CLIENT;

@RestController
@RequiredArgsConstructor
@RequestMapping(OpenSecurity.BASE)
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = {"enabled", "open-api.enabled"}, havingValue = "true")
public class OpenController {
    private static final int MAX_BODY = 65536;
    private final OpenCalls calls;
    private final ObjectMapper json;
    public record Stop(String user) {}

    private <T> T body(HttpServletRequest req, Class<T> type) {
        try {
            byte[] bytes = req.getInputStream().readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw new AgentGraphProblem(413, "bodyLimit", null, "body");
            T value = json.readerFor(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(bytes);
            if (value == null) throw AgentGraphProblem.invalid("body");
            return value;
        } catch (IOException error) {
            throw new AgentGraphProblem(400, "invalidBody", null, "body");
        }
    }

    @ExceptionHandler(AgentGraphProblem.class)
    public ResponseEntity<R<Void>> problem(AgentGraphProblem error) {
        var response = ResponseEntity.status(error.getStatus()).contentType(MediaType.APPLICATION_JSON);
        if (error.getStatus() == 429) response.header("Retry-After", "1");
        return response.body(R.fail(error.getStatus(), error.getMessage()));
    }

    @ExceptionHandler(GraphFault.class)
    public ResponseEntity<R<Void>> resource(GraphFault error) {
        return switch (error.getMessage()) {
            case "variable", "type", "outputLimit" -> problem(AgentGraphProblem.invalid("inputs"));
            default -> problem(new AgentGraphProblem(409, "unavailable", null, "graph"));
        };
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<R<Void>> badParameter() {
        return problem(AgentGraphProblem.invalid("parameter"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<R<Void>> unavailable() {
        return problem(new AgentGraphProblem(503, "checkStatus", null, "run"));
    }

    @GetMapping
    public R<List<Summary>> list(@RequestAttribute(CLIENT) Client client) {
        return R.ok(calls.list(client));
    }

    @PostMapping(value = "/{graph}/chat", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<State> chat(@RequestAttribute(CLIENT) Client client, @PathVariable String graph, HttpServletRequest req) {
        return R.ok(calls.start(client, graph, body(req, Request.class), true, null));
    }

    @PostMapping(value = "/{graph}/chat/stream", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestAttribute(CLIENT) Client client, @PathVariable String graph,
                             HttpServletRequest req) throws IOException {
        return calls.stream(client, graph, body(req, Request.class));
    }

    @PostMapping(value = "/{graph}/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<State> submit(@RequestAttribute(CLIENT) Client client, @PathVariable String graph, HttpServletRequest req) {
        return R.ok(calls.start(client, graph, body(req, Request.class), false, null));
    }

    @GetMapping("/runs/{runId}")
    public R<State> query(@RequestAttribute(CLIENT) Client client, @PathVariable String runId,
                          @RequestParam(required = false) String user) {
        return R.ok(calls.query(client, user, runId));
    }

    @PostMapping(value = "/runs/{runId}/resume", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<State> resume(@RequestAttribute(CLIENT) Client client, @PathVariable String runId, HttpServletRequest req) {
        return R.ok(calls.resume(client, runId, body(req, Resume.class)));
    }

    @PostMapping(value = "/runs/{runId}/stop", consumes = MediaType.APPLICATION_JSON_VALUE)
    public R<State> stop(@RequestAttribute(CLIENT) Client client, @PathVariable String runId, HttpServletRequest req) {
        return R.ok(calls.stop(client, runId, body(req, Stop.class).user()));
    }

    @GetMapping("/conversations/{chat}/messages")
    public R<List<Message>> history(@RequestAttribute(CLIENT) Client client, @PathVariable String chat,
                                    @RequestParam(required = false) String user,
                                    @RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        return R.ok(calls.history(client, user, chat, page, size));
    }
}
