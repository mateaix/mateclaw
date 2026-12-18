package vip.mate.observability;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.RemovalCause;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.function.Supplier;

@Slf4j
final class WorkspaceSpanExporter implements SpanExporter {
    static final AttributeKey<Long> WORKSPACE = AttributeKey.longKey("langfuse.observation.metadata.workspaceId");
    static final AttributeKey<Long> AGENT = AttributeKey.longKey("langfuse.observation.metadata.agentId");
    static final AttributeKey<String> REVISION = AttributeKey.stringKey("mateclaw.tracing.revision");

    private final Supplier<LangfuseSettingsService> service;
    private final Cache<String, SpanExporter> destinations = Caffeine.newBuilder()
            .maximumSize(128).expireAfterAccess(Duration.ofMinutes(10))
            .removalListener((String key, SpanExporter exporter, RemovalCause cause) -> exporter.shutdown()).build();

    WorkspaceSpanExporter(Supplier<LangfuseSettingsService> service) {
        this.service = service;
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        var groups = new HashMap<Long, List<SpanData>>();
        for (var span : spans) {
            Long workspace = span.getAttributes().get(WORKSPACE);
            if (workspace != null) groups.computeIfAbsent(workspace, ignored -> new ArrayList<>()).add(span);
        }
        var results = new ArrayList<CompletableResultCode>();
        groups.forEach((workspace, batch) -> {
            try {
                var settings = service.get();
                var config = settings.current(workspace);
                // A batch may outlive a disable, key rotation or change of capture permissions.
                batch.removeIf(span -> {
                    var attributes = span.getAttributes();
                    Long agent = attributes.get(AGENT);
                    return agent == null || !config.allows(agent) || !config.version().equals(attributes.get(REVISION));
                });
                if (batch.isEmpty() || config.workspaceId() != workspace) return;
                settings.checkDestination(config);
                var exporter = destinations.get(config.version(), ignored -> {
                    var builder = OtlpHttpSpanExporter.builder().setEndpoint(config.endpoint())
                            .setConnectTimeout(Duration.ofSeconds(3)).setTimeout(Duration.ofSeconds(6));
                    if (config.host().startsWith("http://")) {
                        builder.setComponentLoader(LangfuseHttpSender.LOADER);
                    }
                    config.headers().forEach(builder::addHeader);
                    return builder.build();
                });
                results.add(exporter.export(batch));
            } catch (RuntimeException ex) {
                log.warn("Tracing unavailable for workspace {} ({})", workspace, ex.getClass().getSimpleName());
                results.add(CompletableResultCode.ofFailure());
            }
        });
        return CompletableResultCode.ofAll(results);
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofAll(destinations.asMap().values().stream().map(SpanExporter::flush).toList());
    }

    @Override
    public CompletableResultCode shutdown() {
        destinations.invalidateAll();
        return CompletableResultCode.ofSuccess();
    }
}
