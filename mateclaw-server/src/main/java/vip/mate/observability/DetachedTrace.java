package vip.mate.observability;

import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import vip.mate.observability.LangfuseObservationHandler.Policy;

/** Only immutable identifiers cross the queue. Never retain an observation or a live span. */
public record DetachedTrace(String subagentId, SpanContext source, long workspace, String revision,
                            long agent, long rootAgent, String session) {
    private static final ContextKey<DetachedTrace> KEY = ContextKey.named("mateclaw.detached-delegation");

    public static DetachedTrace capture(String subagentId) {
        var parent = LangfuseObservationHandler.nearest(ObservationThreadLocalAccessor.getInstance().getValue());
        if (parent == null || !parent.span.isRecording()) return null;
        var policy = parent.policy;
        return new DetachedTrace(subagentId, parent.span.getSpanContext(), policy.workspace(), policy.revision(),
                policy.agent(), parent.rootPolicy.agent(), policy.session());
    }

    public static Scope open(DetachedTrace trace) {
        return trace == null ? Scope.noop() : Context.current().with(KEY, trace).makeCurrent();
    }

    static DetachedTrace current(String subagentId) {
        var trace = Context.current().get(KEY);
        return trace != null && subagentId != null && subagentId.equals(trace.subagentId()) ? trace : null;
    }

    boolean matches(Policy child, String parentSession) {
        return workspace == child.workspace() && revision.equals(child.revision())
                && session != null && session.equals(parentSession);
    }
}
