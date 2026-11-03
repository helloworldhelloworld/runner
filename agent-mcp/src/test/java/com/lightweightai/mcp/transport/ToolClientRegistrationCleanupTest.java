package com.lightweightai.mcp.transport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lightweightai.kernel.llm.ToolCall;
import com.lightweightai.kernel.llm.ToolResult;
import com.lightweightai.mcp.McpToolClient;
import com.lightweightai.mcp.ToolClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises both ToolClient registration entry points through the real MCP SDK and a real
 * WebSocket connection. Only the remote peer is fake; failed registrations must release their
 * own scheduler before returning, without closing an already registered client.
 */
@DisplayName("ToolClient releases newly created MCP clients when registration fails")
class ToolClientRegistrationCleanupTest {

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    @ParameterizedTest(name = "{0}: {1} failure releases the unregistered client")
    @MethodSource("registrationFailures")
    void failedRegistrationReleasesResourcesImmediately(Registration registration, Failure failure)
            throws Exception {
        try (Peer peer = new Peer(failure);
             RegistrationTarget target = new RegistrationTarget(registration)) {
            RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> target.add("failing", peer.transport));

            // Inspect at the return boundary: no await, retry or sleep can hide deferred cleanup.
            peer.assertClosedAfterFailure();
            assertOriginalFailure(thrown, failure);
            ToolClient client = target.client();
            assertAll(
                () -> assertTrue(client.getMcpClients().isEmpty(),
                    "The failed client must not be added to ToolClient's managed clients"),
                () -> assertEquals(0, client.getToolRegistry().enabledCount(),
                    "No tools were successfully discovered or registered"));
        }
    }

    @ParameterizedTest(name = "{0}: {1} failure leaves an existing client usable")
    @MethodSource("registrationFailures")
    void failedAdditionDoesNotCloseExistingClient(Registration registration, Failure failure)
            throws Exception {
        try (Peer healthy = new Peer(null);
             Peer failing = new Peer(failure);
             RegistrationTarget target = new RegistrationTarget(registration)) {
            target.add("healthy", healthy.transport);

            RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> target.add("failing", failing.transport));

            failing.assertClosedAfterFailure();
            assertOriginalFailure(thrown, failure);
            assertAll(
                () -> assertFalse(healthy.scheduler().isShutdown(),
                    "Failure cleanup must affect only the newly created client"),
                () -> assertTrue(healthy.transport.isConnected(),
                    "The previously registered connection must remain open"));

            ToolClient client = target.client();
            assertEquals(List.of("healthy"), client.getMcpClients().stream()
                .map(McpToolClient::getServerName).toList());
            assertTrue(client.getToolRegistry().has("echo"));

            ToolResult result = client.getToolExecutor().executeToolCall(
                new ToolCall("after-failed-add", "echo", Map.of("message", "still-usable")));

            assertAll(
                () -> assertFalse(result.isError(), result.getContent()),
                () -> assertEquals("echo:still-usable", result.getContent(),
                    "The existing tool must complete a real tools/call round trip"),
                () -> assertEquals("still-usable", healthy.lastCallMessage.get(),
                    "The remote peer must receive the tool argument after the failed addition"));
        }
    }

    private static Stream<Arguments> registrationFailures() {
        return Arrays.stream(Registration.values())
            .flatMap(registration -> Arrays.stream(Failure.values())
                .map(failure -> Arguments.of(registration, failure)));
    }

    private static void assertOriginalFailure(Throwable thrown, Failure failure) {
        for (Throwable cause = thrown; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(failure.message)) {
                return;
            }
        }
        throw new AssertionError("Original JSON-RPC error must remain in the cause chain: "
            + failure.message, thrown);
    }

    private enum Registration {
        RUNTIME, BUILDER
    }

    private enum Failure {
        INITIALIZE("initialize", "initialize rejected by registration test peer"),
        TOOL_DISCOVERY("tools/list", "tools/list rejected by registration test peer");

        private final String method;
        private final String message;

        Failure(String method, String message) {
            this.method = method;
            this.message = message;
        }
    }

    /** Uses the builder normally: additions first, build only after the attempted additions. */
    private static final class RegistrationTarget implements AutoCloseable {
        private final Registration registration;
        private final ToolClient.Builder builder = ToolClient.create();
        private ToolClient client;

        private RegistrationTarget(Registration registration) {
            this.registration = registration;
            if (registration == Registration.RUNTIME) {
                client = builder.build();
            }
        }

        private void add(String name, WebSocketMcpClientTransport transport) {
            if (registration == Registration.RUNTIME) {
                client.addMcpServer(name, transport, REQUEST_TIMEOUT);
            } else {
                builder.addMcpServer(name, transport, REQUEST_TIMEOUT);
            }
        }

        private ToolClient client() {
            if (client == null) {
                client = builder.build();
            }
            return client;
        }

        @Override
        public void close() {
            client().close();
        }
    }

    private static final class Peer implements AutoCloseable {
        private static final ObjectMapper JSON = new ObjectMapper();

        private final MiniWebSocketServer server;
        private final WebSocketMcpClientTransport transport;
        private final AtomicReference<ScheduledFuture<?>> pingBeforeFailure = new AtomicReference<>();
        private final AtomicReference<String> lastCallMessage = new AtomicReference<>();

        private Peer(Failure failure) throws IOException {
            server = new MiniWebSocketServer();
            // Enable a real periodic task, but its first tick need not fire for lifecycle assertions.
            transport = WebSocketMcpClientTransport.builder(server.url("/mcp"))
                .pingInterval(Duration.ofMinutes(1))
                .build();
            server.onMessage(raw -> answer(raw, failure));
        }

        private void answer(String raw, Failure failure) {
            try {
                JsonNode request = JSON.readTree(raw);
                if (!request.has("id")) {
                    return; // notifications/initialized has no JSON-RPC response.
                }
                String method = request.path("method").asText();
                if (failure != null && failure.method.equals(method)) {
                    // Capture the live future before sending the failure; close() clears its field.
                    pingBeforeFailure.set(pingTask());
                    server.sendText(JSON.writeValueAsString(Map.of(
                        "jsonrpc", "2.0", "id", request.get("id"),
                        "error", Map.of("code", -32603, "message", failure.message))));
                    return;
                }

                Object result = switch (method) {
                    case "initialize" -> Map.of(
                        "protocolVersion", request.path("params").path("protocolVersion").asText(),
                        "capabilities", Map.of("tools", Map.of("listChanged", true)),
                        "serverInfo", Map.of("name", "registration-test-peer", "version", "1.0"));
                    case "tools/list" -> Map.of("tools", List.of(Map.of(
                        "name", "echo", "description", "Echo the supplied message",
                        "inputSchema", Map.of("type", "object", "properties", Map.of(
                            "message", Map.of("type", "string"))))));
                    case "tools/call" -> {
                        String message = request.path("params").path("arguments").path("message").asText();
                        lastCallMessage.set(message);
                        yield Map.of("isError", false, "content", List.of(
                            Map.of("type", "text", "text", "echo:" + message)));
                    }
                    default -> throw new AssertionError("Unexpected MCP method: " + method);
                };
                server.sendText(JSON.writeValueAsString(Map.of(
                    "jsonrpc", "2.0", "id", request.get("id"), "result", result)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private void assertClosedAfterFailure() {
            ScheduledFuture<?> scheduledPing = pingBeforeFailure.get();
            assertNotNull(scheduledPing, "The fake peer must fail after the real ping task is created");
            assertAll(
                () -> assertTrue(scheduler().isShutdown(),
                    "addMcpServer must shut down the failed client's scheduler before throwing"),
                () -> assertTrue(scheduledPing.isCancelled(),
                    "The ping task captured before the failure must be cancelled"),
                () -> assertNull(pingTask(), "The failed transport must release its ping task"),
                () -> assertFalse(transport.isConnected(), "The failed transport must be closed"));
        }

        private ScheduledExecutorService scheduler() {
            return (ScheduledExecutorService) transportField("scheduler");
        }

        private ScheduledFuture<?> pingTask() {
            return (ScheduledFuture<?>) transportField("pingTask");
        }

        private Object transportField(String name) {
            try {
                Field field = WebSocketMcpClientTransport.class.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(transport);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("Unable to inspect transport resource: " + name, e);
            }
        }

        @Override
        public void close() {
            try {
                // Test teardown only, after all assertions; also cleans resources in the red run.
                transport.closeGracefully().block(Duration.ofSeconds(2));
            } finally {
                server.close();
            }
        }
    }
}
