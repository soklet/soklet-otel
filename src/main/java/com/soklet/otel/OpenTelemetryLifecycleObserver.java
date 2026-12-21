/*
 * Copyright 2022-2026 Revetware LLC.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.soklet.otel;

import com.soklet.LifecycleObserver;
import com.soklet.MarshaledResponse;
import com.soklet.McpJsonRpcError;
import com.soklet.McpRequestContext;
import com.soklet.McpRequestOutcome;
import com.soklet.Request;
import com.soklet.RequestInterceptor;
import com.soklet.ResourceMethod;
import com.soklet.ServerType;
import com.soklet.SseComment;
import com.soklet.SseConnection;
import com.soklet.SseEvent;
import com.soklet.StreamTermination;
import com.soklet.StreamTerminationReason;
import com.soklet.StreamingResponseHandle;
import com.soklet.TraceContext;
import com.soklet.TraceStateEntry;
import com.soklet.exception.BadRequestException;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.TraceStateBuilder;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.TracerBuilder;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import javax.annotation.concurrent.NotThreadSafe;
import javax.annotation.concurrent.ThreadSafe;
import java.net.InetSocketAddress;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Set;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

/**
 * OpenTelemetry-backed {@link LifecycleObserver} that emits server spans for Soklet lifecycle events.
 * <p>
 * This type complements {@link OpenTelemetryMetricsCollector}: metrics remain low-cardinality aggregate telemetry,
 * while this observer emits per-request and per-stream spans.
 * <p>
 * Register {@link #requestInterceptor()} alongside this observer to make its HTTP or SSE handshake
 * span current during synchronous resource handling. MCP handlers can use
 * {@link #openMcpRequestScope(McpRequestContext)} with try-with-resources.
 * <p>
 * The {@code soklet.server.type} attribute uses {@code http}, {@code sse}, or {@code mcp},
 * matching the metrics vocabulary wherever that attribute is emitted.
 * <p>
 * This observer inherits the no-op log callback. It neither
 * prints events to stderr nor exports OpenTelemetry logs. Register an
 * application logging observer alongside it, or include
 * {@link LifecycleObserver#defaultInstance()} for default stderr logging.
 *
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
@ThreadSafe
public final class OpenTelemetryLifecycleObserver implements LifecycleObserver, AutoCloseable {
	private static final int MAX_COLLECTED_MARKERS_PER_CALLBACK = 16;
	@NonNull
	private static final String DEFAULT_INSTRUMENTATION_NAME;
	@NonNull
	private static final String URL_SCHEME_HTTP;
	@NonNull
	private static final String RPC_SYSTEM_JSON_RPC;
	@NonNull
	private static final AttributeKey<String> SERVER_TYPE_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> HTTP_METHOD_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> HTTP_ROUTE_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> URL_SCHEME_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<Long> HTTP_STATUS_CODE_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> ERROR_TYPE_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> CLIENT_ADDRESS_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> REQUEST_ID_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> STREAM_TERMINATION_REASON_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> RPC_SYSTEM_NAME_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> RPC_METHOD_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> MCP_ENDPOINT_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> MCP_REQUEST_OUTCOME_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> RPC_RESPONSE_STATUS_CODE_ATTRIBUTE_KEY;
	private static final AttributeKey<Boolean> SSE_CLIENT_CONTEXT_PRESENT_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> SSE_PAYLOAD_TYPE_ATTRIBUTE_KEY;
	@NonNull
	private static final AttributeKey<String> SSE_EVENT_TYPE_ATTRIBUTE_KEY;

	static {
		DEFAULT_INSTRUMENTATION_NAME = "com.soklet.otel";
		URL_SCHEME_HTTP = "http";
		RPC_SYSTEM_JSON_RPC = "jsonrpc";

		SERVER_TYPE_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.server.type");
		HTTP_METHOD_ATTRIBUTE_KEY = AttributeKey.stringKey("http.request.method");
		HTTP_ROUTE_ATTRIBUTE_KEY = AttributeKey.stringKey("http.route");
		URL_SCHEME_ATTRIBUTE_KEY = AttributeKey.stringKey("url.scheme");
		HTTP_STATUS_CODE_ATTRIBUTE_KEY = AttributeKey.longKey("http.response.status_code");
		ERROR_TYPE_ATTRIBUTE_KEY = AttributeKey.stringKey("error.type");
		CLIENT_ADDRESS_ATTRIBUTE_KEY = AttributeKey.stringKey("client.address");
		REQUEST_ID_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.request.id");
		STREAM_TERMINATION_REASON_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.stream.termination.reason");
		RPC_SYSTEM_NAME_ATTRIBUTE_KEY = AttributeKey.stringKey("rpc.system.name");
		RPC_METHOD_ATTRIBUTE_KEY = AttributeKey.stringKey("rpc.method");
		MCP_ENDPOINT_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.mcp.endpoint");
		MCP_REQUEST_OUTCOME_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.mcp.request.outcome");
		RPC_RESPONSE_STATUS_CODE_ATTRIBUTE_KEY = AttributeKey.stringKey("rpc.response.status_code");
		SSE_CLIENT_CONTEXT_PRESENT_ATTRIBUTE_KEY = AttributeKey.booleanKey("soklet.sse.client_context.present");
		SSE_PAYLOAD_TYPE_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.sse.payload.type");
		SSE_EVENT_TYPE_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.sse.event.type");
	}

	@NonNull
	private final Tracer tracer;
	@NonNull
	private final SpanNamingStrategy spanNamingStrategy;
	@NonNull
	private final SpanPolicy spanPolicy;
	@NonNull
	private final ConcurrentMap<IdentityKey<Request>, SpanState> httpRequestSpans;
	// No strong request/span retention: a rejected stream callback can arrive
	// after its finite response finish, or be omitted when observer capacity is full.
	private final Set<CompletedStreamRequest> completedFiniteStreamRequests = ConcurrentHashMap.newKeySet();
	// Absent when stream tracing is disabled. Drop the entire backlog on close.
	private volatile @Nullable ReferenceQueue<Request> completedFiniteStreamRequestQueue;
	@NonNull
	private final ConcurrentMap<IdentityKey<McpRequestContext>, McpSpanState> mcpRequestSpans;
	@NonNull
	private final ConcurrentMap<IdentityKey<SseConnection>, SpanState> sseConnectionSpans;
	@Nullable
	private final Runnable beforeMcpSpanPublication;
	@Nullable
	private final Runnable beforeSpanPublication;
	@NonNull
	private final AtomicBoolean closed;

	@NonNull
	public static Builder builder() {
		return new Builder();
	}

	@NonNull
	public static Builder withOpenTelemetry(@NonNull OpenTelemetry openTelemetry) {
		requireNonNull(openTelemetry);
		return builder().openTelemetry(openTelemetry);
	}

	@NonNull
	public static Builder withTracer(@NonNull Tracer tracer) {
		requireNonNull(tracer);
		return builder().tracer(tracer);
	}

	@NonNull
	public static OpenTelemetryLifecycleObserver fromOpenTelemetry(@NonNull OpenTelemetry openTelemetry) {
		return withOpenTelemetry(openTelemetry).build();
	}

	@NonNull
	public static OpenTelemetryLifecycleObserver fromTracer(@NonNull Tracer tracer) {
		return withTracer(tracer).build();
	}

	private OpenTelemetryLifecycleObserver(@NonNull Builder builder) {
		requireNonNull(builder);

		this.tracer = requireNonNull(builder.resolveTracer());
		this.spanNamingStrategy = requireNonNull(builder.spanNamingStrategy);
		this.spanPolicy = requireNonNull(builder.spanPolicy);
		if (this.spanPolicy.recordHttpRequestSpans() && this.spanPolicy.recordStreamingResponseSpans())
			this.completedFiniteStreamRequestQueue = new ReferenceQueue<>();
		this.httpRequestSpans = new ConcurrentHashMap<>();
		this.mcpRequestSpans = new ConcurrentHashMap<>();
		this.sseConnectionSpans = new ConcurrentHashMap<>();
		this.beforeMcpSpanPublication = builder.beforeMcpSpanPublication;
		this.beforeSpanPublication = builder.beforeSpanPublication;
		this.closed = new AtomicBoolean(false);
	}

	@NonNull
	public Integer getActiveSpanCount() {
		return this.httpRequestSpans.size()
				+ this.mcpRequestSpans.size()
				+ this.sseConnectionSpans.size();
	}

	/**
	 * Returns an interceptor that makes the active HTTP or SSE handshake span current during
	 * synchronous request interception and response generation. Install this same observer in the
	 * lifecycle observer list. Streaming producers and asynchronous work need explicit context propagation.
	 *
	 * @return the tracing request interceptor
	 * @since 2.1.0
	 */
	@NonNull
	public RequestInterceptor requestInterceptor() {
		return requestInterceptor(RequestInterceptor.defaultInstance());
	}

	/**
	 * Decorates an application's interceptor with the same scope as {@link #requestInterceptor()}.
	 * Routing uses the request supplied by the delegate. Its {@code interceptRequest} callback and
	 * resource method see the span associated with the original dispatch, even if the delegate
	 * substitutes a different request or ID. The adapter closes the scope on return or failure.
	 * If the tracer throws a runtime exception opening or closing the scope, application processing continues.
	 *
	 * @param delegate the application's request interceptor
	 * @return the tracing request interceptor
	 * @since 2.1.0
	 */
	@NonNull
	public RequestInterceptor requestInterceptor(@NonNull RequestInterceptor delegate) {
		requireNonNull(delegate);
		return new RequestInterceptor() {
			// The span is created after wrapRequest selects the effective request. Carry the original
			// identity only across its synchronous dispatch, including nested requests on the same thread.
			private final ThreadLocal<Request> originalRequest = new ThreadLocal<>();

			@Override
			public void wrapRequest(@NonNull ServerType serverType, @NonNull Request request,
					@NonNull Consumer<@NonNull Request> processor) {
				delegate.wrapRequest(serverType, request, effectiveRequest -> {
					Request previous = this.originalRequest.get();
					this.originalRequest.set(request);
					try {
						processor.accept(effectiveRequest);
					} finally {
						if (previous == null) this.originalRequest.remove();
						else this.originalRequest.set(previous);
					}
				});
			}

			@Override
			public void interceptRequest(@NonNull ServerType serverType, @NonNull Request request,
					@Nullable ResourceMethod resourceMethod,
					@NonNull Function<@NonNull Request, @NonNull MarshaledResponse> responseGenerator,
					@NonNull Consumer<@NonNull MarshaledResponse> responseWriter) {
				Request original = this.originalRequest.get();
				SpanState state = httpRequestSpans.get(new IdentityKey<>(original == null ? request : original));
				try (Scope ignored = openRequestScope(state == null ? null : state.span())) {
					delegate.interceptRequest(serverType, request, resourceMethod, responseGenerator, responseWriter);
				}
			}
		};
	}

	/**
	 * Makes the admitted MCP request's server span current on the calling thread. Use the request's
	 * original context and close the returned scope on the same thread, preferably with
	 * try-with-resources. With no active span, the returned scope preserves the caller's context.
	 * The adapter isolates runtime exceptions from the tracer when opening or closing the scope.
	 *
	 * @param context the admitted MCP request context supplied to application code
	 * @return a scope to close after synchronous application work
	 * @since 2.1.0
	 */
	@NonNull
	public Scope openMcpRequestScope(@NonNull McpRequestContext context) {
		McpSpanState state = this.mcpRequestSpans.get(new IdentityKey<>(requireNonNull(context)));
		return openRequestScope(state == null ? null : state.span());
	}

	@NonNull
	private Scope openRequestScope(@Nullable Span span) {
		if (span == null)
			return Scope.noop();
		try {
			Scope scope = requireNonNull(span.makeCurrent());
			return () -> safelyRun(scope::close);
		} catch (RuntimeException unavailable) {
			return Scope.noop();
		}
	}

	@Override
	public void close() {
		if (!this.closed.compareAndSet(false, true))
			return;

		drain(this.httpRequestSpans, false);
		this.completedFiniteStreamRequestQueue = null;
		this.completedFiniteStreamRequests.clear();
		drainMcpRequestSpans();
		drain(this.sseConnectionSpans, true);
	}

	@Override
	public void didStartRequestHandling(@NonNull ServerType serverType,
																			@NonNull Request request,
																			@Nullable ResourceMethod resourceMethod) {
		requireNonNull(serverType);
		requireNonNull(request);

		if (this.closed.get() || !this.spanPolicy.recordHttpRequestSpans())
			return;

		safelyRun(() -> {
			Instant startedAt = Instant.now();
			Span span = this.tracer.spanBuilder(this.spanNamingStrategy.httpRequestSpanName(request, resourceMethod))
					.setSpanKind(SpanKind.SERVER)
					.setParent(parentContextFor(request))
					.setStartTimestamp(startedAt)
					.setAttribute(SERVER_TYPE_ATTRIBUTE_KEY, ServerTypeAttribute.valueFor(serverType))
					.setAttribute(HTTP_METHOD_ATTRIBUTE_KEY, request.getHttpMethod().name())
					.setAttribute(URL_SCHEME_ATTRIBUTE_KEY, URL_SCHEME_HTTP)
					.startSpan();

			try {
				setRouteAttribute(span, resourceMethod);
				setOptionalRequestAttributes(span, request);

				if (this.closed.get()) {
					endSpanSafely(span);
					return;
				}

				SpanState spanState = new SpanState(span, startedAt);
				storeReplacing(this.httpRequestSpans, new IdentityKey<>(request), spanState);
			} catch (RuntimeException e) {
				endSpanSafely(span);
				throw e;
			}
		});
	}

	@Override
	public void willWriteResponseStream(@NonNull StreamingResponseHandle streamingResponseHandle) {
		requireNonNull(streamingResponseHandle);
		if (this.completedFiniteStreamRequestQueue == null || streamingResponseHandle.getServerType() != ServerType.HTTP) return;
		SpanState state = this.httpRequestSpans.get(new IdentityKey<>(streamingResponseHandle.getRequest()));
		if (state != null) {
			synchronized (state) {
				if (!state.httpHandlingFinished && state.httpStreamHandle == null)
					state.httpStreamHandle = streamingResponseHandle;
			}
		}
	}

	@Override
	public void didFinishRequestHandling(@NonNull ServerType serverType,
																			 @NonNull Request request,
																			 @Nullable ResourceMethod resourceMethod,
																			 @NonNull MarshaledResponse marshaledResponse,
																			 @NonNull Duration duration,
																			 @NonNull List<@NonNull Throwable> throwables) {
		requireNonNull(serverType);
		requireNonNull(request);
		requireNonNull(marshaledResponse);
		requireNonNull(duration);
		requireNonNull(throwables);

		if (this.closed.get() || !this.spanPolicy.recordHttpRequestSpans())
			return;

		Instant finishedAt = Instant.now();
		IdentityKey<Request> key = new IdentityKey<>(request);
		SpanState spanState = this.httpRequestSpans.get(key);

		if (spanState == null)
			return;

		safelyRun(() -> {
			synchronized (spanState) {
				if (spanState.httpHandlingFinished)
					return;
				spanState.httpHandlingFinished = true;
				boolean keepOpen = marshaledResponse.isStreaming() && spanState.httpStreamHandle != null
						&& this.spanPolicy.recordStreamingResponseSpans();
				if (!keepOpen)
					recordFiniteStreamCompletion(request);
				try {
					applyHttpFinish(spanState.span(), resourceMethod, marshaledResponse, throwables);
				} finally {
					if (keepOpen && spanState.pendingHttpStreamTermination != null) {
						finishHttpStream(key, spanState, spanState.pendingHttpStreamTermination,
								requireNonNull(spanState.httpStreamFinishedAt));
					} else if (!keepOpen && this.httpRequestSpans.remove(key, spanState)) {
						endSpanSafely(spanState.span(), finishedAt);
					}
				}
			}
		});
	}

	@Override
	public void didStartMcpRequestHandling(@NonNull McpRequestContext context) {
		requireNonNull(context);

		if (this.closed.get() || !this.spanPolicy.recordMcpRequestSpans())
			return;

		safelyRun(() -> {
			Instant startedAt = context.getStartedAt().orElseGet(Instant::now);
			Span span = this.tracer.spanBuilder(this.spanNamingStrategy.mcpRequestSpanName(context))
					.setSpanKind(SpanKind.SERVER)
					.setParent(parentContextFor(context.getTraceContext().orElse(null)))
					.setStartTimestamp(startedAt)
					.setAttribute(SERVER_TYPE_ATTRIBUTE_KEY, ServerTypeAttribute.MCP)
					.setAttribute(RPC_SYSTEM_NAME_ATTRIBUTE_KEY, RPC_SYSTEM_JSON_RPC)
					.setAttribute(RPC_METHOD_ATTRIBUTE_KEY,
							DefaultSpanNamingStrategy.boundedMcpJsonRpcMethod(
									context.getJsonRpcMethod()))
					.setAttribute(MCP_ENDPOINT_ATTRIBUTE_KEY, context.getEndpoint().getPath())
					.startSpan();

			try {
				if (this.spanPolicy.recordClientAddress() || this.spanPolicy.recordRequestId())
					setOptionalRequestAttributes(span, context.getRequest());

				if (this.closed.get()) {
					endSpanSafely(span);
					return;
				}

				storeReplacingMcpRequestSpan(new IdentityKey<>(context),
						new McpSpanState(span, startedAt));
			} catch (RuntimeException e) {
				endSpanSafely(span);
				throw e;
			}
		});
	}

	@Override
	public void didFinishMcpRequestHandling(@NonNull McpRequestContext context,
			@NonNull McpRequestOutcome outcome,
			@Nullable McpJsonRpcError error,
			@NonNull Duration duration,
			@NonNull List<@NonNull Throwable> throwables) {
		requireNonNull(context);
		requireNonNull(outcome);
		requireNonNull(duration);
		requireNonNull(throwables);

		if (this.closed.get() || !this.spanPolicy.recordMcpRequestSpans())
			return;

		safelyRun(() -> {
			McpSpanState spanState = this.mcpRequestSpans.remove(
					new IdentityKey<>(context));

			if (spanState == null)
				return;

			try {
				applyMcpFinish(spanState.span(), outcome, error);
			} finally {
				endSpanSafely(spanState.span(), spanState.startedAt(), duration);
			}
		});
	}

	@Override
	public void didTerminateResponseStream(@NonNull StreamingResponseHandle streamingResponseHandle,
																				 @NonNull StreamTermination streamTermination) {
		requireNonNull(streamingResponseHandle);
		requireNonNull(streamTermination);

		if (this.closed.get() || !this.spanPolicy.recordHttpRequestSpans() || !this.spanPolicy.recordStreamingResponseSpans())
			return;

		safelyRun(() -> {
			IdentityKey<Request> key = new IdentityKey<>(streamingResponseHandle.getRequest());
			SpanState spanState = this.httpRequestSpans.get(key);
			Instant finishedAt;
			try {
				finishedAt = streamingResponseHandle.getEstablishedAt().plus(streamTermination.getDuration());
			} catch (DateTimeException | ArithmeticException e) {
				// Custom termination durations must not prevent span/state cleanup.
				finishedAt = Instant.now();
			}
			if (spanState == null) {
				if (!recordFiniteStreamCompletion(streamingResponseHandle.getRequest())) return;
				SpanState backfilled = backfilledStreamingSpan(streamingResponseHandle);
				try {
					applyHttpFinish(backfilled.span(), streamingResponseHandle.getResourceMethod().orElse(null),
							streamingResponseHandle.getMarshaledResponse(), List.of());
					applyStreamTermination(backfilled.span(), streamTermination);
				} finally {
					endSpanSafely(backfilled.span(), finishedAt);
				}
				return;
			}
			synchronized (spanState) {
				if (spanState.httpStreamHandle != streamingResponseHandle
						|| spanState.pendingHttpStreamTermination != null)
					return;
				// Transport completion can precede the synchronous handling-finish callback.
				// Preserve both observations; do not end before HTTP status/throwables arrive.
				spanState.pendingHttpStreamTermination = streamTermination;
				spanState.httpStreamFinishedAt = finishedAt;
				if (spanState.httpHandlingFinished)
					finishHttpStream(key, spanState, streamTermination, finishedAt);
			}
		});
	}

	private void finishHttpStream(@NonNull IdentityKey<Request> key, @NonNull SpanState state,
			@NonNull StreamTermination termination, @NonNull Instant finishedAt) {
		recordFiniteStreamCompletion(requireNonNull(state.httpStreamHandle).getRequest());
		if (!this.httpRequestSpans.remove(key, state))
			return;
		try {
			applyStreamTermination(state.span(), termination);
		} finally {
			endSpanSafely(state.span(), finishedAt);
		}
	}

	@Override
	public void didEstablishSseConnection(@NonNull SseConnection sseConnection) {
		requireNonNull(sseConnection);

		if (this.closed.get() || !this.spanPolicy.recordSseConnectionSpans())
			return;

		safelyRun(() -> {
			Span span = this.tracer.spanBuilder(this.spanNamingStrategy.sseConnectionSpanName(sseConnection))
					.setSpanKind(SpanKind.SERVER)
					.setParent(parentContextFor(sseConnection.getRequest()))
					.setStartTimestamp(sseConnection.getEstablishedAt())
					.setAttribute(SERVER_TYPE_ATTRIBUTE_KEY, ServerTypeAttribute.SSE)
					.setAttribute(HTTP_METHOD_ATTRIBUTE_KEY, sseConnection.getRequest().getHttpMethod().name())
					.setAttribute(URL_SCHEME_ATTRIBUTE_KEY, URL_SCHEME_HTTP)
					.setAttribute(HTTP_ROUTE_ATTRIBUTE_KEY, sseConnection.getResourceMethod().getResourcePathDeclaration().getPath())
					.setAttribute(SSE_CLIENT_CONTEXT_PRESENT_ATTRIBUTE_KEY, sseConnection.getClientContext().isPresent())
					.startSpan();

			try {
				setOptionalRequestAttributes(span, sseConnection.getRequest());

				if (this.closed.get()) {
					endSpanSafely(span);
					return;
				}

				storeReplacing(this.sseConnectionSpans, new IdentityKey<>(sseConnection),
						new SpanState(span, sseConnection.getEstablishedAt()));
			} catch (RuntimeException e) {
				endSpanSafely(span);
				throw e;
			}
		});
	}

	@Override
	public void didWriteSseEvent(@NonNull SseConnection sseConnection,
															 @NonNull SseEvent sseEvent,
															 @NonNull Duration writeDuration) {
		requireNonNull(sseConnection);
		requireNonNull(sseEvent);
		requireNonNull(writeDuration);

		if (this.closed.get() || !this.spanPolicy.recordSseWriteEvents())
			return;

		safelyRun(() -> {
			SpanState spanState = this.sseConnectionSpans.get(new IdentityKey<>(sseConnection));

			if (spanState != null)
				spanState.span().addEvent("sse.event.written", Attributes.of(
						SSE_PAYLOAD_TYPE_ATTRIBUTE_KEY, "event",
						SSE_EVENT_TYPE_ATTRIBUTE_KEY, sseEvent.getEvent().orElse("message")));
		});
	}

	@Override
	public void didFailToWriteSseEvent(@NonNull SseConnection sseConnection,
																		 @NonNull SseEvent sseEvent,
																		 @NonNull Duration writeDuration,
																		 @NonNull Throwable throwable) {
		requireNonNull(sseConnection);
		requireNonNull(sseEvent);
		requireNonNull(writeDuration);
		requireNonNull(throwable);

		if (this.closed.get())
			return;

		safelyRun(() -> {
			SpanState spanState = this.sseConnectionSpans.get(new IdentityKey<>(sseConnection));

			if (spanState != null) {
				synchronized (spanState) {
					// A socket write failure may be a routine client disconnect. The
					// terminal reason decides whether it is a server error.
					if (spanState.pendingSseWriteFailure == null)
						spanState.pendingSseWriteFailure = throwable;
				}
			}
		});
	}

	@Override
	public void didWriteSseComment(@NonNull SseConnection sseConnection,
																 @NonNull SseComment sseComment,
																 @NonNull Duration writeDuration) {
		requireNonNull(sseConnection);
		requireNonNull(sseComment);
		requireNonNull(writeDuration);

		if (this.closed.get() || !this.spanPolicy.recordSseWriteEvents())
			return;

		safelyRun(() -> {
			SpanState spanState = this.sseConnectionSpans.get(new IdentityKey<>(sseConnection));

			if (spanState != null)
				spanState.span().addEvent("sse.comment.written", Attributes.of(
						SSE_PAYLOAD_TYPE_ATTRIBUTE_KEY, "comment",
						SSE_EVENT_TYPE_ATTRIBUTE_KEY, enumValue(sseComment.getCommentType())));
		});
	}

	@Override
	public void didFailToWriteSseComment(@NonNull SseConnection sseConnection,
																			 @NonNull SseComment sseComment,
																			 @NonNull Duration writeDuration,
																			 @NonNull Throwable throwable) {
		requireNonNull(sseConnection);
		requireNonNull(sseComment);
		requireNonNull(writeDuration);
		requireNonNull(throwable);

		if (this.closed.get())
			return;

		safelyRun(() -> {
			SpanState spanState = this.sseConnectionSpans.get(new IdentityKey<>(sseConnection));

			if (spanState != null) {
				synchronized (spanState) {
					// A socket write failure may be a routine client disconnect. The
					// terminal reason decides whether it is a server error.
					if (spanState.pendingSseWriteFailure == null)
						spanState.pendingSseWriteFailure = throwable;
				}
			}
		});
	}

	@Override
	public void didTerminateSseConnection(@NonNull SseConnection sseConnection,
																				@NonNull StreamTermination streamTermination) {
		requireNonNull(sseConnection);
		requireNonNull(streamTermination);

		if (this.closed.get() || !this.spanPolicy.recordSseConnectionSpans())
			return;

		safelyRun(() -> {
			SpanState spanState = this.sseConnectionSpans.remove(new IdentityKey<>(sseConnection));

			if (spanState == null)
				return;

			synchronized (spanState) {
				try {
					applyStreamTermination(spanState.span(), streamTermination);
					if (isError(streamTermination) && streamTermination.getCause().isEmpty()
							&& spanState.pendingSseWriteFailure != null)
						recordException(spanState.span(), spanState.pendingSseWriteFailure);
				} finally {
					spanState.pendingSseWriteFailure = null;
					endSpanSafely(spanState.span(), sseConnection.getEstablishedAt(), streamTermination.getDuration());
				}
			}
		});
	}

	private void applyHttpFinish(@NonNull Span span,
															 @Nullable ResourceMethod resourceMethod,
															 @NonNull MarshaledResponse marshaledResponse,
															 @NonNull List<@NonNull Throwable> throwables) {
		requireNonNull(span);
		requireNonNull(marshaledResponse);
		requireNonNull(throwables);

		setRouteAttribute(span, resourceMethod);
		span.setAttribute(HTTP_STATUS_CODE_ATTRIBUTE_KEY, marshaledResponse.getStatusCode().longValue());

		boolean recordedException = false;
		boolean clientError = marshaledResponse.getStatusCode() >= 400 && marshaledResponse.getStatusCode() < 500;
		for (Throwable throwable : throwables) {
			// Binding and request validation failures are expected client errors.
			if (clientError && throwable instanceof BadRequestException)
				continue;
			recordException(span, throwable);
			recordedException = true;
		}

		if (!recordedException && marshaledResponse.getStatusCode() >= 500) {
			span.setAttribute(ERROR_TYPE_ATTRIBUTE_KEY, String.valueOf(marshaledResponse.getStatusCode()));
			span.setStatus(StatusCode.ERROR);
		}
	}

	private void applyMcpFinish(@NonNull Span span,
			@NonNull McpRequestOutcome outcome,
			@Nullable McpJsonRpcError error) {
		requireNonNull(span);
		requireNonNull(outcome);

		String outcomeValue = enumValue(outcome);
		span.setAttribute(MCP_REQUEST_OUTCOME_ATTRIBUTE_KEY, outcomeValue);

		if (error != null) {
			String statusCode = String.valueOf(error.getCode());
			span.setAttribute(RPC_RESPONSE_STATUS_CODE_ATTRIBUTE_KEY, statusCode);
			span.setAttribute(ERROR_TYPE_ATTRIBUTE_KEY, statusCode);
			span.setStatus(StatusCode.ERROR);
		} else if (isMcpErrorOutcome(outcome)) {
			span.setAttribute(ERROR_TYPE_ATTRIBUTE_KEY, outcomeValue);
			span.setStatus(StatusCode.ERROR);
		}
	}

	private boolean isMcpErrorOutcome(@NonNull McpRequestOutcome outcome) {
		requireNonNull(outcome);

		return switch (outcome) {
			case COMPLETE, INPUT_REQUIRED, CANCELED, CLIENT_DISCONNECTED -> false;
			case REJECTED, APPLICATION_ERROR, PROTOCOL_ERROR, INTERNAL_ERROR,
					 DEADLINE_EXCEEDED, WRITE_FAILED -> true;
			default -> true;
		};
	}

	@NonNull
	private SpanState backfilledStreamingSpan(@NonNull StreamingResponseHandle stream) {
		requireNonNull(stream);

		Span span = this.tracer.spanBuilder(this.spanNamingStrategy.streamingResponseSpanName(stream))
				.setSpanKind(SpanKind.SERVER)
				.setParent(parentContextFor(stream.getRequest()))
				.setStartTimestamp(stream.getEstablishedAt())
				.setAttribute(SERVER_TYPE_ATTRIBUTE_KEY, ServerTypeAttribute.valueFor(stream.getServerType()))
				.setAttribute(HTTP_METHOD_ATTRIBUTE_KEY, stream.getRequest().getHttpMethod().name())
				.setAttribute(URL_SCHEME_ATTRIBUTE_KEY, URL_SCHEME_HTTP)
				.startSpan();

		try {
			setRouteAttribute(span, stream.getResourceMethod().orElse(null));
			setOptionalRequestAttributes(span, stream.getRequest());
			return new SpanState(span, stream.getEstablishedAt());
		} catch (RuntimeException e) {
			endSpanSafely(span);
			throw e;
		}
	}

	private void applyStreamTermination(@NonNull Span span,
																			@NonNull StreamTermination termination) {
		requireNonNull(span);
		requireNonNull(termination);

		span.setAttribute(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY, enumValue(termination.getReason()));
		if (isError(termination)) {
			termination.getCause().ifPresent(throwable -> recordException(span, throwable));
			if (termination.getCause().isEmpty())
				span.setAttribute(ERROR_TYPE_ATTRIBUTE_KEY, enumValue(termination.getReason()));
			span.setStatus(StatusCode.ERROR);
		}
	}

	private boolean isError(@NonNull StreamTermination termination) {
		requireNonNull(termination);

		return switch (termination.getReason()) {
			case COMPLETED, CLIENT_DISCONNECTED, CLIENT_CANCELED, SERVER_STOPPING, APPLICATION_CANCELED -> false;
			case PROTOCOL_UNSUPPORTED, RESPONSE_TIMEOUT, RESPONSE_IDLE_TIMEOUT, CLEANUP_TIMEOUT, BACKPRESSURE, WRITE_FAILED,
					 PRODUCER_FAILED, INTERNAL_ERROR, SIMULATOR_LIMIT_EXCEEDED, UNKNOWN -> true;
			default -> true;
		};
	}

	private void recordException(@NonNull Span span,
															 @NonNull Throwable throwable) {
		requireNonNull(span);
		requireNonNull(throwable);

		span.recordException(throwable);
		span.setAttribute(ERROR_TYPE_ATTRIBUTE_KEY, throwable.getClass().getName());
		span.setStatus(StatusCode.ERROR);
	}

	private void safelyRun(@NonNull Runnable runnable) {
		requireNonNull(runnable);

		try {
			runnable.run();
		} catch (RuntimeException e) {
			// Telemetry failures must never affect application request handling.
		}
	}

	private void endSpanSafely(@NonNull Span span) {
		requireNonNull(span);

		try {
			span.end();
		} catch (RuntimeException e) {
			// Telemetry failures must never affect application request handling.
		}
	}

	private void endSpanSafely(@NonNull Span span,
										 @NonNull Instant timestamp) {
		requireNonNull(span);
		requireNonNull(timestamp);

		try {
			span.end(timestamp);
		} catch (RuntimeException e) {
			// Telemetry failures must never affect application request handling.
		}
	}

	private void endSpanSafely(@NonNull Span span,
			@NonNull Instant startedAt,
			@NonNull Duration duration) {
		requireNonNull(span);
		requireNonNull(startedAt);
		requireNonNull(duration);

		try {
			endSpanSafely(span, startedAt.plus(duration));
		} catch (RuntimeException e) {
			// Manually supplied durations can exceed Instant's range.
			endSpanSafely(span);
		}
	}

	private void setRouteAttribute(@NonNull Span span,
																 @Nullable ResourceMethod resourceMethod) {
		requireNonNull(span);

		if (resourceMethod != null)
			span.setAttribute(HTTP_ROUTE_ATTRIBUTE_KEY, resourceMethod.getResourcePathDeclaration().getPath());
	}

	private void setOptionalRequestAttributes(@NonNull Span span,
																						@NonNull Request request) {
		requireNonNull(span);
		requireNonNull(request);

		if (this.spanPolicy.recordClientAddress()) {
			InetSocketAddress remoteAddress = request.getRemoteAddress().orElse(null);

			if (remoteAddress != null && remoteAddress.getAddress() != null)
				span.setAttribute(CLIENT_ADDRESS_ATTRIBUTE_KEY, remoteAddress.getAddress().getHostAddress());
		}

		if (this.spanPolicy.recordRequestId())
			span.setAttribute(REQUEST_ID_ATTRIBUTE_KEY, String.valueOf(request.getId()));
	}

	@NonNull
	private Context parentContextFor(@NonNull Request request) {
		requireNonNull(request);
		return parentContextFor(request.getTraceContext().orElse(null));
	}

	@NonNull
	private Context parentContextFor(@Nullable TraceContext traceContext) {
		if (traceContext == null)
			return Context.root();

		try {
			TraceStateBuilder traceStateBuilder = TraceState.builder();
			List<TraceStateEntry> traceStateEntries =
					traceContext.getTraceStateEntries();

			// OpenTelemetry prepends each value inserted by put(), so traverse
			// Soklet's W3C-ordered entries in reverse to preserve their order.
			for (int index = traceStateEntries.size() - 1; index >= 0; --index) {
				TraceStateEntry traceStateEntry = traceStateEntries.get(index);
				traceStateBuilder.put(traceStateEntry.getKey(), traceStateEntry.getValue());
			}

			SpanContext spanContext = SpanContext.createFromRemoteParent(
					traceContext.getTraceId(),
					traceContext.getParentId(),
					TraceFlags.fromByte((byte) (traceContext.getTraceFlags() & 0xFF)),
					traceStateBuilder.build());

			if (!spanContext.isValid())
				return Context.root();

			return Span.wrap(spanContext).storeInContext(Context.root());
		} catch (RuntimeException e) {
			return Context.root();
		}
	}

	private <T> void storeReplacing(@NonNull ConcurrentMap<IdentityKey<T>, SpanState> spanStates,
																	@NonNull IdentityKey<T> identityKey,
																	@NonNull SpanState spanState) {
		requireNonNull(spanStates);
		requireNonNull(identityKey);
		requireNonNull(spanState);

		spanStates.compute(identityKey, (key, existingSpanState) -> {
			if (existingSpanState != null)
				endSpanSafely(existingSpanState.span());

			if (this.closed.get()) {
				endSpanSafely(spanState.span());
				return null;
			}
			if (this.beforeSpanPublication != null)
				this.beforeSpanPublication.run();

			return spanState;
		});

		// close() may have drained this map after the check inside compute but before publication.
		if (this.closed.get() && spanStates.remove(identityKey, spanState))
			endSpanSafely(spanState.span());
	}

	private void storeReplacingMcpRequestSpan(
			@NonNull IdentityKey<McpRequestContext> identityKey,
			@NonNull McpSpanState spanState) {
		requireNonNull(identityKey);
		requireNonNull(spanState);

		this.mcpRequestSpans.compute(identityKey, (key, existingSpanState) -> {
			if (existingSpanState != null)
				endSpanSafely(existingSpanState.span());

			boolean closedBeforePublication = this.closed.get();

			if (!closedBeforePublication && this.beforeMcpSpanPublication != null)
				this.beforeMcpSpanPublication.run();

			if (closedBeforePublication) {
				endSpanSafely(spanState.span());
				return null;
			}

			return spanState;
		});

		if (this.closed.get()
				&& this.mcpRequestSpans.remove(identityKey, spanState))
			endSpanSafely(spanState.span());
	}

	private void drain(@NonNull ConcurrentMap<?, SpanState> spanStates, boolean stream) {
		requireNonNull(spanStates);

		for (Map.Entry<?, SpanState> entry : spanStates.entrySet()) {
			try {
				SpanState spanState = entry.getValue();

				if (spanStates.remove(entry.getKey(), spanState)) {
					if (stream)
						endServerStopping(spanState);
					else
						endSpanSafely(spanState.span());
				}
			} catch (RuntimeException e) {
				// Drain must best-effort every active span even if one entry fails.
			}
		}
	}

	private void drainMcpRequestSpans() {
		for (Map.Entry<IdentityKey<McpRequestContext>, McpSpanState> entry
				: this.mcpRequestSpans.entrySet()) {
			try {
				McpSpanState spanState = entry.getValue();

				if (this.mcpRequestSpans.remove(entry.getKey(), spanState))
					endSpanSafely(spanState.span());
			} catch (RuntimeException e) {
				// Drain must best-effort every active span even if one entry fails.
			}
		}
	}

	private void endServerStopping(@NonNull SpanState spanState) {
		requireNonNull(spanState);

		safelyRun(() -> {
			try {
				// SERVER_STOPPING is operational shutdown, not a span error.
				spanState.span().setAttribute(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY, enumValue(StreamTerminationReason.SERVER_STOPPING));
			} finally {
				endSpanSafely(spanState.span());
			}
		});
	}

	@NonNull
	private static String enumValue(@NonNull Enum<?> value) {
		requireNonNull(value);
		return value.name().toLowerCase(Locale.ROOT);
	}

	@NotThreadSafe
	public static final class Builder {
		@Nullable
		private OpenTelemetry openTelemetry;
		@Nullable
		private Tracer tracer;
		@NonNull
		private String instrumentationName;
		@Nullable
		private String instrumentationVersion;
		@NonNull
		private SpanNamingStrategy spanNamingStrategy;
		@NonNull
		private SpanPolicy spanPolicy;
		@Nullable
		private Runnable beforeMcpSpanPublication;
		@Nullable
		private Runnable beforeSpanPublication;

		private Builder() {
			this.openTelemetry = null;
			this.instrumentationName = DEFAULT_INSTRUMENTATION_NAME;
			this.instrumentationVersion = InstrumentationScope.defaultVersion();
			this.spanNamingStrategy = SpanNamingStrategy.defaultInstance();
			this.spanPolicy = SpanPolicy.defaultInstance();
			this.beforeMcpSpanPublication = null;
		}

		@NonNull
		public Builder openTelemetry(@NonNull OpenTelemetry openTelemetry) {
			this.openTelemetry = requireNonNull(openTelemetry);
			this.tracer = null;
			return this;
		}

		@NonNull
		public Builder tracer(@NonNull Tracer tracer) {
			this.tracer = requireNonNull(tracer);
			return this;
		}

		/**
		 * Sets the instrumentation scope name used when constructing a tracer.
		 * An explicitly supplied tracer retains its own scope.
		 *
		 * @param instrumentationName the instrumentation scope name
		 * @return this builder
		 */
		@NonNull
		public Builder instrumentationName(@NonNull String instrumentationName) {
			this.instrumentationName = requireNonNull(instrumentationName);
			return this;
		}

		/**
		 * Sets the instrumentation scope version used when constructing a tracer.
		 * An explicitly supplied tracer retains its own scope.
		 *
		 * @param instrumentationVersion the instrumentation scope version, or {@code null}
		 * @return this builder
		 */
		@NonNull
		public Builder instrumentationVersion(@Nullable String instrumentationVersion) {
			this.instrumentationVersion = instrumentationVersion;
			return this;
		}

		@NonNull
		public Builder spanNamingStrategy(@NonNull SpanNamingStrategy spanNamingStrategy) {
			this.spanNamingStrategy = requireNonNull(spanNamingStrategy);
			return this;
		}

		@NonNull
		public Builder spanPolicy(@NonNull SpanPolicy spanPolicy) {
			this.spanPolicy = requireNonNull(spanPolicy);
			return this;
		}

		@NonNull
		Builder beforeMcpSpanPublicationForTesting(@NonNull Runnable hook) {
			this.beforeMcpSpanPublication = requireNonNull(hook);
			return this;
		}

		@NonNull
		Builder beforeSpanPublicationForTesting(@NonNull Runnable hook) {
			this.beforeSpanPublication = requireNonNull(hook);
			return this;
		}

		@NonNull
		public OpenTelemetryLifecycleObserver build() {
			return new OpenTelemetryLifecycleObserver(this);
		}

		@NonNull
		private Tracer resolveTracer() {
			if (this.tracer != null)
				return this.tracer;

			OpenTelemetry resolvedOpenTelemetry = this.openTelemetry == null
					? GlobalOpenTelemetry.get() : this.openTelemetry;
			TracerBuilder tracerBuilder = resolvedOpenTelemetry.tracerBuilder(this.instrumentationName);

			if (this.instrumentationVersion != null)
				tracerBuilder.setInstrumentationVersion(this.instrumentationVersion);

			return tracerBuilder.build();
		}
	}

	private boolean recordFiniteStreamCompletion(@NonNull Request request) {
		ReferenceQueue<Request> queue = this.completedFiniteStreamRequestQueue;
		if (queue == null)
			return false;

		// A GC can collect many requests together. Spread that work across callbacks
		// while keeping every live marker available for late stream notifications.
		for (int i = 0; i < MAX_COLLECTED_MARKERS_PER_CALLBACK; i++) {
			var collected = queue.poll();
			if (collected == null)
				break;
			this.completedFiniteStreamRequests.remove(collected);
		}
		CompletedStreamRequest marker = new CompletedStreamRequest(request, queue);
		if (!this.completedFiniteStreamRequests.add(marker))
			return false;
		if (this.closed.get()) {
			// close() may have cleared the set before publication.
			this.completedFiniteStreamRequests.remove(marker);
			return false;
		}
		return true;
	}

	private static final class CompletedStreamRequest extends WeakReference<Request> {
		private final int identityHash;
		private CompletedStreamRequest(Request request, @Nullable ReferenceQueue<Request> queue) {
			super(request, queue); this.identityHash = System.identityHashCode(request);
		}
		@Override public int hashCode() { return this.identityHash; }
		@Override public boolean equals(@Nullable Object object) {
			if (this == object) return true;
			Request request = get();
			return object instanceof CompletedStreamRequest other && request != null && request == other.get();
		}
	}

	private static final class SpanState {
		private final @NonNull Span span;
		private final @NonNull Instant startedAt;
		// HTTP completion state is accessed only while synchronized on this SpanState.
		private boolean httpHandlingFinished;
		private @Nullable StreamingResponseHandle httpStreamHandle;
		private @Nullable StreamTermination pendingHttpStreamTermination;
		private @Nullable Instant httpStreamFinishedAt;
		// At most one failure, classified when the SSE lifetime ends.
		private @Nullable Throwable pendingSseWriteFailure;

		private SpanState(@NonNull Span span, @NonNull Instant startedAt) {
			this.span = requireNonNull(span);
			this.startedAt = requireNonNull(startedAt);
		}

		private @NonNull Span span() {
			return this.span;
		}

		private @NonNull Instant startedAt() {
			return this.startedAt;
		}
	}

	private record McpSpanState(
			@NonNull Span span,
			@NonNull Instant startedAt
	) {
		private McpSpanState {
			requireNonNull(span);
			requireNonNull(startedAt);
		}
	}

	@ThreadSafe
	private static final class IdentityKey<T> {
		@NonNull
		private final T value;
		private final Integer hashCode;

		private IdentityKey(@NonNull T value) {
			this.value = requireNonNull(value);
			this.hashCode = System.identityHashCode(value);
		}

		@Override
		public boolean equals(@Nullable Object object) {
			if (this == object)
				return true;

			if (!(object instanceof IdentityKey<?> identityKey))
				return false;

			return this.value == identityKey.value;
		}

		@Override
		public int hashCode() {
			return this.hashCode;
		}

		@Override
		@NonNull
		public String toString() {
			return "%s{value=%s}".formatted(getClass().getSimpleName(), this.value);
		}
	}
}
