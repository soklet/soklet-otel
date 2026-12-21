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

import com.soklet.HttpMethod;
import com.soklet.HttpServer;
import com.soklet.LifecycleObserver;
import com.soklet.LifecyclePolicy;
import com.soklet.MarshaledResponse;
import com.soklet.McpJsonRpcError;
import com.soklet.McpRequestContext;
import com.soklet.McpRequestOutcome;
import com.soklet.Request;
import com.soklet.RequestInterceptor;
import com.soklet.ResourceMethod;
import com.soklet.ResourceMethodResolver;
import com.soklet.ResourcePathDeclaration;
import com.soklet.ServerType;
import com.soklet.Soklet;
import com.soklet.SokletConfig;
import com.soklet.SokletSimulator;
import com.soklet.SimulatorConfig;
import com.soklet.SseConnection;
import com.soklet.SseEvent;
import com.soklet.StreamTermination;
import com.soklet.StreamTerminationReason;
import com.soklet.StreamingResponseBody;
import com.soklet.StreamingResponseHandle;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.lang.ref.Reference;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.util.Objects.requireNonNull;

/**
 * @author <a href="https://www.revetkn.com">Mark Allen</a>
 */
public class OpenTelemetryLifecycleObserverTests {
	@Test
	public void disabledStreamingSpansNeedNoCompletionMarkers() throws Exception {
		TestHarness harness = TestHarness.create();
		try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk())
				.spanPolicy(SpanPolicy.builder().recordStreamingResponseSpans(false).build()).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/finite");
			observer.didStartRequestHandling(ServerType.HTTP, request, null);
			observer.didFinishRequestHandling(ServerType.HTTP, request, null,
					MarshaledResponse.fromStatusCode(503), Duration.ZERO, List.of());
			var attempted = MarshaledResponse.withStatusCode(200).stream(stream -> {}).build();
			observer.didTerminateResponseStream(new TestStreamingResponseHandle(request, null, attempted, Instant.now()),
					StreamTermination.with(StreamTerminationReason.BACKPRESSURE, Duration.ZERO).build());
			Assertions.assertTrue(completionMarkers(observer).isEmpty());
			Assertions.assertEquals(503L, onlySpan(harness).getAttributes().get(STATUS_CODE_ATTRIBUTE_KEY));
			Reference.reachabilityFence(request);
		} finally { harness.openTelemetrySdk().close(); }
	}

	@Test
	public void collectedMarkersDrainInBatchesWithoutLosingLateRejectionDeduplication() throws Exception {
		TestHarness harness = TestHarness.create();
		try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			List<Request> requests = new ArrayList<>();
			Set<?> markers = completionMarkers(observer);
			for (int i = 0; i < 100; i++) {
				Request request = Request.fromPath(HttpMethod.GET, "/finite");
				requests.add(request);
				observer.didStartRequestHandling(ServerType.HTTP, request, null);
				observer.didFinishRequestHandling(ServerType.HTTP, request, null,
						MarshaledResponse.fromStatusCode(200), Duration.ZERO, List.of());
			}
			// Simulate a single collection burst deterministically, without waiting for GC.
			Assertions.assertEquals(100, markers.size());
			for (Object marker : markers)
				Assertions.assertTrue(((Reference<?>) marker).enqueue());

			Request rejected = Request.fromPath(HttpMethod.GET, "/rejected");
			observer.didStartRequestHandling(ServerType.HTTP, rejected, null);
			observer.didFinishRequestHandling(ServerType.HTTP, rejected, null,
					MarshaledResponse.fromStatusCode(503), Duration.ZERO, List.of());
			Assertions.assertEquals(100 - 16 + 1, markers.size());
			var attempted = MarshaledResponse.withStatusCode(200).stream(stream -> {}).build();
			var handle = new TestStreamingResponseHandle(rejected, null, attempted, Instant.now());
			var termination = StreamTermination.with(StreamTerminationReason.BACKPRESSURE, Duration.ZERO).build();
			for (int i = 0; i < 7; i++)
				observer.didTerminateResponseStream(handle, termination);
			Assertions.assertEquals(1, markers.size());
			Assertions.assertEquals(101, harness.spanExporter().getFinishedSpanItems().size());
			Assertions.assertEquals(0, observer.getActiveSpanCount());
			Reference.reachabilityFence(requests);
			Reference.reachabilityFence(rejected);
		} finally { harness.openTelemetrySdk().close(); }
	}

	private static Set<?> completionMarkers(OpenTelemetryLifecycleObserver observer) throws ReflectiveOperationException {
		var field = OpenTelemetryLifecycleObserver.class.getDeclaredField("completedFiniteStreamRequests");
		field.setAccessible(true);
		return (Set<?>) field.get(observer);
	}

	@Test
	public void finiteHttpSpanEndsAtFinishCallbackRatherThanAddingPreObserverDuration() {
		TestHarness harness = TestHarness.create();
		try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/timing");
			observer.didStartRequestHandling(ServerType.HTTP, request, null);
			Instant beforeFinish = Instant.now();
			observer.didFinishRequestHandling(ServerType.HTTP, request, null,
					MarshaledResponse.fromStatusCode(200), Duration.ofSeconds(30), List.of());
			Instant afterFinish = Instant.now();
			Instant endedAt = Instant.ofEpochSecond(0, onlySpan(harness).getEndEpochNanos());
			Assertions.assertFalse(endedAt.isBefore(beforeFinish));
			Assertions.assertFalse(endedAt.isAfter(afterFinish));
		} finally { harness.openTelemetrySdk().close(); }
	}

	@Test
	public void overflowingHttpStreamTimestampStillEndsSpanInBothCallbackOrders() {
		for (boolean terminalFirst : List.of(false, true)) {
			TestHarness harness = TestHarness.create();
			try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
				Request request = Request.fromPath(HttpMethod.GET, "/stream");
				MarshaledResponse response = MarshaledResponse.withStatusCode(200).stream(stream -> {}).build();
				var handle = new TestStreamingResponseHandle(request, null, response, Instant.now());
				var termination = StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ofSeconds(Long.MAX_VALUE)).build();
				observer.didStartRequestHandling(ServerType.HTTP, request, null);
				observer.willWriteResponseStream(handle);
				if (terminalFirst) observer.didTerminateResponseStream(handle, termination);
				observer.didFinishRequestHandling(ServerType.HTTP, request, null, response, Duration.ZERO, List.of());
				if (!terminalFirst) observer.didTerminateResponseStream(handle, termination);
				Assertions.assertEquals(0, observer.getActiveSpanCount());
				Assertions.assertEquals("completed", onlySpan(harness).getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
			} finally { harness.openTelemetrySdk().close(); }
		}
	}

	@Test
	public void overflowingBackfilledHttpStreamTimestampStillEndsSpan() {
		TestHarness harness = TestHarness.create();
		try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/stream");
			var response = MarshaledResponse.withStatusCode(200).stream(stream -> {}).build();
			var handle = new TestStreamingResponseHandle(request, null, response, Instant.now());
			observer.didTerminateResponseStream(handle,
					StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ofSeconds(Long.MAX_VALUE)).build());
			Assertions.assertEquals(0, observer.getActiveSpanCount());
			Assertions.assertEquals("completed", onlySpan(harness).getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
		} finally { harness.openTelemetrySdk().close(); }
	}

	@Test
	public void overflowingSseTimestampStillEndsSpan() throws Exception {
		TestHarness harness = TestHarness.create();
		try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/events");
			var resourceMethod = createResourceMethod(HttpMethod.GET, "/events", "events");
			var connection = new TestSseConnection(request, resourceMethod, Instant.now());
			observer.didEstablishSseConnection(connection);
			observer.didTerminateSseConnection(connection,
					StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ofSeconds(Long.MAX_VALUE)).build());
			Assertions.assertEquals(0, observer.getActiveSpanCount());
			Assertions.assertEquals("completed", onlySpan(harness).getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
		} finally { harness.openTelemetrySdk().close(); }
	}

	@Test
	@org.junit.jupiter.api.Timeout(15)
	public void simulatedStreamSpanEndsAtTerminalTimeDespiteDelayedHandlingFinish() {
		TestHarness harness = TestHarness.create();
		var producerFinishedAt = new java.util.concurrent.atomic.AtomicReference<Instant>();
		var terminalObservedAt = new java.util.concurrent.atomic.AtomicReference<Instant>();
		var callbackFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
		LifecycleObserver timingObserver = new LifecycleObserver() {
			@Override
			public void didFinishRequestHandling(ServerType serverType, Request request, ResourceMethod resourceMethod,
					MarshaledResponse marshaledResponse, Duration duration, List<Throwable> throwables) {
				if (!marshaledResponse.isStreaming()) return;
				try {
					// Materialization starts after this callback. Make the preparation/source
					// epoch gap visible without depending on producer execution speed.
					new CountDownLatch(1).await(100, TimeUnit.MILLISECONDS);
				} catch (InterruptedException exception) {
					Thread.currentThread().interrupt();
					callbackFailure.set(exception);
				}
			}
			@Override
			public void didTerminateResponseStream(StreamingResponseHandle handle, StreamTermination termination) {
				terminalObservedAt.set(Instant.now());
				if (termination.getReason() != StreamTerminationReason.COMPLETED)
					callbackFailure.set(new AssertionError("Unexpected termination: " + termination.getReason()));
			}
		};
		try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			SokletSimulator.run(SimulatorConfig.builder().httpServer()
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(RejectionHealthResource.class)))
					.lifecycleObservers(List.of(timingObserver, observer))
					.requestInterceptor(new RequestInterceptor() {
						@Override
						public void interceptRequest(ServerType serverType, Request request, ResourceMethod resourceMethod,
								Function<Request, MarshaledResponse> responseGenerator, Consumer<MarshaledResponse> responseWriter) {
							responseWriter.accept(MarshaledResponse.withStatusCode(200)
									.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> {
										responseStream.write("payload".getBytes(StandardCharsets.US_ASCII));
										producerFinishedAt.set(Instant.now());
									})).build());
						}
					}).build(), simulator -> {
				Assertions.assertEquals(7L, simulator.performHttpRequest(Request.withPath(HttpMethod.GET, "/health")
						.build()).getMarshaledResponse().getBodyLength());
			});
			Assertions.assertNull(callbackFailure.get());
			Assertions.assertNotNull(producerFinishedAt.get());
			Assertions.assertNotNull(terminalObservedAt.get());
			SpanData span = onlySpan(harness);
			Instant endedAt = Instant.ofEpochSecond(0, span.getEndEpochNanos());
			// Allow clock sampling skew, much less than the deliberate 100ms epoch gap.
			Assertions.assertFalse(endedAt.plusMillis(10).isBefore(producerFinishedAt.get()),
					"Span ended before its final producer write: " + endedAt);
			Assertions.assertFalse(endedAt.isAfter(terminalObservedAt.get().plusMillis(10)),
					"Span included terminal observer queue delay: " + endedAt);
			Assertions.assertEquals(0, observer.getActiveSpanCount());
		} finally { harness.openTelemetrySdk().close(); }
	}

	@Test
	@org.junit.jupiter.api.Timeout(15)
	public void concurrentUnpairedTerminationsBackfillOnlyOneSpan() throws Exception {
		TestHarness harness = TestHarness.create();
		CountDownLatch namingEntered = new CountDownLatch(1);
		CountDownLatch releaseNaming = new CountDownLatch(1);
		var namingCalls = new java.util.concurrent.atomic.AtomicInteger();
		SpanNamingStrategy defaults = SpanNamingStrategy.defaultInstance();
		SpanNamingStrategy naming = new SpanNamingStrategy() {
			@Override public String httpRequestSpanName(Request request, ResourceMethod resourceMethod) {
				return defaults.httpRequestSpanName(request, resourceMethod);
			}
			@Override public String sseConnectionSpanName(SseConnection connection) {
				return defaults.sseConnectionSpanName(connection);
			}
			@Override public String streamingResponseSpanName(StreamingResponseHandle streamingResponseHandle) {
				if (namingCalls.incrementAndGet() == 1) {
					namingEntered.countDown();
					try {
						if (!releaseNaming.await(3, TimeUnit.SECONDS))
							throw new IllegalStateException("Naming was not released");
					} catch (InterruptedException exception) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(exception);
					}
				}
				return defaults.streamingResponseSpanName(streamingResponseHandle);
			}
		};
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk())
				.spanNamingStrategy(naming).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/unpaired");
			var handle = new TestStreamingResponseHandle(request, null,
					MarshaledResponse.withStatusCode(200).stream(stream -> {}).build(), Instant.now());
			var termination = StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ZERO).build();
			var first = executor.submit(() -> observer.didTerminateResponseStream(handle, termination));
			Assertions.assertTrue(namingEntered.await(3, TimeUnit.SECONDS));
			observer.didTerminateResponseStream(handle, termination);
			releaseNaming.countDown();
			first.get(3, TimeUnit.SECONDS);
			Assertions.assertEquals(1, namingCalls.get());
			onlySpan(harness);
		} finally {
			releaseNaming.countDown();
			executor.shutdownNow();
			Assertions.assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS));
			harness.openTelemetrySdk().close();
		}
	}

	@Test
	public void streamingCompletionRequiresPreparationAndHandlesBothCallbackOrders() throws Exception {
		for (boolean prepared : List.of(false, true)) {
			for (boolean terminalFirst : List.of(false, true)) {
				TestHarness harness = TestHarness.create();
				try (var observer = OpenTelemetryLifecycleObserver.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
					Request request = Request.fromPath(HttpMethod.GET, "/custom-stream");
					MarshaledResponse response = MarshaledResponse.withStatusCode(200).stream(stream -> {}).build();
					var handle = new TestStreamingResponseHandle(request, null, response, Instant.now());
					var termination = StreamTermination.with(StreamTerminationReason.PRODUCER_FAILED, Duration.ZERO).build();
					observer.didStartRequestHandling(ServerType.HTTP, request, null);
					if (prepared) observer.willWriteResponseStream(handle);
					if (terminalFirst) observer.didTerminateResponseStream(handle, termination);
					observer.didFinishRequestHandling(ServerType.HTTP, request, null, response, Duration.ZERO, List.of());
					if (!terminalFirst) observer.didTerminateResponseStream(handle, termination);
					observer.didTerminateResponseStream(handle, termination);
					Assertions.assertEquals(0, observer.getActiveSpanCount());
					SpanData span = onlySpan(harness);
					Assertions.assertEquals(200L, span.getAttributes().get(STATUS_CODE_ATTRIBUTE_KEY));
					Assertions.assertEquals(prepared ? "producer_failed" : null,
							span.getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
				} finally { harness.openTelemetrySdk().close(); }
			}
		}
	}

	@Test
	public void finiteReplacementIsIndependentOfRequestIdentityAndTerminationOrder() throws Exception {
		for (boolean terminationFirst : List.of(false, true)) {
			TestHarness harness = TestHarness.create();
			try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
					.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
				Request originalRequest = Request.fromPath(HttpMethod.GET, "/replaced");
				Request effectiveRequest = originalRequest.copy().finish();
				MarshaledResponse attempted = MarshaledResponse.withStatusCode(200).stream(stream -> {}).build();
				var handle = new TestStreamingResponseHandle(originalRequest, null, attempted, Instant.now());
				var termination = StreamTermination.with(StreamTerminationReason.BACKPRESSURE, Duration.ZERO).build();
				observer.didStartRequestHandling(ServerType.HTTP, originalRequest, null);
				observer.willWriteResponse(ServerType.HTTP, effectiveRequest, null, attempted);
				if (terminationFirst) observer.didTerminateResponseStream(handle, termination);
				observer.didFinishRequestHandling(ServerType.HTTP, originalRequest, null,
						MarshaledResponse.fromStatusCode(503), Duration.ofMillis(4), List.of());
				if (!terminationFirst) observer.didTerminateResponseStream(handle, termination);
				SpanData span = onlySpan(harness);
				Assertions.assertEquals(503L, span.getAttributes().get(STATUS_CODE_ATTRIBUTE_KEY));
				Assertions.assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
				Assertions.assertNull(span.getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
				Assertions.assertEquals(0, observer.getActiveSpanCount());
			} finally { harness.openTelemetrySdk().close(); }
		}
	}

	@Test
	public void routineHttpAndSseTerminationCausesDoNotBecomeServerErrors() throws Exception {
		for (StreamTerminationReason reason : List.of(StreamTerminationReason.CLIENT_DISCONNECTED,
				StreamTerminationReason.CLIENT_CANCELED, StreamTerminationReason.SERVER_STOPPING,
				StreamTerminationReason.APPLICATION_CANCELED)) {
			for (boolean sse : List.of(false, true)) {
				TestHarness harness = TestHarness.create();
				try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
						.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
					Request request = Request.fromPath(HttpMethod.GET, "/stream");
					var cause = new java.io.IOException("routine close");
					var termination = StreamTermination.with(reason, Duration.ZERO).cause(cause).build();
					if (sse) {
						var connection = new TestSseConnection(request,
								createResourceMethod(HttpMethod.GET, "/events", "events"), Instant.now());
						observer.didEstablishSseConnection(connection);
						observer.didFailToWriteSseEvent(connection, SseEvent.withData("private payload").build(), Duration.ZERO, cause);
						observer.didFailToWriteSseComment(connection, com.soklet.SseComment.heartbeatInstance(), Duration.ZERO, cause);
						observer.didTerminateSseConnection(connection, termination);
					} else {
						MarshaledResponse response = MarshaledResponse.withStatusCode(200).stream(stream -> {}).build();
						observer.didStartRequestHandling(ServerType.HTTP, request, null);
						var handle = new TestStreamingResponseHandle(request, null, response, Instant.now());
						observer.willWriteResponseStream(handle);
						observer.didFinishRequestHandling(ServerType.HTTP, request, null, response, Duration.ZERO, List.of());
						observer.didTerminateResponseStream(handle, termination);
					}
					SpanData span = onlySpan(harness);
					Assertions.assertEquals(StatusCode.UNSET, span.getStatus().getStatusCode());
					Assertions.assertNull(span.getAttributes().get(ERROR_TYPE_ATTRIBUTE_KEY));
					Assertions.assertTrue(span.getEvents().isEmpty());
					Assertions.assertEquals(0, observer.getActiveSpanCount());
				} finally { harness.openTelemetrySdk().close(); }
			}
		}
	}

	@Test
	public void rejectedUnroutedHttpStreamExportsOne503SpanAndLeavesNoActiveSpans() throws Exception {
		TestHarness harness = TestHarness.create();
		CountDownLatch heldProducerEntered = new CountDownLatch(1);
		CountDownLatch releaseHeldProducer = new CountDownLatch(1);
		int port;
		try (ServerSocket reservation = new ServerSocket(0)) { port = reservation.getLocalPort(); }
		try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			HttpServer server = HttpServer.withPort(port).host("127.0.0.1").concurrency(1)
					.streamingResponseTimeout(Duration.ZERO).streamingResponseIdleTimeout(Duration.ZERO)
					.streamingExecutorServiceSupplier(() -> new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
							new SynchronousQueue<>(), new ThreadPoolExecutor.AbortPolicy())).build();
			Soklet soklet = Soklet.run(SokletConfig.withHttpServer(server)
					.resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(RejectionHealthResource.class)))
					.requestInterceptor(new RequestInterceptor() {
						@Override
						public void interceptRequest(ServerType serverType, Request request, ResourceMethod resourceMethod,
								Function<Request, MarshaledResponse> responseGenerator, Consumer<MarshaledResponse> responseWriter) {
							Assertions.assertNull(resourceMethod);
							responseWriter.accept(MarshaledResponse.withStatusCode(200)
									.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> {
										Assertions.assertEquals("/held", request.getPath(), "Rejected producer entered");
										heldProducerEntered.countDown(); releaseHeldProducer.await();
									})).build());
						}
					}).lifecycleObserver(observer).lifecyclePolicy(LifecyclePolicy.builder()
							.gracefulShutdownTimeout(Duration.ofSeconds(1)).forcedShutdownTimeout(Duration.ofSeconds(1)).build()).build());
			try {
				try (Socket held = openStreamRequest(port, "/held")) {
					Assertions.assertTrue(heldProducerEntered.await(3, TimeUnit.SECONDS));
					try (Socket rejected = openStreamRequest(port, "/rejected")) {
						String wire = new String(rejected.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
						Assertions.assertTrue(wire.startsWith("HTTP/1.1 503"), wire);
					}
					awaitSpanCount(observer, 1);
					awaitExportedSpanCount(harness, 1);
					SpanData rejection = onlySpan(harness);
					Assertions.assertEquals(503L, rejection.getAttributes().get(STATUS_CODE_ATTRIBUTE_KEY));
					// A precommit rejection has no body-delivery lifetime. Its finite
					// status is exported even if termination observation arrives later.
					releaseHeldProducer.countDown();
					String wire = new String(held.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
					Assertions.assertTrue(wire.startsWith("HTTP/1.1 200"), wire);
				}
				awaitSpanCount(observer, 0);
				awaitExportedSpanCount(harness, 2);
			} finally {
				releaseHeldProducer.countDown();
				soklet.requestShutdown();
				soklet.awaitShutdownAsync().toCompletableFuture().join();
			}
			Assertions.assertEquals(0, observer.getActiveSpanCount());
			Assertions.assertEquals(2, harness.spanExporter().getFinishedSpanItems().size(), "Duplicate or missing stream span");
		} finally { harness.openTelemetrySdk().close(); }
	}

	public static final class RejectionHealthResource {
		@com.soklet.annotation.GET("/health")
		public String health() { return "ok"; }
	}

	private static Socket openStreamRequest(int port, String path) throws Exception {
		Socket socket = new Socket();
		try {
			socket.connect(new InetSocketAddress("127.0.0.1", port), 3_000);
			socket.setSoTimeout(3_000);
			socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
					.getBytes(StandardCharsets.ISO_8859_1));
			return socket;
		} catch (Exception exception) { socket.close(); throw exception; }
	}

	private static void awaitExportedSpanCount(TestHarness harness, int expected) throws Exception {
		// Active-state removal precedes span.end() and synchronous export.
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (harness.spanExporter().getFinishedSpanItems().size() < expected && System.nanoTime() - until < 0L)
			Thread.sleep(5L);
		Assertions.assertEquals(expected, harness.spanExporter().getFinishedSpanItems().size());
	}

	private static void awaitSpanCount(OpenTelemetryLifecycleObserver observer, int expected) throws Exception {
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (observer.getActiveSpanCount() != expected && System.nanoTime() - until < 0L) Thread.sleep(5L);
		Assertions.assertEquals(expected, observer.getActiveSpanCount());
	}

	@Test
	public void latePrecommitTerminationCannotBackfillAnotherSpanOrConfuseEqualRequestValues() throws Exception {
		TestHarness harness = TestHarness.create();
		try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/unrouted");
			MarshaledResponse original = MarshaledResponse.withStatusCode(200)
					.streamingResponseBody(StreamingResponseBody.fromWriter(stream -> {})).build();
			observer.didStartRequestHandling(ServerType.HTTP, request, null);
			observer.willWriteResponse(ServerType.HTTP, request, null, original);
			observer.didFinishRequestHandling(ServerType.HTTP, request, null, MarshaledResponse.fromStatusCode(503),
					Duration.ZERO, List.of());
			observer.didTerminateResponseStream(new TestStreamingResponseHandle(request, null, original, Instant.now()),
					StreamTermination.with(StreamTerminationReason.BACKPRESSURE, Duration.ZERO).build());
			Assertions.assertEquals(503L, onlySpan(harness).getAttributes().get(STATUS_CODE_ATTRIBUTE_KEY));
			Assertions.assertEquals(0, observer.getActiveSpanCount());
			Request equalRequest = request.copy().finish();
			Assertions.assertEquals(request, equalRequest); Assertions.assertNotSame(request, equalRequest);
			observer.didTerminateResponseStream(new TestStreamingResponseHandle(equalRequest, null, original, Instant.now()),
					StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ZERO).build());
			Assertions.assertEquals(2, harness.spanExporter().getFinishedSpanItems().size());
		} finally { harness.openTelemetrySdk().close(); }
	}

	@Test
	public void callbackParameterNamesMatchTheCoreNamingContract() throws Exception {
		for (Class<?> owner : List.of(SpanNamingStrategy.class, DefaultSpanNamingStrategy.class,
				OpenTelemetryLifecycleObserver.class, OpenTelemetryMetricsCollector.class)) {
			for (Method method : owner.getDeclaredMethods()) {
				if (!Set.of("streamingResponseSpanName", "didTerminateResponseStream", "didTerminateSseConnection",
						"didFailToEstablishSseConnection", "didBroadcastSseEvent", "didBroadcastSseComment").contains(method.getName()))
					continue;
				for (java.lang.reflect.Parameter parameter : method.getParameters()) {
					String expected = parameter.getType() == StreamingResponseHandle.class ? "streamingResponseHandle"
							: parameter.getType() == StreamTermination.class ? "streamTermination"
							: parameter.getType() == ResourcePathDeclaration.class ? "resourcePathDeclaration"
							: parameter.getType() == SseConnection.HandshakeFailureReason.class ? "connectionHandshakeFailureReason" : null;
					if (expected != null) {
						Assertions.assertTrue(parameter.isNamePresent(), method.toString());
						Assertions.assertEquals(expected, parameter.getName(), method.toString());
					}
				}
			}
		}
	}

	private static final String TRACEPARENT = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
	private static final AttributeKey<String> SERVER_TYPE_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.server.type");
	private static final AttributeKey<String> HTTP_METHOD_ATTRIBUTE_KEY = AttributeKey.stringKey("http.request.method");
	private static final AttributeKey<String> ROUTE_ATTRIBUTE_KEY = AttributeKey.stringKey("http.route");
	private static final AttributeKey<Long> STATUS_CODE_ATTRIBUTE_KEY = AttributeKey.longKey("http.response.status_code");
	private static final AttributeKey<String> ERROR_TYPE_ATTRIBUTE_KEY = AttributeKey.stringKey("error.type");
	private static final AttributeKey<String> CLIENT_ADDRESS_ATTRIBUTE_KEY = AttributeKey.stringKey("client.address");
	private static final AttributeKey<String> REQUEST_ID_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.request.id");
	private static final AttributeKey<String> STREAM_TERMINATION_REASON_ATTRIBUTE_KEY = AttributeKey.stringKey("soklet.stream.termination.reason");

	@Test
	public void httpSpanUsesRemoteParentAndStandardAttributes() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = tracedRequest(HttpMethod.POST, "/widgets/123");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.POST, "/widgets/{id}", "widget");
		MarshaledResponse response = MarshaledResponse.withStatusCode(201)
				.body("created".getBytes(StandardCharsets.UTF_8))
				.build();

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		Assertions.assertEquals(Integer.valueOf(1), observer.getActiveSpanCount());
		observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod, response, Duration.ofMillis(8), List.of());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals("POST /widgets/{id}", span.getName());
		Assertions.assertEquals(SpanKind.SERVER, span.getKind());
		Assertions.assertEquals("0af7651916cd43dd8448eb211c80319c", span.getTraceId());
		Assertions.assertEquals("b7ad6b7169203331", span.getParentSpanId());
		Assertions.assertEquals("http", span.getAttributes().get(SERVER_TYPE_ATTRIBUTE_KEY));
		Assertions.assertEquals("POST", span.getAttributes().get(HTTP_METHOD_ATTRIBUTE_KEY));
		Assertions.assertEquals("/widgets/{id}", span.getAttributes().get(ROUTE_ATTRIBUTE_KEY));
		Assertions.assertEquals(201L, requireNonNull(span.getAttributes().get(STATUS_CODE_ATTRIBUTE_KEY)));
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void httpServerErrorsMarkSpanError() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = Request.fromPath(HttpMethod.GET, "/widgets/123");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");
		MarshaledResponse response = MarshaledResponse.fromStatusCode(503);

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod, response, Duration.ofMillis(3), List.of());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
		Assertions.assertEquals("503", span.getAttributes().get(ERROR_TYPE_ATTRIBUTE_KEY));
	}

	@Test
	public void httpClientErrorsDoNotMarkSpanError() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = Request.fromPath(HttpMethod.GET, "/widgets/missing");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod,
				MarshaledResponse.fromStatusCode(404), Duration.ofMillis(3), List.of());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals(StatusCode.UNSET, span.getStatus().getStatusCode());
		Assertions.assertNull(span.getAttributes().get(ERROR_TYPE_ATTRIBUTE_KEY));
	}

	@Test
	public void badRequestBindingFailuresDoNotBecomeServerErrors() {
		for (Throwable failure : List.of(
				new com.soklet.exception.IllegalQueryParameterException("invalid integer", "count", "abc"),
				new com.soklet.exception.IllegalPathParameterException("invalid integer", "id", "abc"))) {
			TestHarness harness = TestHarness.create();
			try (var observer = OpenTelemetryLifecycleObserver.fromOpenTelemetry(harness.openTelemetrySdk())) {
				Request request = Request.fromPath(HttpMethod.GET, "/invalid");
				observer.didStartRequestHandling(ServerType.HTTP, request, null);
				observer.didFinishRequestHandling(ServerType.HTTP, request, null,
						MarshaledResponse.fromStatusCode(400), Duration.ZERO, List.of(failure));
				SpanData span = onlySpan(harness);
				Assertions.assertEquals(StatusCode.UNSET, span.getStatus().getStatusCode());
				Assertions.assertNull(span.getAttributes().get(ERROR_TYPE_ATTRIBUTE_KEY));
				Assertions.assertTrue(span.getEvents().isEmpty());
			} finally { harness.openTelemetrySdk().close(); }
		}
	}

	@Test
	public void clientErrorResponsesStillRecordUnexpectedServerFailures() {
		TestHarness harness = TestHarness.create();
		try (var observer = OpenTelemetryLifecycleObserver.fromOpenTelemetry(harness.openTelemetrySdk())) {
			Request request = Request.fromPath(HttpMethod.GET, "/invalid");
			observer.didStartRequestHandling(ServerType.HTTP, request, null);
			observer.didFinishRequestHandling(ServerType.HTTP, request, null, MarshaledResponse.fromStatusCode(400),
					Duration.ZERO, List.of(new com.soklet.exception.IllegalQueryParameterException("bad", "count", "abc"),
							new IllegalStateException("server failure")));
			SpanData span = onlySpan(harness);
			Assertions.assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
			Assertions.assertEquals(IllegalStateException.class.getName(), span.getAttributes().get(ERROR_TYPE_ATTRIBUTE_KEY));
			Assertions.assertEquals(1, span.getEvents().size());
		} finally { harness.openTelemetrySdk().close(); }
	}

	@Test
	public void missingTraceContextProducesRootSpan() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = Request.fromPath(HttpMethod.GET, "/widgets/123");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod,
				MarshaledResponse.fromStatusCode(200), Duration.ofMillis(3), List.of());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals(SpanId.getInvalid(), span.getParentSpanId());
		Assertions.assertFalse(span.getParentSpanContext().isValid());
	}

	@Test
	public void traceStateIsTransferredToRemoteParent() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = Request.withPath(HttpMethod.GET, "/widgets/123")
				.headers(Map.of(
						"traceparent", List.of(TRACEPARENT),
						"tracestate", List.of("rojo=00f067aa0ba902b7,congo=t61rcWkgMzE")))
				.build();
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod,
				MarshaledResponse.fromStatusCode(200), Duration.ofMillis(3), List.of());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals("00f067aa0ba902b7", span.getParentSpanContext().getTraceState().get("rojo"));
		Assertions.assertEquals("t61rcWkgMzE", span.getParentSpanContext().getTraceState().get("congo"));
		Assertions.assertEquals(List.of("rojo", "congo"), List.copyOf(
				span.getParentSpanContext().getTraceState().asMap().keySet()));
	}

	@Test
	public void optionalRequestAttributesAreOptIn() throws Exception {
		Request request = Request.withPath(HttpMethod.GET, "/widgets/123")
				.id("request-123")
				.remoteAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 54321))
				.build();
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");
		TestHarness defaultHarness = TestHarness.create();
		OpenTelemetryLifecycleObserver defaultObserver = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(defaultHarness.openTelemetrySdk())
				.build();

		defaultObserver.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		defaultObserver.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod,
				MarshaledResponse.fromStatusCode(200), Duration.ofMillis(3), List.of());

		SpanData defaultSpan = onlySpan(defaultHarness);
		Assertions.assertNull(defaultSpan.getAttributes().get(CLIENT_ADDRESS_ATTRIBUTE_KEY));
		Assertions.assertNull(defaultSpan.getAttributes().get(REQUEST_ID_ATTRIBUTE_KEY));

		TestHarness optInHarness = TestHarness.create();
		OpenTelemetryLifecycleObserver optInObserver = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(optInHarness.openTelemetrySdk())
				.spanPolicy(SpanPolicy.builder()
						.recordClientAddress(true)
						.recordRequestId(true)
						.build())
				.build();

		optInObserver.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		optInObserver.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod,
				MarshaledResponse.fromStatusCode(200), Duration.ofMillis(3), List.of());

		SpanData optInSpan = onlySpan(optInHarness);
		Assertions.assertEquals(InetAddress.getLoopbackAddress().getHostAddress(),
				optInSpan.getAttributes().get(CLIENT_ADDRESS_ATTRIBUTE_KEY));
		Assertions.assertEquals("request-123", optInSpan.getAttributes().get(REQUEST_ID_ATTRIBUTE_KEY));
	}

	@Test
	public void streamingHttpSpanStaysOpenUntilStreamTermination() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = tracedRequest(HttpMethod.GET, "/download");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/download", "download");
		MarshaledResponse response = MarshaledResponse.fromStatusCode(200)
				.copy()
				.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> responseStream.write(new byte[]{1, 2, 3})))
				.finish();

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		Instant establishedAt = Instant.now();
		TestStreamingResponseHandle stream = new TestStreamingResponseHandle(request, resourceMethod, response, establishedAt);
		observer.willWriteResponseStream(stream);
		observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod, response, Duration.ofMillis(1), List.of());

		Assertions.assertEquals(List.of(), harness.spanExporter().getFinishedSpanItems());
		Assertions.assertEquals(Integer.valueOf(1), observer.getActiveSpanCount());

		observer.didTerminateResponseStream(stream, StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ZERO).build());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals("http", span.getAttributes().get(SERVER_TYPE_ATTRIBUTE_KEY));
		Assertions.assertEquals("completed", span.getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
		Assertions.assertEquals(StatusCode.UNSET, span.getStatus().getStatusCode());
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void backfilledStreamingHttpSpanUsesHttpServerType() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = tracedRequest(HttpMethod.GET, "/download");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/download", "download");
		MarshaledResponse response = MarshaledResponse.fromStatusCode(200)
				.copy()
				.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> responseStream.write(new byte[]{1, 2, 3})))
				.finish();
		TestStreamingResponseHandle stream = new TestStreamingResponseHandle(request, resourceMethod, response, Instant.now());

		observer.didTerminateResponseStream(stream,
				StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ZERO).build());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals("http", span.getAttributes().get(SERVER_TYPE_ATTRIBUTE_KEY));
		Assertions.assertEquals("http", span.getAttributes().get(AttributeKey.stringKey("url.scheme")));
		Assertions.assertEquals("completed", span.getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void responseStreamTerminationAfterCloseDoesNotBackfillSpan() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = tracedRequest(HttpMethod.GET, "/download");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/download", "download");
		MarshaledResponse response = MarshaledResponse.fromStatusCode(200)
				.copy()
				.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> responseStream.write(new byte[]{1, 2, 3})))
				.finish();
		TestStreamingResponseHandle stream = new TestStreamingResponseHandle(request, resourceMethod, response, Instant.now());

		observer.close();
		observer.didTerminateResponseStream(stream, StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ZERO).build());

		Assertions.assertEquals(List.of(), harness.spanExporter().getFinishedSpanItems());
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void duplicateHttpStartEndsOlderSpanAndKeepsOneActive() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = Request.fromPath(HttpMethod.GET, "/widgets/123");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);

		Assertions.assertEquals(Integer.valueOf(1), observer.getActiveSpanCount());
		Assertions.assertEquals(1, harness.spanExporter().getFinishedSpanItems().size());
		Assertions.assertNull(harness.spanExporter().getFinishedSpanItems().get(0)
				.getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));

		observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod,
				MarshaledResponse.fromStatusCode(200), Duration.ofMillis(3), List.of());

		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
		Assertions.assertEquals(2, harness.spanExporter().getFinishedSpanItems().size());
	}

	@Test
	public void sseConnectionSpanEndsWithTerminationReason() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = tracedRequest(HttpMethod.GET, "/events");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/events", "events");
		TestSseConnection sseConnection = new TestSseConnection(request, resourceMethod, Instant.now());

		observer.didEstablishSseConnection(sseConnection);
		Assertions.assertEquals(Integer.valueOf(1), observer.getActiveSpanCount());
		observer.didTerminateSseConnection(sseConnection, StreamTermination.with(StreamTerminationReason.CLIENT_DISCONNECTED, Duration.ZERO).build());

		SpanData span = onlySpan(harness);
		Assertions.assertEquals("GET /events sse", span.getName());
		Assertions.assertEquals(SpanKind.SERVER, span.getKind());
		Assertions.assertEquals("sse", span.getAttributes().get(SERVER_TYPE_ATTRIBUTE_KEY));
		Assertions.assertEquals("client_disconnected", span.getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
		Assertions.assertEquals(StatusCode.UNSET, span.getStatus().getStatusCode());
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void sseWriteFailureRecordsExceptionWithoutPayloadData() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = tracedRequest(HttpMethod.GET, "/events");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/events", "events");
		TestSseConnection sseConnection = new TestSseConnection(request, resourceMethod, Instant.now());
		RuntimeException writeFailure = new RuntimeException("write failed");

		observer.didEstablishSseConnection(sseConnection);
		observer.didFailToWriteSseEvent(sseConnection, SseEvent.withData("sensitive-payload").event("inventory").build(),
				Duration.ofMillis(2), writeFailure);
		observer.didTerminateSseConnection(sseConnection, StreamTermination.with(StreamTerminationReason.WRITE_FAILED, Duration.ZERO)
				.cause(writeFailure)
				.build());

		SpanData span = onlySpan(harness);
		Assertions.assertTrue(span.getEvents().stream().map(EventData::getName).anyMatch("exception"::equals));
		Assertions.assertFalse(span.toString().contains("sensitive-payload"));
		Assertions.assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
	}

	@Test
	public void legacyMcpSessionTracingSurfacesRemainAbsentAndModernRequestCallbacksAreImplemented()
			throws Exception {
		Set<String> forbiddenObserverMethods = Set.of(
				"didCreateMcpSession",
				"didTerminateMcpSession",
				"didEstablishMcpSseStream",
				"didTerminateMcpSseStream");
		Set<String> declaredObserverMethods = Arrays.stream(
				OpenTelemetryLifecycleObserver.class.getDeclaredMethods())
				.map(Method::getName)
				.collect(java.util.stream.Collectors.toSet());
		Assertions.assertTrue(java.util.Collections.disjoint(
				forbiddenObserverMethods, declaredObserverMethods));

		Method modernStart = OpenTelemetryLifecycleObserver.class.getMethod(
				"didStartMcpRequestHandling", McpRequestContext.class);
		Assertions.assertEquals(OpenTelemetryLifecycleObserver.class,
				modernStart.getDeclaringClass(),
				"Modern admitted-request span start is implemented directly.");
		Method modernFinish = OpenTelemetryLifecycleObserver.class.getMethod(
				"didFinishMcpRequestHandling", McpRequestContext.class,
				McpRequestOutcome.class, McpJsonRpcError.class, Duration.class,
				List.class);
		Assertions.assertEquals(OpenTelemetryLifecycleObserver.class,
				modernFinish.getDeclaringClass(),
				"Modern admitted-request span finish is implemented directly.");
		Assertions.assertEquals(Set.of("recordMcpRequestSpans"),
				Arrays.stream(SpanPolicy.class.getDeclaredMethods())
						.map(Method::getName)
						.filter(name -> name.contains("Mcp"))
						.collect(java.util.stream.Collectors.toSet()));
		Assertions.assertEquals(Set.of("recordMcpRequestSpans"),
				Arrays.stream(SpanPolicy.Builder.class.getDeclaredMethods())
						.map(Method::getName)
						.filter(name -> name.contains("Mcp"))
						.collect(java.util.stream.Collectors.toSet()));
		Assertions.assertEquals(Set.of("mcpRequestSpanName"),
				Arrays.stream(SpanNamingStrategy.class.getDeclaredMethods())
						.map(Method::getName)
						.filter("mcpRequestSpanName"::equals)
						.collect(java.util.stream.Collectors.toSet()));
		Assertions.assertTrue(SpanPolicy.defaultInstance().toString()
				.contains("recordMcpRequestSpans=true"));
	}

	@Test
	public void concurrentHttpSpansDoNotCrossContaminateTraceIds() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");
		Integer requestCount = 16;
		CountDownLatch startLatch = new CountDownLatch(1);
		ExecutorService executorService = Executors.newFixedThreadPool(4);
		Collection<Runnable> tasks = new ArrayList<>();

		for (int index = 0; index < requestCount; ++index) {
			int requestIndex = index;
			tasks.add(() -> {
				try {
					startLatch.await();
					Request request = tracedRequest(HttpMethod.GET, "/widgets/" + requestIndex,
							"00-0af7651916cd43dd8448eb211c8031" + Character.forDigit(requestIndex, 16) + "-b7ad6b7169203331-01");

					observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
					observer.didFinishRequestHandling(ServerType.HTTP, request, resourceMethod,
							MarshaledResponse.fromStatusCode(200), Duration.ofMillis(1), List.of());
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new RuntimeException(e);
				}
			});
		}

		try {
			for (Runnable task : tasks)
				executorService.submit(task);

			startLatch.countDown();
			executorService.shutdown();
			Assertions.assertTrue(executorService.awaitTermination(5, TimeUnit.SECONDS));
		} finally {
			executorService.shutdownNow();
		}

		List<SpanData> spans = harness.spanExporter().getFinishedSpanItems()
				.stream()
				.sorted(Comparator.comparing(SpanData::getName))
				.toList();
		Assertions.assertEquals(requestCount.intValue(), spans.size());
		Assertions.assertEquals(requestCount.intValue(), spans.stream().map(SpanData::getTraceId).distinct().count());
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void telemetryApiFailuresAreContained() throws Exception {
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withTracer(spanName -> {
					throw new RuntimeException("tracer unavailable");
				})
				.build();
		Request request = Request.fromPath(HttpMethod.GET, "/widgets/123");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");

		Assertions.assertDoesNotThrow(() -> observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod));
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void explicitClientCancellationTerminatesWithoutRecordingAnError() throws Exception {
		TestHarness harness = TestHarness.create();
		try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/stream");
			ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/stream", "download");
			MarshaledResponse response = MarshaledResponse.withStatusCode(200)
					.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> {})).build();
			observer.didStartRequestHandling(ServerType.HTTP, request, null);
			var handle = new TestStreamingResponseHandle(request, resourceMethod, response, Instant.now());
			observer.willWriteResponseStream(handle);
			observer.didFinishRequestHandling(ServerType.HTTP, request, null, response, Duration.ZERO, List.of());
			observer.didTerminateResponseStream(handle,
					StreamTermination.with(StreamTerminationReason.CLIENT_CANCELED, Duration.ZERO).build());
			SpanData span = onlySpan(harness);
			Assertions.assertNotEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
			Assertions.assertNull(span.getAttributes().get(ERROR_TYPE_ATTRIBUTE_KEY));
			Assertions.assertEquals(0, observer.getActiveSpanCount());
		} finally {
			harness.openTelemetrySdk().close();
		}
	}

	@Test
	public void throwableFreeStreamFailuresHaveBoundedErrorTypes() throws Exception {
		for (StreamTerminationReason reason : List.of(StreamTerminationReason.RESPONSE_TIMEOUT,
				StreamTerminationReason.RESPONSE_IDLE_TIMEOUT, StreamTerminationReason.CLEANUP_TIMEOUT, StreamTerminationReason.BACKPRESSURE,
				StreamTerminationReason.WRITE_FAILED, StreamTerminationReason.PRODUCER_FAILED,
				StreamTerminationReason.INTERNAL_ERROR)) {
			TestHarness harness = TestHarness.create();
			try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
					.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
				Request request = Request.fromPath(HttpMethod.GET, "/stream");
				ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/stream", "download");
				MarshaledResponse response = MarshaledResponse.withStatusCode(200)
						.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> {})).build();
				observer.didStartRequestHandling(ServerType.HTTP, request, null);
			var handle = new TestStreamingResponseHandle(request, resourceMethod, response, Instant.now());
			observer.willWriteResponseStream(handle);
				observer.didFinishRequestHandling(ServerType.HTTP, request, null, response, Duration.ZERO, List.of());
				observer.didTerminateResponseStream(handle,
						StreamTermination.with(reason, Duration.ZERO).build());
				SpanData span = onlySpan(harness);
				Assertions.assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
				Assertions.assertEquals(reason.name().toLowerCase(java.util.Locale.ROOT),
						span.getAttributes().get(ERROR_TYPE_ATTRIBUTE_KEY));
				Assertions.assertEquals(0, observer.getActiveSpanCount());
			} finally {
				harness.openTelemetrySdk().close();
			}
		}
	}

	@Test
	public void closeDuringHttpOrSsePublicationCannotStrandSpans() throws Exception {
		for (boolean sse : List.of(false, true)) {
			TestHarness harness = TestHarness.create();
			java.util.concurrent.atomic.AtomicReference<OpenTelemetryLifecycleObserver> observerRef =
					new java.util.concurrent.atomic.AtomicReference<>();
			try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
					.withOpenTelemetry(harness.openTelemetrySdk())
					.beforeSpanPublicationForTesting(() -> observerRef.get().close()).build()) {
				observerRef.set(observer);
				Request request = Request.fromPath(HttpMethod.GET, "/stream");
				ResourceMethod method = createResourceMethod(HttpMethod.GET, "/stream", "download");
				if (sse)
					observer.didEstablishSseConnection(new TestSseConnection(request, method, Instant.now()));
				else
					observer.didStartRequestHandling(ServerType.HTTP, request, method);
				Assertions.assertEquals(0, observer.getActiveSpanCount());
				Assertions.assertEquals(1, harness.spanExporter().getFinishedSpanItems().size());
			} finally {
				harness.openTelemetrySdk().close();
			}
		}
	}

	@Test
	public void closeDrainsAnEarlyStreamTerminationAwaitingHandlingFinish() throws Exception {
		TestHarness harness = TestHarness.create();
		try (OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk()).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/stream");
			ResourceMethod method = createResourceMethod(HttpMethod.GET, "/stream", "download");
			MarshaledResponse response = MarshaledResponse.withStatusCode(200)
					.streamingResponseBody(StreamingResponseBody.fromWriter(responseStream -> {})).build();
			observer.didStartRequestHandling(ServerType.HTTP, request, method);
			var handle = new TestStreamingResponseHandle(request, method, response, Instant.now());
			observer.willWriteResponseStream(handle);
			observer.didTerminateResponseStream(handle,
					StreamTermination.with(StreamTerminationReason.COMPLETED, Duration.ZERO).build());
			Assertions.assertEquals(1, observer.getActiveSpanCount());
			Assertions.assertTrue(harness.spanExporter().getFinishedSpanItems().isEmpty());
			observer.close();
			observer.didFinishRequestHandling(ServerType.HTTP, request, method, response, Duration.ZERO, List.of());
			Assertions.assertEquals(0, observer.getActiveSpanCount());
			Assertions.assertEquals(1, harness.spanExporter().getFinishedSpanItems().size());
		} finally {
			harness.openTelemetrySdk().close();
		}
	}

	@Test
	public void closeDrainsActiveSpans() throws Exception {
		TestHarness harness = TestHarness.create();
		OpenTelemetryLifecycleObserver observer = OpenTelemetryLifecycleObserver
				.withOpenTelemetry(harness.openTelemetrySdk())
				.build();
		Request request = Request.fromPath(HttpMethod.GET, "/widgets/123");
		ResourceMethod resourceMethod = createResourceMethod(HttpMethod.GET, "/widgets/{id}", "widget");

		observer.didStartRequestHandling(ServerType.HTTP, request, resourceMethod);
		Assertions.assertEquals(Integer.valueOf(1), observer.getActiveSpanCount());

		observer.close();
		observer.close();

		SpanData span = onlySpan(harness);
		Assertions.assertNull(span.getAttributes().get(STREAM_TERMINATION_REASON_ATTRIBUTE_KEY));
		Assertions.assertEquals(Integer.valueOf(0), observer.getActiveSpanCount());
	}

	@Test
	public void closeStillEndsSseSpanWhenShutdownAttributeFails() throws Exception {
		var ended = new java.util.concurrent.atomic.AtomicInteger();
		io.opentelemetry.api.trace.Span span = (io.opentelemetry.api.trace.Span)
				java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
						new Class<?>[]{io.opentelemetry.api.trace.Span.class}, (proxy, method, args) -> {
					if (method.getName().equals("setAttribute")) throw new IllegalStateException("attribute unavailable");
					if (method.getName().equals("end")) { ended.incrementAndGet(); return null; }
					return proxy;
				});
		io.opentelemetry.api.trace.SpanBuilder builder = (io.opentelemetry.api.trace.SpanBuilder)
				java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
						new Class<?>[]{io.opentelemetry.api.trace.SpanBuilder.class}, (proxy, method, args) ->
							method.getName().equals("startSpan") ? span : proxy);
		try (var observer = OpenTelemetryLifecycleObserver.withTracer(name -> builder).build()) {
			Request request = Request.fromPath(HttpMethod.GET, "/events");
			ResourceMethod resource = createResourceMethod(HttpMethod.GET, "/events", "events");
			observer.didEstablishSseConnection(new TestSseConnection(request, resource, Instant.now()));
			Assertions.assertEquals(1, observer.getActiveSpanCount());
			observer.close();
			Assertions.assertEquals(0, observer.getActiveSpanCount());
			Assertions.assertEquals(1, ended.get());
		}
		Assertions.assertEquals(1, ended.get());
	}

	private static Request tracedRequest(@NonNull HttpMethod httpMethod,
																			 @NonNull String path) {
		return tracedRequest(httpMethod, path, TRACEPARENT);
	}

	private static Request tracedRequest(@NonNull HttpMethod httpMethod,
																			 @NonNull String path,
																			 @NonNull String traceparent) {
		return Request.withPath(httpMethod, path)
				.headers(Map.of("traceparent", List.of(traceparent)))
				.build();
	}

	private static ResourceMethod createResourceMethod(HttpMethod httpMethod,
																										 String route,
																										 String methodName) throws Exception {
		Method method = TestResources.class.getDeclaredMethod(methodName);
		return ResourceMethod.fromComponents(
				httpMethod,
				ResourcePathDeclaration.fromPath(route),
				method,
				false
		);
	}

	@NonNull
	private static SpanData onlySpan(@NonNull TestHarness harness) {
		requireNonNull(harness);

		List<SpanData> spans = harness.spanExporter().getFinishedSpanItems();
		Assertions.assertEquals(1, spans.size());
		return spans.get(0);
	}

	private record TestHarness(@NonNull InMemorySpanExporter spanExporter,
														 @NonNull OpenTelemetrySdk openTelemetrySdk,
														 @NonNull SdkTracerProvider sdkTracerProvider) {
		@NonNull
		static TestHarness create() {
			InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
			SdkTracerProvider sdkTracerProvider = SdkTracerProvider.builder()
					.addSpanProcessor(SimpleSpanProcessor.create(spanExporter))
					.build();
			OpenTelemetrySdk openTelemetrySdk = OpenTelemetrySdk.builder()
					.setTracerProvider(sdkTracerProvider)
					.build();

			return new TestHarness(spanExporter, openTelemetrySdk, sdkTracerProvider);
		}
	}

	private static final class TestResources {
		public static void widget() {
			// No-op
		}

		public static void download() {
			// No-op
		}

		public static void events() {
			// No-op
		}
	}

	private record TestStreamingResponseHandle(
			@NonNull Request request,
			@org.jspecify.annotations.Nullable ResourceMethod resourceMethod,
			@NonNull MarshaledResponse marshaledResponse,
			@NonNull Instant establishedAt
	) implements StreamingResponseHandle {
		private TestStreamingResponseHandle {
			requireNonNull(request);
			requireNonNull(marshaledResponse);
			requireNonNull(establishedAt);
		}

		@Override
		@NonNull
		public ServerType getServerType() {
			return ServerType.HTTP;
		}

		@Override
		@NonNull
		public Request getRequest() {
			return this.request;
		}

		@Override
		@NonNull
		public Optional<ResourceMethod> getResourceMethod() {
			return Optional.ofNullable(this.resourceMethod);
		}

		@Override
		@NonNull
		public MarshaledResponse getMarshaledResponse() {
			return this.marshaledResponse;
		}

		@Override
		@NonNull
		public Instant getEstablishedAt() {
			return this.establishedAt;
		}
	}

	private record TestSseConnection(
			@NonNull Request request,
			@NonNull ResourceMethod resourceMethod,
			@NonNull Instant establishedAt
	) implements SseConnection {
		private TestSseConnection {
			requireNonNull(request);
			requireNonNull(resourceMethod);
			requireNonNull(establishedAt);
		}

		@Override
		@NonNull
		public Request getRequest() {
			return this.request;
		}

		@Override
		@NonNull
		public ResourceMethod getResourceMethod() {
			return this.resourceMethod;
		}

		@Override
		@NonNull
		public Instant getEstablishedAt() {
			return this.establishedAt;
		}

		@Override
		@NonNull
		public Optional<Object> getClientContext() {
			return Optional.empty();
		}
	}

}
