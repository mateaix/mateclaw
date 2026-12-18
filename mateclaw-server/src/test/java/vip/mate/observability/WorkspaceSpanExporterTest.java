package vip.mate.observability;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;
import vip.mate.observability.LangfuseSettings.Content;
import vip.mate.observability.LangfuseSettings.Scope;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkspaceSpanExporterTest {
    @Test
    void routesMixedBatchAndDropsStaleDisabledAndOutOfScopeSpans() throws Exception {
        var settings = mock(LangfuseSettingsService.class);
        try (var a = new Receiver(1); var b = new Receiver(2); var exporter = new WorkspaceSpanExporter(() -> settings)) {
            when(settings.current(1)).thenReturn(a.config);
            when(settings.current(2)).thenReturn(b.config);
            when(settings.current(3)).thenReturn(LangfuseSettings.disabled(3));
            var batch = new ArrayList<SpanData>();
            try (var sdk = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {
                @Override public CompletableResultCode export(Collection<SpanData> spans) {
                    batch.addAll(spans);
                    return CompletableResultCode.ofSuccess();
                }
                @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
                @Override public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
            })).build()) {
                var tracer = sdk.get("test");
                for (var entry : List.of("1:101:v1:alpha", "2:102:v2:bravo", "3:103:v3:disabled",
                        "1:101:v0:stale", "1:102:v1:unselected")) {
                    var parts = entry.split(":");
                    tracer.spanBuilder(parts[3]).setAttribute(WorkspaceSpanExporter.WORKSPACE, Long.parseLong(parts[0]))
                            .setAttribute(WorkspaceSpanExporter.AGENT, Long.parseLong(parts[1]))
                            .setAttribute(WorkspaceSpanExporter.REVISION, parts[2]).startSpan().end();
                }
                tracer.spanBuilder("unscoped").startSpan().end();
            }
            assertThat(exporter.export(batch).join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
            assertThat(a.upgrades).isEmpty();
            assertThat(b.upgrades).isEmpty();
            assertThat(a.auth).containsExactly("Basic cGstMTpzay0x");
            assertThat(b.auth).containsExactly("Bearer sk-2");
            assertThat(b.projects).containsExactly("project-2");
            assertThat(a.payloads).singleElement().asString().contains("alpha")
                    .doesNotContain("bravo", "stale", "unselected", "disabled", "unscoped");
            assertThat(b.payloads).singleElement().asString().contains("bravo").doesNotContain("alpha", "disabled");
            when(settings.current(1)).thenReturn(LangfuseSettings.disabled(1));
            when(settings.current(2)).thenReturn(LangfuseSettings.disabled(2));
            exporter.export(batch).join(10, TimeUnit.SECONDS);
            assertThat(a.payloads).hasSize(1);
            assertThat(b.payloads).hasSize(1);
        }
    }

    private static final class Receiver implements AutoCloseable {
        final List<String> auth = new CopyOnWriteArrayList<>();
        final List<String> upgrades = new CopyOnWriteArrayList<>();
        final List<String> projects = new CopyOnWriteArrayList<>();
        final List<String> payloads = new CopyOnWriteArrayList<>();
        final HttpServer server;
        final LangfuseSettings config;

        Receiver(long id) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/public/otel/v1/traces", exchange -> {
                try (exchange) {
                    var headers = exchange.getRequestHeaders();
                    if (headers.containsKey("Upgrade") || headers.containsKey("HTTP2-Settings")) {
                        upgrades.add(headers.getFirst("Upgrade"));
                    }
                    auth.add(exchange.getRequestHeaders().getFirst("Authorization"));
                    projects.add(exchange.getRequestHeaders().getFirst("langfuse-project-id"));
                    payloads.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
                    exchange.sendResponseHeaders(200, -1);
                }
            });
            server.start();
            config = new LangfuseSettings(id, "v" + id, true, "http://127.0.0.1:" + server.getAddress().getPort(),
                    id == 1 ? "pk-1" : "project-2", "sk-" + id, true, Scope.SELECTED, Set.of(100 + id), Content.NONE);
        }

        @Override public void close() { server.stop(0); }
    }
}
