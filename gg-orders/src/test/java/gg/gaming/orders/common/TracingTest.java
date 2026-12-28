package gg.gaming.orders.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class TracingTest {

  private static final String TRACE_ID = "0af7651916cd43dd8448eb211c80319c";
  private static final String PARENT_ID = "b7ad6b7169203331";
  private static final String STORED = "00-" + TRACE_ID + "-" + PARENT_ID + "-01";

  @RegisterExtension static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

  @Test
  void resumeContinuesTheStoredTraceAndLinksBothWays() {
    AtomicReference<String> inside = new AtomicReference<>();
    inCaller(
        () -> Tracing.resume(STORED, "step", 7, () -> inside.set(Tracing.currentTraceParent())));

    SpanData step = span("step");
    SpanData caller = span("caller");
    assertThat(step.getTraceId()).isEqualTo(TRACE_ID);
    assertThat(step.getParentSpanId()).isEqualTo(PARENT_ID);
    assertThat(step.getAttributes().get(AttributeKey.longKey("order.id"))).isEqualTo(7);
    assertThat(inside).hasValue("00-" + TRACE_ID + "-" + step.getSpanId() + "-01");
    assertThat(step.getLinks())
        .extracting(LinkData::getSpanContext)
        .containsExactly(caller.getSpanContext());
    assertThat(caller.getLinks())
        .extracting(link -> link.getSpanContext().getSpanId())
        .containsExactly(step.getSpanId());
  }

  @Test
  void resumeRestoresTheCallersSpanAndMarksAFailure() {
    IllegalStateException boom = new IllegalStateException("boom");
    inCaller(
        () -> {
          Span caller = Span.current();
          assertThatThrownBy(
                  () ->
                      Tracing.resume(
                          STORED,
                          "step",
                          7,
                          () -> {
                            throw boom;
                          }))
              .isSameAs(boom);
          assertThat(Span.current()).isSameAs(caller);
        });

    assertThat(span("step").getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
  }

  @Test
  void resumeAddsNoSpanWhenThereIsNothingToResume() {
    inCaller(
        () -> {
          String own = Tracing.currentTraceParent();
          for (String stored : new String[] {null, "", "garbage", own}) {
            AtomicReference<String> inside = new AtomicReference<>();
            Tracing.resume(stored, "step", 7, () -> inside.set(Tracing.currentTraceParent()));
            assertThat(inside).as("stored: %s", stored).hasValue(own);
          }
        });

    assertThat(OTEL.getSpans()).extracting(SpanData::getName).containsExactly("caller");
  }

  private static void inCaller(Runnable work) {
    Span caller = OTEL.getOpenTelemetry().getTracer("test").spanBuilder("caller").startSpan();
    try (Scope ignored = caller.makeCurrent()) {
      work.run();
    } finally {
      caller.end();
    }
  }

  private static SpanData span(String name) {
    return OTEL.getSpans().stream().filter(s -> s.getName().equals(name)).findFirst().orElseThrow();
  }
}
