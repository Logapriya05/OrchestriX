package com.orchestrix.common.observability;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/**
 * Keeps one trace going from the request that starts a run to the workers that later run its
 * tasks. Nothing connects those two in memory, so the trace context is stored with the run.
 */
@Component
public class RunTracing {

    private static final String TRACE_PARENT = "traceparent"; // W3C Trace Context

    private final Tracer tracer;
    private final Propagator propagator;

    public RunTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    /** The current trace context in W3C form, or null outside a trace. */
    public String currentTraceParent() {
        Span span = tracer.currentSpan();
        if (span == null) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(span.context(), carrier, Map::put);
        return carrier.get(TRACE_PARENT);
    }

    /** Runs the body in a new span of the given trace, or of a new trace if there is none. */
    public void inSpan(String traceParent, String name, Consumer<Span> body) {
        Map<String, String> carrier = traceParent == null ? Map.of() : Map.of(TRACE_PARENT, traceParent);
        Span span = propagator.extract(carrier, Map::get).name(name).kind(Span.Kind.CONSUMER).start();
        try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
            body.accept(span);
        } catch (RuntimeException e) {
            span.error(e);
            throw e;
        } finally {
            span.end();
        }
    }

    /** Makes the current trace available to a call that runs on another thread. */
    public <T> Callable<T> wrap(Callable<T> call) {
        return tracer.currentTraceContext().wrap(call);
    }
}
