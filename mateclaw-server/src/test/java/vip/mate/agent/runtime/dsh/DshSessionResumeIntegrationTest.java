package vip.mate.agent.runtime.dsh;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vip.mate.agent.runtime.contract.RuntimeEventType;
import vip.mate.agent.runtime.contract.RuntimeSession;
import vip.mate.agent.runtime.dsh.management.DshRuntimeConfigService;
import vip.mate.agent.runtime.dsh.management.DshRuntimeConfiguration;
import vip.mate.config.ConversationWindowProperties;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.llm.service.ModelProviderService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Real subprocess transport with a synthetic SDK; does not certify an official release. */
class DshSessionResumeIntegrationTest {
    @TempDir Path directory;

    @Test void twoProcessesResumeTheSameSessionAndSendOnlyNewInput() throws Exception {
        Path executable = Files.writeString(directory.resolve("runtime.py"), """
                #!/usr/bin/env python3
                import json,pathlib,sys
                def emit(x): print(json.dumps({'jsonrpc':'2.0',**x}),flush=True)
                for line in sys.stdin:
                    req=json.loads(line)
                    with open('requests.jsonl','a') as log: log.write(json.dumps(req)+'\\n')
                    if req['method']=='initialize':
                        emit({'id':req['id'],'result':{'serverInfo':{'name':'deepseek-harness-sdk-runtime','version':'0.0.1'}}})
                    elif req['method']=='session/resume':
                        if pathlib.Path('reject-resume').exists():emit({'id':req['id'],'error':{'code':-32601,'message':'unsupported resume'}})
                        else:emit({'id':req['id'],'result':{}})
                    elif req['method']=='shutdown': break
                    elif req['method']=='session/prompt':
                        sid=req['params']['sessionId']
                        emit({'id':req['id'],'result':{'messageId':'m'}})
                        def event(seq,t,d):emit({'method':'session.event','params':{'sessionId':sid,'event':{'seq':seq,'type':t,'data':d}}})
                        event(1,'agent/inbox/spliced',{'inserted':[{'id':'m'}]})
                        event(2,'assistant/message',{'message':{'content':[{'type':'text','text':'OK'}]}})
                        event(3,'turn/end',{'reason':{'kind':'completed'}})
                        emit({'method':'session.status','params':{'sessionId':sid,'status':'idle'}})
                """);
        assertTrue(executable.toFile().setExecutable(true));
        var config = new DshRuntimeConfiguration(executable.toString(), "", directory.toString(), "", "model", "",
                "sdk", List.of(), directory.resolve("homes").toString(), "high", "resume");
        var settings = mock(DshRuntimeConfigService.class);
        when(settings.resolve()).thenReturn(config);
        var service = new DshRuntimeService(new ObjectMapper(), mock(ModelConfigService.class), mock(ModelProviderService.class), settings, new ConversationWindowProperties());
        run(service, "historical framing + first input", "first input", "low");
        run(service, "historical framing + second input", "second input", "inherit");
        Files.writeString(directory.resolve("reject-resume"), "");
        try (var connection = service.start(new RuntimeSession("root", "root", 1L, 2L, "model", directory, Map.of()))) {
            var error = assertThrows(IllegalStateException.class, () -> connection.prompt("must not replay").collectList().block(Duration.ofSeconds(15)));
            assertTrue(error.getMessage().contains("DSH_RESUME_REJECTED"));
        }
        var mapper = new ObjectMapper();
        List<JsonNode> requests = Files.readAllLines(directory.resolve("requests.jsonl")).stream().map(line -> {
            try { return mapper.readTree(line); } catch (Exception error) { throw new IllegalArgumentException(error); }
        }).toList();
        var prompts = requests.stream().filter(r -> r.path("method").asText().equals("session/prompt")).toList();
        assertEquals(2, prompts.size());
        assertEquals(prompts.getFirst().path("params").path("sessionId"), prompts.getLast().path("params").path("sessionId"));
        assertEquals("second input", prompts.getLast().path("params").path("contentBlocks").get(0).path("text").asText());
        assertEquals(2, requests.stream().filter(r -> r.path("method").asText().equals("session/resume")).count());
        var init = requests.stream().filter(r -> r.path("method").asText().equals("initialize")).toList();
        assertEquals("low", init.getFirst().path("params").path("reasoningEffort").asText());
        assertEquals("high", init.getLast().path("params").path("reasoningEffort").asText());
        assertFalse(init.getLast().path("params").has("apiKey"));
    }

    private void run(DshRuntimeService service, String enriched, String current, String effort) throws Exception {
        var finished = new CountDownLatch(1);
        try (var connection = service.start(new RuntimeSession("root", "root", 1L, 2L, "model", directory, Map.of()))) {
            var events = connection.prompt(enriched).contextWrite(context -> context.put("dsh.current_input", current).put("dsh.reasoning_effort", effort))
                    .doFinally(signal -> finished.countDown()).collectList().block(Duration.ofSeconds(15));
            assertTrue(finished.await(10, TimeUnit.SECONDS));
            assertTrue(events.stream().anyMatch(e -> e.type() == RuntimeEventType.COMPLETED), events.toString());
        }
    }
}
