<a href="https://www.soklet.com">
    <picture>
        <source media="(prefers-color-scheme: dark)" srcset="https://cdn.soklet.com/soklet-gh-logo-dark-v2.png">
        <img alt="Soklet" src="https://cdn.soklet.com/soklet-gh-logo-light-v2.png" width="300" height="101">
    </picture>
</a>

# Soklet OpenTelemetry Integration (otel)

[OpenTelemetry](https://opentelemetry.io) integration for [Soklet](https://www.soklet.com), implemented via [`MetricsCollector`](https://javadoc.soklet.com/com/soklet/MetricsCollector.html) for metrics and [`LifecycleObserver`](https://javadoc.soklet.com/com/soklet/LifecycleObserver.html) for traces.

## What Is It?

This Soklet add-on library provides
[`OpenTelemetryMetricsCollector`](https://otel.javadoc.soklet.com/com/soklet/otel/OpenTelemetryMetricsCollector.html),
a production-oriented implementation of Soklet's
[`MetricsCollector`](https://javadoc.soklet.com/com/soklet/MetricsCollector.html) interface.
It also provides
[`OpenTelemetryLifecycleObserver`](https://otel.javadoc.soklet.com/com/soklet/otel/OpenTelemetryLifecycleObserver.html),
a production-oriented implementation of Soklet's
[`LifecycleObserver`](https://javadoc.soklet.com/com/soklet/LifecycleObserver.html) interface.

The metrics collector records HTTP, SSE, and modern MCP event telemetry into OpenTelemetry
[`Meter`](https://javadoc.io/doc/io.opentelemetry/opentelemetry-api/1.67.0/io/opentelemetry/api/metrics/Meter.html)
instruments (counters, up-down counters,
and histograms), so your existing OTel pipeline/exporter stack can collect and ship metrics.
The lifecycle observer creates OpenTelemetry server spans for HTTP requests, streaming responses, SSE
connections, and admitted MCP requests. HTTP/SSE spans use Soklet's parsed HTTP W3C trace context when
available; MCP spans use only the validated trace context carried in MCP metadata.

With adapter 2.1.0, installing the observer's request interceptor makes the server span
current during HTTP resource methods and SSE handshakes. An MCP handler can open a scope for its
admitted request. See [Application span scopes](#application-span-scopes).

Its only dependency other than [Soklet](https://www.soklet.com) is [opentelemetry-java](https://github.com/open-telemetry/opentelemetry-java) (the Java implementation of the OpenTelemetry API).

Like [Soklet](https://www.soklet.com), Java 21+ is required.

## Installation

To use the integration with Soklet 4.1.0, declare both dependencies:

```xml
<dependency>
  <groupId>com.soklet</groupId>
  <artifactId>soklet-otel</artifactId>
  <version>2.1.0</version>
</dependency>
<dependency>
  <groupId>com.soklet</groupId>
  <artifactId>soklet</artifactId>
  <version>4.1.0</version>
</dependency>
```

Version 2.1.0 requires Java 21 or later. It is built against Soklet 4.0.0 and is
the supported integration for Soklet 4.0.0 and 4.1.0.
Upgrade build toolchains and deployment runtimes that still use Java 17 before adopting these releases.
The prior soklet-otel 1.3.1 release targets Soklet 3.5.1. Soklet is a provided dependency of this
integration, so applications should continue to declare their Soklet dependency explicitly.

## Usage

Create a collector and observer and wire them into
[`SokletConfig`](https://javadoc.soklet.com/com/soklet/SokletConfig.html):

```java
import com.soklet.SokletConfig;
import com.soklet.HttpServer;
import com.soklet.otel.OpenTelemetryLifecycleObserver;
import com.soklet.otel.OpenTelemetryMetricsCollector;
import io.opentelemetry.api.OpenTelemetry;
import java.util.List;

// Acquire an OpenTelemetry instance from wherever you'd like...
OpenTelemetry openTelemetry = myOpenTelemetry();

// ...and use it to drive Soklet's OpenTelemetry integrations.
SokletConfig config = SokletConfig.withHttpServer(
  HttpServer.fromPort(8080)
).metricsCollector(
  OpenTelemetryMetricsCollector.withOpenTelemetry(openTelemetry)
    // Optional: SOKLET for fully-custom soklet.* HTTP metric names
    // .metricNamingStrategy(OpenTelemetryMetricsCollector.MetricNamingStrategy.SOKLET)
    .instrumentationName("com.mycompany.myapp.soklet")
    .instrumentationVersion("1.0.0")
    .build()
).lifecycleObservers(List.of(
  OpenTelemetryLifecycleObserver.withOpenTelemetry(openTelemetry)
    .instrumentationName("com.mycompany.myapp.soklet")
    .instrumentationVersion("1.0.0")
    .build()
  )
).build();
```

The tracing observer neither writes log events to stderr nor exports
OpenTelemetry logs. Configuring it replaces Soklet's unconfigured default
observer. Add an application logging observer to the same collection, or
include [`LifecycleObserver.defaultInstance()`](<https://javadoc.soklet.com/com/soklet/LifecycleObserver.html#defaultInstance()>)
for stderr logging. Custom observers inherit a no-op log callback in Soklet
4.0.0; see [Event Logging](https://www.soklet.com/docs/request-lifecycle#event-logging)
for application log routing.

Related API references:

- [`OpenTelemetryMetricsCollector`](https://otel.javadoc.soklet.com/com/soklet/otel/OpenTelemetryMetricsCollector.html)
- [`OpenTelemetryMetricsCollector.MetricNamingStrategy`](https://otel.javadoc.soklet.com/com/soklet/otel/OpenTelemetryMetricsCollector.MetricNamingStrategy.html)
- [`OpenTelemetryLifecycleObserver`](https://otel.javadoc.soklet.com/com/soklet/otel/OpenTelemetryLifecycleObserver.html)
- [`SpanPolicy`](https://otel.javadoc.soklet.com/com/soklet/otel/SpanPolicy.html)
- [`SpanNamingStrategy`](https://otel.javadoc.soklet.com/com/soklet/otel/SpanNamingStrategy.html)
- [`OpenTelemetry`](https://javadoc.io/doc/io.opentelemetry/opentelemetry-api/1.67.0/io/opentelemetry/api/OpenTelemetry.html)
- [`Meter`](https://javadoc.io/doc/io.opentelemetry/opentelemetry-api/1.67.0/io/opentelemetry/api/metrics/Meter.html)
- [`SokletConfig`](https://javadoc.soklet.com/com/soklet/SokletConfig.html)
- [`HttpServer`](https://javadoc.soklet.com/com/soklet/HttpServer.html)
- [`MetricsCollector`](https://javadoc.soklet.com/com/soklet/MetricsCollector.html)
- [`LifecycleObserver`](https://javadoc.soklet.com/com/soklet/LifecycleObserver.html)

Creating a builder does not read or initialize `GlobalOpenTelemetry`. If no explicit OpenTelemetry
instance, meter, or tracer is configured, the global is resolved when `build()` is called, so register
the SDK before building the integration. Both integrations default their instrumentation version to
the library JAR's `Implementation-Version` when available; `instrumentationVersion(...)` overrides it.
An explicitly supplied tracer retains its own instrumentation scope even if
`instrumentationName` or `instrumentationVersion` is configured afterward.

If you already have a
[`Meter`](https://javadoc.io/doc/io.opentelemetry/opentelemetry-api/1.67.0/io/opentelemetry/api/metrics/Meter.html),
wire directly:

```java
OpenTelemetryMetricsCollector collector =
  OpenTelemetryMetricsCollector.withMeter(myMeter).build();
```

HTTP and SSE parent extraction uses validated W3C `traceparent` and `tracestate` from
Soklet requests. The SDK's configured propagators are not consulted: B3, Jaeger,
and X-Ray headers do not supply parents. Configure upstream W3C propagation when
using this integration. MCP parenting uses validated MCP metadata as described below.

## Emitted Metrics

HTTP metric names depend on the selected strategy (default: `SEMCONV`):

| `SEMCONV` name | `SOKLET` name | Kind and unit |
| --- | --- | --- |
| `http.server.active_requests` | `soklet.server.requests.active` | Up-down counter, `{request}` |
| `http.server.request.duration` | `soklet.server.request.duration` | Histogram, `s` |
| `http.server.request.body.size` | `soklet.server.request.body.size` | Histogram, `By` |
| `http.server.response.body.size` | `soklet.server.response.body.size` | Histogram, `By` |

Request-body size is encoded payload bytes as transferred with `SEMCONV` (excluding headers
and transfer framing), or handler-visible bytes with `SOKLET`. For finite responses, adapter 2.1.0
records zero bytes for `HEAD` under `SEMCONV`, including timeout responses. For other methods it records
the encoded payload length from the built-in Soklet 4.1 HTTP transport, including dynamic gzip, and falls
back to the finalized marshaled body length when encoding feedback is unavailable. `SOKLET` uses the
finalized marshaled body length.

HTTP requests shed with 503 before handler dispatch create no request span or
`http.server.request.duration` sample; they increment `soklet.server.requests.rejected`.
Parser rejections such as 400 and 431 increment `soklet.server.transport.failures`
without creating handler spans or request-duration samples.

Soklet-specific metrics (all strategies):

- `soklet.server.connections.accepted`
- `soklet.server.connections.rejected`
- `soklet.server.requests.accepted`
- `soklet.server.requests.rejected`
- `soklet.server.request.read.failures`
- `soklet.server.request.throwables` (Counter, `{throwable}`; counts observed throwables, not failed requests)
- `soklet.server.transport.failures` (`soklet.server.type`, `soklet.failure.reason`, optional `error.type`)
- `soklet.server.response.write.duration`
- `soklet.server.response.write.failures`
- `soklet.sse.streams.active`
- `soklet.sse.streams.established`
- `soklet.sse.handshakes.rejected`
- `soklet.sse.streams.terminated`
- `soklet.sse.stream.duration`
- `soklet.sse.events.written`
- `soklet.sse.events.write.failures`
- `soklet.sse.events.write.duration`
- `soklet.sse.events.delivery.lag`
- `soklet.sse.events.payload.size`
- `soklet.sse.events.queue.depth`
- `soklet.sse.events.dropped`
- `soklet.sse.comments.written`
- `soklet.sse.comments.write.failures`
- `soklet.sse.comments.write.duration`
- `soklet.sse.comments.delivery.lag`
- `soklet.sse.comments.payload.size`
- `soklet.sse.comments.queue.depth`
- `soklet.sse.comments.dropped`
- `soklet.sse.broadcast.attempted` counts offers to open connection queues in Soklet 4.1 (enqueued plus dropped)
- `soklet.sse.broadcast.enqueued`
- `soklet.sse.broadcast.dropped` counts offers refused by a full queue in Soklet 4.1

Core supplies these counts. Soklet 4.0.0 could count a closed connection still
registered with its broadcaster as both attempted and dropped. After upgrading
to 4.1.0, those counters can fall even with the same traffic and queue capacity.

The throwable counter uses the same attributes as request duration: `http.request.method`,
`http.response.status_code`, and optional `error.type` containing the first relevant throwable's class
name. `SEMCONV` excludes expected Soklet `BadRequestException` failures for 4xx
responses from error classification; other observed failures still qualify. With `SEMCONV`, it also has `url.scheme=http` and `http.route` only for matched routes;
with `SOKLET`, it has `soklet.server.type` and `http.route` (including `_unmatched`).
An invocation with two observed throwables increments the counter by two. Throwable messages,
stack traces, and attributes from later throwables are not exported by this counter.

MCP metrics map all 24 [`McpMetricsEvent`](https://javadoc.soklet.com/com/soklet/McpMetricsEvent.html) variants to exactly
22 dedicated `soklet.mcp.*` instruments plus the existing shared transport-failure instrument:

| Instrument | Kind and unit | Exact attributes |
| --- | --- | --- |
| `soklet.mcp.server.starts` | Counter, `{start}` | None |
| `soklet.mcp.shutdowns` | Counter, `{shutdown}` | `soklet.mcp.shutdown.outcome` |
| `soklet.mcp.connections.accepted` | Counter, `{connection}` | None |
| `soklet.mcp.connections.rejected` | Counter, `{connection}` | None |
| `soklet.mcp.requests.accepted` | Counter, `{request}` | None |
| `soklet.mcp.requests.rejected` | Counter, `{request}` | None |
| `soklet.mcp.requests.active` | Up-down counter, `{request}` | None |
| `soklet.mcp.requests.completed` | Counter, `{request}` | `soklet.mcp.endpoint`, `rpc.method`, `soklet.mcp.request.outcome` |
| `soklet.mcp.request.duration` | Histogram, `s` | `soklet.mcp.endpoint`, `rpc.method`, `soklet.mcp.request.outcome` |
| `soklet.mcp.request.streams.active` | Up-down counter, `{stream}` | None |
| `soklet.mcp.request.stream.duration` | Histogram, `s` | `soklet.mcp.endpoint`, `rpc.method`, `soklet.mcp.stream.termination.reason` |
| `soklet.mcp.subscriptions.active` | Up-down counter, `{subscription}` | None |
| `soklet.mcp.subscription.duration` | Histogram, `s` | `soklet.mcp.endpoint`, `soklet.mcp.subscription.termination.reason` |
| `soklet.mcp.subscription.maintenance` | Counter, `{operation}` | `soklet.mcp.endpoint`, `soklet.mcp.subscription.maintenance.work`, `soklet.mcp.subscription.maintenance.outcome` |
| `soklet.mcp.cancelations.signaled` | Counter, `{cancelation}` | `soklet.mcp.endpoint`, `rpc.method` |
| `soklet.mcp.progress.emitted` | Counter, `{notification}` | `soklet.mcp.endpoint`, `rpc.method` |
| `soklet.mcp.keepalives.emitted` | Counter, `{comment}` | None |
| `soklet.mcp.protocol.errors` | Counter, `{error}` | `rpc.response.status_code` (decimal string) |
| `soklet.mcp.unknown.mirrored.headers` | Counter, `{header}` | `soklet.mcp.endpoint`, `rpc.method` |
| `soklet.mcp.handler.executions.active` | Up-down counter, `{handler}` | None |
| `soklet.mcp.handler.queue.depth` | Up-down counter, `{request}` | None |
| `soklet.mcp.handler.capacity.rejections` | Counter, `{request}` | None |
| `soklet.server.transport.failures` | Counter, `{failure}` | `soklet.server.type=mcp`, `soklet.failure.reason` |

The request-duration histogram advises these finite boundaries in seconds:
`0.001`, `0.002`, `0.005`, `0.01`, `0.025`, `0.05`, `0.1`, `0.2`, `0.4`, `0.8`,
`1.5`, `3`, `7`, `15`, `30`, `60`, `120`, and `300`. These boundaries apply across
supported MCP revisions and cover the default 60-second request timeout and
longer configured deadlines. Values above five minutes use the overflow bucket.
OpenTelemetry SDK views can override this boundary advice. Recheck dashboards
and alerts that assume the previous 15-second ceiling.
Request-stream and subscription duration histograms advise
`1`, `5`, `10`, `30`, `60`, `120`, `300`, `600`, `1800`, `3600`, `7200`, and `14400`
seconds. The OpenTelemetry SDK supplies the overflow bucket.

Enum-backed MCP values are emitted in lower-snake case. Framework-produced protocol-error codes are
exactly `-32700`, `-32600`, `-32601`, `-32602`, `-32603`, `-32020`, `-32021`, `-32022`,
`-31999`, and `-31998`. Framework-produced endpoint and method dimensions are the registered endpoint
path and recognized JSON-RPC method, with `<unrecognized>` as the bounded fallback. Directly constructed
`McpMetricsEvent` values are an application-controlled input and are not constrained to that live-runtime
vocabulary.

The fixed enum-backed vocabularies are:

- Shutdown outcome: `not_started`, `graceful_termination`, `forced_termination`,
  `unexpected_termination`, `residual_activity`, `termination_unknown`.
- Request outcome: `complete`, `input_required`, `rejected`, `application_error`, `protocol_error`,
  `internal_error`, `canceled`, `deadline_exceeded`, `client_disconnected`, `write_failed`.
- Request-stream and subscription termination reason: `completed`, `client_disconnected`, `request_canceled`,
  `session_expired`, `session_closed`, `deadline_exceeded`, `write_failed`, `backpressure`, `server_stopping`,
  `simulator_capture_item_limit_exceeded`, `simulator_capture_byte_limit_exceeded`,
  `subscription_authorization_denied`, `subscription_authorization_expired`,
  `subscription_authorization_check_failed`, `subscription_reconciliation_failed`, `internal_error`.
- Subscription-maintenance work: `authorization`, `catalog_projection`, `reconciliation`.
- Subscription-maintenance outcome: `succeeded`, `denied`, `timed_out`, `capacity_rejected`, `failed`,
  `coalesced`, `stale_result_discarded`.
- MCP transport-failure reason: `request_read_timeout`, `request_too_large`, `malformed_request`, `read_error`,
  `write_error`, `response_write_idle_timeout`, `response_ready_error`, `request_read_timeout_error`,
  `response_write_idle_timeout_error`, `accept_loop_error`, `connection_setup_error`, `task_error`,
  `timeout_task_error`, `selection_key_error`, `register_error`, `write_timeout`, `event_loop_terminated`,
  `unknown`.

`session_expired` and `session_closed` describe 2025 MCP session expiry and closure,
including verified DELETE retirement. They appear on the existing request-stream
and subscription duration instruments; there are no separate session-count or
session-lifetime instruments, and session IDs are not metric attributes.
Native HTTP stream termination counts use uppercase `StreamTerminationReason`
names under `soklet.http.response.stream.termination.reason`.

Common attributes:

- `soklet.server.type` (`http`, `sse`, `mcp`)
- `soklet.failure.reason`
- `error.type`
- `http.request.method`
- `url.scheme`
- `http.route`
- `http.response.status_code`
- `soklet.sse.termination.reason`
- `soklet.sse.drop.reason`
- `soklet.sse.comment.type`
- `soklet.sse.broadcast.payload.type`
- `soklet.mcp.endpoint`
- `rpc.method`
- `soklet.mcp.request.outcome`
- `soklet.mcp.stream.termination.reason`
- `soklet.mcp.subscription.termination.reason`
- `soklet.mcp.subscription.maintenance.work`
- `soklet.mcp.subscription.maintenance.outcome`
- `rpc.response.status_code` (decimal string)
- `soklet.mcp.shutdown.outcome`

Request decompression failures use `soklet.failure.reason=request_body_decompression_failed`.

## Cardinality Guidance

- `http.route` uses Soklet route declarations when available (for example `/widgets/{id}`).
- With `SEMCONV`, unmatched requests omit `http.route` (per OTel guidance).
- With `SOKLET`, unmatched requests are grouped under `_unmatched`.
- Request paths, remote addresses, and raw query values are intentionally not emitted as attributes by default.
- HTTP request duration and body-size metrics use the first relevant throwable's class name as `error.type`. `SEMCONV` omits expected Soklet `BadRequestException` failures for 4xx responses while preserving unexpected failures; `SOKLET` retains the first throwable for compatibility. With `SEMCONV`, a throwable-free 5xx response uses the decimal HTTP status. Under either naming strategy, failed response streams without a throwable use their lower-snake termination reason, such as `response_timeout` or `response_idle_timeout`, when no error type was already recorded. Routine client cancellation, disconnect, and server shutdown do not add an error type. These fallback values have bounded cardinality; deployments with many custom exception types should account for their cardinality in the OpenTelemetry backend.
- Framework-produced MCP metric dimensions are limited to registered endpoint paths, recognized methods or
  `<unrecognized>`, fixed lower-snake enum values, and the ten fixed protocol-error codes listed above.
- The unknown-mirrored-header counter records only endpoint and method. It never records a header name or value.
- MCP transport failures use only `soklet.server.type=mcp` and a fixed lower-snake failure reason. They do not
  add `error.type` or retain a throwable.
- For framework-produced MCP events, the integration adds no dedicated attributes for raw request data,
  payloads, request IDs, trace or parent IDs, trace-correlation tokens or key IDs, `tracestate`, baggage,
  header identity, or throwable material. Applications that submit manually constructed MCP events control the
  values placed in public dimensions such as endpoint and method; those values can contain sensitive text, so
  applications own both their confidentiality and their cardinality.

## Emitted Spans

Finite HTTP spans start when this observer receives `didStartRequestHandling`
and end when it receives `didFinishRequestHandling`. They exclude work in
`RequestInterceptor.wrapRequest` before dispatch reaches the start callback,
and work after the finish callback. A slow observer placed earlier in the
composed start callback is also outside that span. The request-duration metric
uses Soklet's supplied monotonic duration and can cover a different interval.

The core's public enum vocabularies may grow in 4.x. Unrecognized server types
use `soklet.server.type=unknown`; unrecognized shutdown dispositions use
`termination_unknown`. Unrecognized request outcomes and stream termination
reasons are recorded as errors while still completing spans and metrics.

[`OpenTelemetryLifecycleObserver`](https://otel.javadoc.soklet.com/com/soklet/otel/OpenTelemetryLifecycleObserver.html) creates `SERVER` spans for:

- Standard HTTP requests.
- Streaming HTTP responses, with the request span kept open until stream termination.
- Server-Sent Event connections.
- Admitted MCP requests and notifications, with one request span kept open through the exact client-visible
  terminal outcome, including request-stream and subscription lifetimes.

For HTTP and SSE, inbound W3C `traceparent` / `tracestate` headers parsed by
[`Request::getTraceContext`](<https://javadoc.soklet.com/com/soklet/Request.html#getTraceContext()>) are used as
the remote parent. Malformed or absent trace context produces a root span. Long-lived SSE spans may not appear
in some tracing backends until the stream ends. With both request and SSE-connection
span policies enabled, an accepted SSE handshake creates two SERVER spans. They share
the inbound parent when one exists; without valid inbound context they are separate
root traces. `recordRequestId(true)` permits attribute correlation, but does not link
the traces.

HTTP spans correlate by the original per-dispatch `Request` instance, never by its caller-configurable
ID. The simulator makes a dispatch copy so concurrent reuse of one input request is safe.
Request wrapping and interception may replace requests and change IDs without merging concurrent
spans or leaking them. The original request supplies parent trace context and HTTP method; the resolved
resource method supplies the route. A streaming span ends after both handling completion and stream
termination have been observed, including when the transport finishes first.
Delegating observers and collectors must forward `willWriteResponseStream`
and the corresponding terminal callbacks; omitting preparation ends accounting
at handling handoff instead of keeping the admitted stream open. If the HTTP transport replaces
a stream with a finite response before committing its head, the span ends at handling completion with the
actual replacement status. A later termination callback does not create a second span. HTTP 5xx responses without
a throwable use the decimal status (for example, `503`) as `error.type`; throwable-free stream failures
use the fixed lower-snake termination reason. Superseding a span or closing the observer does not label
ordinary HTTP work as a stopped stream.

MCP request spans use only the validated
[`McpRequestContext::getTraceContext`](<https://javadoc.soklet.com/com/soklet/McpRequestContext.html#getTraceContext()>)
value as their remote parent. The trace ID, parent ID, flags, and `tracestate` are preserved. Missing or invalid
MCP metadata produces a root span; the observer never falls back to the physical HTTP request's trace context,
the current OpenTelemetry `Context`, a link, or baggage.

### Application span scopes

Register the same observer as a lifecycle observer and as the source of your request interceptor:

```java
OpenTelemetryLifecycleObserver tracing = OpenTelemetryLifecycleObserver.fromOpenTelemetry(openTelemetry);
SokletConfig config = SokletConfig.withHttpServer(HttpServer.fromPort(8080))
    .lifecycleObservers(List.of(tracing))
    .requestInterceptor(tracing.requestInterceptor())
    .build();
```

If you already have an interceptor, pass it to `tracing.requestInterceptor(existingInterceptor)`.
During its synchronous `interceptRequest` callback and the resource method, `Span.current()` returns
the HTTP request or SSE handshake span. Application, JDBC, and outbound HTTP spans created there
can inherit it as their parent. Request replacement preserves the original dispatch's span.

An MCP handler can use `try (var scope = tracing.openMcpRequestScope(context)) { ... }` with its
admitted `McpRequestContext`. Close the scope on the thread that opened it. Both integrations
close the tracing scope on exit. If the tracing provider throws a runtime exception while opening or closing
the scope, the handler still runs once and keeps its own result or exception.
For asynchronous work or an HTTP streaming producer, capture
`Context.current()` during the handler and use the captured context's `wrap` or `makeCurrent`
around the work on its execution thread.

### MCP request spans

`SpanPolicy.recordMcpRequestSpans()` defaults to `true` when an application installs the observer. One span
starts at admitted semantic handling and ends at the supplied client-visible terminal duration. Preadmission
failures do not create a span, and no separate MCP session, request-stream, or subscription span is emitted.

Built-in request contexts supply [`getStartedAt()`](<https://javadoc.soklet.com/com/soklet/McpRequestContext.html#getStartedAt()>)
from before the start observers run. The span uses that origin plus the semantic terminal duration, keeping
slow start observers inside the measured interval and asynchronous finish-delivery delay outside it.
Custom or manually created contexts whose default accessor returns empty retain the callback-time start fallback.

The default span name is `MCP <method>`. The built-in name and `rpc.method` use exactly these live bounded
methods: `initialize`, `notifications/initialized`, `ping`, `resources/subscribe`, `resources/unsubscribe`,
`server/discover`, `tools/list`, `tools/call`, `prompts/list`, `prompts/get`, `resources/list`,
`resources/templates/list`, `resources/read`, `completion/complete`, `subscriptions/listen`, `notifications/cancelled`,
`tasks/get`, `tasks/update`, `tasks/cancel`, `skills/list`, and `skills/get`. Every other value, including an admitted
unsupported notification, becomes `<unrecognized>`. The raw method is never copied to `rpc.method_original`. A custom `SpanNamingStrategy` receives
the full [`McpRequestContext`](https://javadoc.soklet.com/com/soklet/McpRequestContext.html), so the application owns the custom name's confidentiality and cardinality.

Every MCP span begins with this exact attribute projection:

| Attribute | Value |
| --- | --- |
| `soklet.server.type` | `mcp` |
| `rpc.system.name` | `jsonrpc` |
| `rpc.method` | Bounded method or `<unrecognized>` |
| `soklet.mcp.endpoint` | Registered endpoint path |

Terminal projection always adds the lower-snake `soklet.mcp.request.outcome`. A non-null JSON-RPC error adds
its decimal code as both string-valued `rpc.response.status_code` and `error.type`, and sets status `ERROR`.
Without an error object, `rejected`, `application_error`, `protocol_error`, `internal_error`,
`deadline_exceeded`, and `write_failed` set `ERROR` with that outcome as `error.type`; `complete`,
`input_required`, `canceled`, and `client_disconnected` leave status `UNSET` and omit `error.type`. MCP spans
never set status `OK` or a status description.

MCP span events are empty. JSON-RPC error message/data and lifecycle throwables are not exported. The raw
validated trace identity exists only as OpenTelemetry parent/span identity, never as an attribute or event;
`tracestate` and baggage are not copied to attributes. The existing `recordClientAddress` and `recordRequestId`
policy opt-ins, both default `false`, may add only `client.address` and Soklet's server-generated
`soklet.request.id` from the underlying request. They never emit the MCP JSON-RPC request ID. Applications that
produce custom JSON-RPC error codes own the cardinality and confidentiality of the resulting
`rpc.response.status_code` and `error.type` values.

Trace IDs belong in spans and logs, not metric labels. If you need metrics-to-trace drill-down, use OpenTelemetry exemplars in your metrics pipeline rather than adding trace IDs as attributes.

## Server-Type Attribute Migration in 2.0.0

Custom `MetricsCollector` overrides must use `@NonNull Integer` for the
`attempted`, `enqueued`, and `dropped` parameters of `didBroadcastSseEvent`
and `didBroadcastSseComment`. Recompile integrations against the matching
core and OTel artifacts; the exported metric names, values, and attributes
are unchanged by this signature correction.

Metrics and spans use the same `soklet.server.type` vocabulary: `http` for HTTP
(including streaming responses), `sse` for SSE, and `mcp` for MCP. Update HTTP metric
filters, dashboards, and alerts from `standard_http` to `http`, and SSE span filters
from `server_sent_event` to `sse`. HTTP spans retain `http`; SSE metrics retain `sse`,
and MCP retains `mcp` across both signals.

Soklet 4.0.0 also renames the Java enum constant `ServerType.STANDARD_HTTP` to
`ServerType.HTTP` without an alias. Update Java references and recompile;
the explicit OpenTelemetry value for HTTP remains lowercase `http`.

The HTTP metric-label change affects the Soklet connection, request-acceptance,
request-read-failure, and transport-failure counters under both naming strategies,
including `SEMCONV`. Request-handling and response-write metrics (including
`soklet.server.request.throwables`) carry `soklet.server.type` only under `SOKLET`.
Standard HTTP instrument names, semantic-convention attributes, and `url.scheme=http`
are unchanged; this migration adds no attributes to metrics that omit them.

The MCP protocol-error counter now uses decimal-string `rpc.response.status_code`,
matching MCP spans, in place of long-valued `rpc.jsonrpc.error_code`. Update metric
queries and attribute-type expectations when upgrading to 2.0.0.

## MCP telemetry integration

MCP metrics use
`OpenTelemetryMetricsCollector.didRecordMcpMetricsEvent(McpMetricsEvent)`.
`OpenTelemetryLifecycleObserver` projects admitted MCP request start and finish
callbacks into the request spans described above. There are no separate MCP
session instruments, session events, or request-stream spans.

`SpanPolicy.recordMcpRequestSpans()` controls request-span recording.
`SpanNamingStrategy.mcpRequestSpanName(McpRequestContext)` provides the custom
naming hook and has a default implementation, so custom strategies do not need
to implement it.

## Notes

- The collector is thread-safe and designed for callback hot paths (no I/O or blocking operations in callback methods).
- [`MetricNamingStrategy.SEMCONV`](https://otel.javadoc.soklet.com/com/soklet/otel/OpenTelemetryMetricsCollector.MetricNamingStrategy.html)
  is the default for HTTP metric names.
- Dedicated `soklet.mcp.*` names and the MCP use of the shared transport-failure instrument are identical under
  `SEMCONV` and `SOKLET`; the naming strategy changes HTTP names only.
- With `SEMCONV`, `http.server.request.body.size` records the encoded payload size required by the OpenTelemetry HTTP semantic conventions, so a transparently decompressed gzip request reports its compressed size. With `SOKLET`, `soklet.server.request.body.size` records the handler-visible body size instead.
- If Soklet rejects an oversized request before its complete encoded payload size is known, the `SEMCONV` body-size sample is omitted instead of recording an inaccurate zero.
- With adapter 2.1.0, `http.server.response.body.size` records zero bytes for HEAD on Soklet 4.0 and 4.1. For other methods it includes dynamic compression on the built-in 4.1 HTTP transport and uses the finalized marshaled body length when encoding feedback is unavailable.
- [`snapshot()`](<https://javadoc.soklet.com/com/soklet/MetricsCollector.html#snapshot()>) / [`snapshotText(SnapshotTextOptions)`](<https://javadoc.soklet.com/com/soklet/MetricsCollector.html#snapshotText(com.soklet.MetricsCollector.SnapshotTextOptions)>) from
  [`MetricsCollector`](https://javadoc.soklet.com/com/soklet/MetricsCollector.html)
  are not implemented here; use your OpenTelemetry backend/exporter to query metrics.
- The integration emits observations directly into the configured OpenTelemetry SDK. It does not promise core
  snapshot/reset/filter semantics, configured zero-series export, or atomic publication across the multiple
  instruments updated by one terminal MCP event.
- MCP span state is identity-keyed and supports cross-thread finish. Observer close drains active spans without
  fabricating an outcome or status, and telemetry failures are contained. Duplicate direct starts for the same
  context are outside the core lifecycle contract: the observer defensively ends the superseded span and retains
  the newest, but does not promise exact-once behavior for malformed callback sequences.
- MCP span export, sampling, backend retention, flushing, and cross-signal atomicity remain OpenTelemetry SDK and
  operator concerns. This integration does not yet emit a structured log carrier or raw trace-correlation token.
- Cardinality retention and eviction are controlled by OpenTelemetry SDK views, readers, and exporters. The
  core default collector's per-family retention caps do not apply here, particularly when applications submit
  manually constructed MCP events with their own endpoint, method, or protocol-code vocabulary.
- Soklet request-validation exceptions that produce a 4xx HTTP response leave server span status unset;
  unexpected server failures continue to record exception events and ERROR status.
  With Soklet 4.1, an unexpected value-converter failure returns HTTP 500 and is recorded this way; the exception
  event's stack trace includes cause messages, which can contain the submitted value. Catch expected parser
  exceptions in the converter and return `ValueConversionResult.invalid(...)` instead.
- HTTP request/response-write and SSE event/comment write/delivery-lag histograms advise second-based
  boundaries `[0.005, 0.01, 0.025, 0.05, 0.075, 0.1, 0.25, 0.5, 0.75, 1, 2.5, 5, 7.5, 10]`.
  This applies under both naming strategies; SDK Views can override the advice.
- `soklet.sse.stream.duration` advises long-lived bucket boundaries
  (1s, 10s, 60s, 5m, 30m, 1h, 4h, 24h) instead of OpenTelemetry's request-oriented defaults.
  Its bucket layout changed in 1.3.0 - recheck any dashboards or alerts that referenced its previous defaults.
- The MCP request, request-stream, and subscription histogram boundaries are listed in the MCP table
  section above. There is no MCP session-duration instrument.

For Soklet documentation and lifecycle semantics, see [https://www.soklet.com](https://www.soklet.com).

### Streaming HTTP metrics

Under both naming strategies, active HTTP requests remain counted through transport termination. The existing request-duration and response-body-size histograms use the terminal callback's full monotonic duration and observed payload bytes. Response-write duration remains the handoff duration. `soklet.http.response.stream.terminations` adds bounded method, configured route, status-class and uppercase reason dimensions. Finite replacements and suppressed bodies keep finite accounting; duplicate terminal callbacks are ignored. Delegating collectors must forward `willWriteResponseStream` as well as terminal notifications. Final MCP semantic metrics can arrive after Soklet shutdown and application cleanup; closing exporters in cleanup is not a semantic-metrics flush barrier.
