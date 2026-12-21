package vip.mate.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationView;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Hooks;
import vip.mate.observability.LangfuseSettings.Content;
import vip.mate.tool.builtin.DelegationContext;

import java.time.Duration;
import java.util.concurrent.CancellationException;

@Component
@Slf4j
final class LangfuseObservationHandler implements ObservationHandler<Observation.Context>, SmartInitializingSingleton {
    private final SdkTracerProvider provider;
    private final ObjectProvider<ObservationRegistry> registries;

    @Autowired
    LangfuseObservationHandler(ObjectProvider<LangfuseSettingsService> settings,
                               ObjectProvider<ObservationRegistry> registries) {
        this(SdkTracerProvider.builder().addSpanProcessor(BatchSpanProcessor.builder(
                new WorkspaceSpanExporter(settings::getObject)).setScheduleDelay(Duration.ofSeconds(1)).build()).build(),
                registries);
    }

    LangfuseObservationHandler(SdkTracerProvider provider, ObjectProvider<ObservationRegistry> registries) {
        this.provider = provider;
        this.registries = registries;
    }

    @Override
    public void afterSingletonsInstantiated() {
        ObservationThreadLocalAccessor.getInstance().setObservationRegistry(registries.getObject());
        Hooks.enableAutomaticContextPropagation();
    }

    @PreDestroy
    void close() {
        provider.close();
    }

    record Policy(long workspace, long agent, String agentName, String revision, Content content,
                  String session, String title) {}

    static final class Activity extends Observation.Context {
        final Policy policy;
        final Policy rootPolicy;
        final Activity parent;
        final DetachedTrace detached;
        final String type;
        final String name;
        Span span = Span.getInvalid();

        Activity(Policy policy, Activity parent, String type, String name) {
            this(policy, parent, type, name, null);
        }

        Activity(Policy policy, Activity parent, String type, String name, DetachedTrace detached) {
            this.policy = policy;
            this.rootPolicy = parent == null ? policy : parent.rootPolicy;
            this.parent = parent;
            this.detached = detached;
            this.type = type;
            this.name = name;
        }

        void fail(String reason) {
            span.setStatus(StatusCode.ERROR, reason).setAttribute("langfuse.observation.level", "ERROR")
                    .setAttribute("langfuse.observation.status_message", reason);
        }

        void safely(Runnable capture) {
            if (!span.isRecording()) return;
            try {
                capture.run();
            } catch (RuntimeException ex) {
                log.debug("Skipped trace attributes ({})", ex.getClass().getSimpleName());
            }
        }
    }

    // A denied turn is a boundary too. Never search past it for an enabled ancestor.
    static Activity nearest(ObservationView observation) {
        while (observation != null) {
            var context = observation.getContextView();
            if (context instanceof Activity activity) return activity;
            observation = context.getParentObservation();
        }
        return null;
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof Activity || context instanceof ChatModelObservationContext;
    }

    @Override
    public void onStart(Observation.Context context) {
        if (!(context instanceof Activity activity) || activity.policy == null) return;
        var policy = activity.policy;
        var root = activity.rootPolicy;
        var builder = provider.get("mateclaw.langfuse").spanBuilder(activity.name)
                .setAttribute(WorkspaceSpanExporter.WORKSPACE, policy.workspace())
                .setAttribute(WorkspaceSpanExporter.AGENT, policy.agent())
                .setAttribute(WorkspaceSpanExporter.REVISION, policy.revision())
                .setAttribute("langfuse.trace.name", root.title())
                .setAttribute("langfuse.trace.metadata.workspaceId", Long.toString(policy.workspace()))
                .setAttribute("langfuse.trace.metadata.agentId", Long.toString(root.agent()))
                .setAttribute("langfuse.observation.type", activity.type);
        if (activity.parent == null) {
            builder.setNoParent();
            if (activity.detached != null) builder.addLink(activity.detached.source());
        } else {
            if (!activity.parent.span.isRecording()) return;
            builder.setParent(Context.root().with(activity.parent.span));
        }
        if (root.session() != null) builder.setAttribute("session.id", root.session());
        if ("agent".equals(activity.type) && (activity.parent != null || activity.detached != null)) {
            describeDelegation(builder, activity);
        }
        activity.span = builder.startSpan();
    }

    private static void describeDelegation(SpanBuilder builder, Activity activity) {
        var delegation = DelegationContext.current();
        var link = activity.detached;
        String prefix = "langfuse.observation.metadata.";
        boolean parallel = activity.parent != null && "tool".equals(activity.parent.type)
                && "delegateParallel".equals(activity.parent.name);
        String mode = link != null ? "async" : parallel ? "parallel" : "sync";
        builder.setAttribute(prefix + "delegationMode", mode)
                .setAttribute(prefix + "depth", delegation.depth())
                .setAttribute(prefix + "parentAgentId", link == null ? activity.parent.policy.agent() : link.agent())
                .setAttribute(prefix + "rootAgentId", link == null ? activity.rootPolicy.agent() : link.rootAgent());
        if (delegation.currentSubagentId() != null) {
            builder.setAttribute(prefix + "subagentId", delegation.currentSubagentId());
        }
        if (activity.policy.session() != null) builder.setAttribute(prefix + "childSessionId", activity.policy.session());
        if (link != null) {
            builder.setAttribute(prefix + "parentTraceId", link.source().getTraceId())
                    .setAttribute(prefix + "parentSpanId", link.source().getSpanId());
        }
    }

    @Override
    public void onStop(Observation.Context context) {
        if (context instanceof ChatModelObservationContext model) {
            // Enrich the attempt, never emit a duplicate generation for instrumented Spring AI providers.
            var activity = nearest(model.getParentObservation());
            if (activity != null && "generation".equals(activity.type)) activity.safely(() -> {
                var response = model.getResponse();
                if (response != null && response.getMetadata().getModel() != null) {
                    activity.span.setAttribute("gen_ai.response.model", response.getMetadata().getModel());
                }
            });
        } else if (context instanceof Activity activity) {
            Throwable error = activity.getError();
            if (error instanceof CancellationException) activity.span.setAttribute("mateclaw.cancelled", true);
            else if (error != null) activity.fail(error.getClass().getSimpleName());
            activity.span.end();
        }
    }
}
