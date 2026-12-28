package gg.gaming.orders.common;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import java.util.Map;

/**
 * Reads and restores trace context through the OpenTelemetry API (the Java agent supplies it at
 * runtime), for work that is stored now and finished later. The readers return {@code null}
 * off-agent (e.g. tests) rather than the all-zero invalid id. Reading MDC here does NOT work: the
 * agent's logback-MDC instrumentation only enriches log output, not the live MDC map.
 */
public final class Tracing {

  /** Carrier getter over a single-entry {@code traceparent} map. */
  private static final TextMapGetter<Map<String, String>> GETTER =
      new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Map<String, String> carrier) {
          return carrier.keySet();
        }

        @Override
        public String get(Map<String, String> carrier, String key) {
          return carrier == null ? null : carrier.get(key);
        }
      };

  private Tracing() {}

  /** Trace id (32 hex) of the active span, or {@code null} when none is valid. */
  public static String currentTraceId() {
    var ctx = Span.current().getSpanContext();
    return ctx.isValid() ? ctx.getTraceId() : null;
  }

  /**
   * Full W3C traceparent ({@code 00-<trace>-<span>-<flags>}) of the active span, or {@code null}
   * when none is valid. The full form (with span id) is what the outbox poller needs to
   * re-establish the context and chain the published Kafka span into this trace — trace_id alone is
   * insufficient.
   */
  public static String currentTraceParent() {
    var ctx = Span.current().getSpanContext();
    if (!ctx.isValid()) {
      return null;
    }
    return "00-" + ctx.getTraceId() + "-" + ctx.getSpanId() + "-" + ctx.getTraceFlags().asHex();
  }

  /** The current context with the stored span as parent, or unchanged if none was stored. */
  public static Context contextFrom(String traceParent) {
    if (traceParent == null || traceParent.isBlank()) {
      return Context.current();
    }
    return W3CTraceContextPropagator.getInstance()
        .extract(Context.current(), Map.of("traceparent", traceParent), GETTER);
  }

  /**
   * Runs {@code work} in a span that continues the stored trace instead of the caller's, so a saga
   * finished by a Stripe webhook or the recovery worker stays in the trace that started it
   * (ADR-025). The new span and the caller's link to each other. Runs {@code work} as is when there
   * is no stored trace or the caller is already in it.
   */
  public static void resume(String traceParent, String spanName, long orderId, Runnable work) {
    Span caller = Span.current();
    Context origin = contextFrom(traceParent);
    SpanContext originSpan = Span.fromContext(origin).getSpanContext();
    if (!originSpan.isValid()
        || originSpan.getTraceId().equals(caller.getSpanContext().getTraceId())) {
      work.run();
      return;
    }

    Span span =
        GlobalOpenTelemetry.getTracer("gg-orders")
            .spanBuilder(spanName)
            .setParent(origin)
            .addLink(caller.getSpanContext())
            .setAttribute("order.id", orderId)
            .startSpan();
    caller.addLink(span.getSpanContext());
    try (Scope ignored = origin.with(span).makeCurrent()) {
      work.run();
    } catch (RuntimeException e) {
      span.recordException(e);
      span.setStatus(StatusCode.ERROR);
      throw e;
    } finally {
      span.end();
    }
  }
}
