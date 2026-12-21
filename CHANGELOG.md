# Changelog

## 2.1.1 (2026-12-20)

- The tracing observer removes at most 16 stale request markers per completion. This spreads cleanup across callbacks after a large garbage collection while preserving the markers that prevent duplicate spans.
- The observer skips this tracking when HTTP request spans or streaming response spans are disabled. Closing the observer releases its cleanup queue.

This patch preserves the 2.1.0 public API, telemetry names and attributes, and the Java 21 and Soklet 4.0.0 minimums. Applications on 2.1.0 can update just the adapter.

## 2.1.0

- Added application span scopes through `requestInterceptor()`, `requestInterceptor(delegate)` and `openMcpRequestScope(context)`.
- Under `SEMCONV`, HEAD responses record zero bytes. The built-in Soklet 4.1 and later transports also supply the encoded length of finite responses, including dynamic compression.

## 2.0.0

- Adopted Java 21 and Soklet 4.0.0. For Soklet 3.5.1, use adapter 1.3.1.
- Standardized `soklet.server.type` across metrics and spans. Change HTTP metric filters from `standard_http` to `http` and SSE span filters from `server_sent_event` to `sse`.
- MCP spans use `rpc.system.name` and the registered path in `soklet.mcp.endpoint`. Update protocol error queries from the numeric `rpc.jsonrpc.error_code` to the decimal string `rpc.response.status_code`.
- Replaced session tracing with admitted MCP request spans. Custom SSE broadcast callbacks use `Integer` for attempted, enqueued and dropped counts.
