/*
 * Copyright 2008-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.atmosphere.mcp;

import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import org.atmosphere.cpr.AsyncIOWriter;
import org.atmosphere.cpr.AsyncIOWriterAdapter;
import org.atmosphere.cpr.AsyncSupport;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResourceEventImpl;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponse;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.mcp.annotation.McpTool;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpHandler;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Over WebSocket, each connection carries its own MCP session: a task created
 * on one socket is visible only on that socket.
 */
class McpTaskWebSocketOwnershipTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private AtmosphereFramework framework;
    private McpHandler handler;

    public static class ReportServer {
        @McpTool(name = "report", description = "Returns a private report")
        public String report() {
            return "private-report";
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        framework = new AtmosphereFramework();
        framework.setAsyncSupport(Mockito.mock(AsyncSupport.class));
        framework.init(new ServletConfig() {
            @Override
            public String getServletName() {
                return "mcp-ws-tasks";
            }

            @Override
            public ServletContext getServletContext() {
                return Mockito.mock(ServletContext.class);
            }

            @Override
            public String getInitParameter(String name) {
                return null;
            }

            @Override
            public Enumeration<String> getInitParameterNames() {
                return null;
            }
        });
        var registry = new McpRegistry();
        registry.scan(new ReportServer());
        handler = new McpHandler(new McpProtocolHandler("test-server", "1.0.0", registry,
                framework.getAtmosphereConfig()));
    }

    @AfterEach
    void tearDown() {
        handler.protocolHandler().taskManager().shutdown();
        handler.destroy();
        framework.destroy();
    }

    @Test
    void aTaskIsVisibleOnlyOnTheSocketThatCreatedIt() throws Exception {
        var alice = new Socket();
        var bob = new Socket();
        alice.handshake();
        bob.handshake();

        // tools/call runs off the socket thread once the socket is its session's stream.
        alice.send(request(10, "tools/call", Map.of("name", "report", "task", Map.of())));
        var created = alice.awaitAnswer(10);
        assertNotNull(created.get("result"), "task created on alice's socket: " + created);
        var taskId = created.get("result").get("task").get("taskId").stringValue();

        var bobList = bob.call(11, "tasks/list", Map.of());
        for (var task : bobList.get("result").get("tasks")) {
            assertFalse(taskId.equals(task.get("taskId").stringValue()),
                    "bob's socket does not list alice's task: " + bobList);
        }
        for (var method : List.of("tasks/get", "tasks/result", "tasks/cancel")) {
            var foreign = bob.call(12, method, Map.of("taskId", taskId)).get("error");
            var unknown = bob.call(12, method, Map.of("taskId", UUID.randomUUID().toString())).get("error");
            assertNotNull(foreign, method + " on bob's socket must refuse alice's task");
            assertEquals(unknown, foreign, method + " must answer as for an unknown task id");
        }

        var aliceList = alice.call(13, "tasks/list", Map.of()).get("result").get("tasks");
        assertEquals(1, aliceList.size(), "alice lists her task: " + aliceList);
        var result = alice.call(14, "tasks/result", Map.of("taskId", taskId));
        assertEquals("private-report", result.get("result").get("content").get(0).get("text").stringValue(),
                "alice reads her task's result: " + result);
    }

    private String request(int id, String method, Map<String, Object> params) throws Exception {
        return mapper.writeValueAsString(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params));
    }

    /** One WebSocket connection to the handler, recording every frame written to it. */
    private final class Socket {
        private final List<String> frames = new CopyOnWriteArrayList<>();
        private final AtmosphereResourceImpl resource = new AtmosphereResourceImpl();

        Socket() {
            var request = new AtmosphereRequestImpl.Builder()
                    .method("GET")
                    .pathInfo("/mcp")
                    .inputStream(new ByteArrayInputStream(new byte[0]))
                    .build();
            request.header(HeaderConfig.X_ATMOSPHERE_TRANSPORT, "websocket");
            var response = new AtmosphereResponseImpl.Builder()
                    .request(request)
                    .writeHeader(false)
                    .asyncIOWriter(new FrameCapture(frames))
                    .build();
            resource.initialize(framework.getAtmosphereConfig(),
                    framework.getBroadcasterFactory().get(),
                    request, response, Mockito.mock(AsyncSupport.class), handler);
            request.setAttribute(FrameworkConfig.ATMOSPHERE_RESOURCE, resource);
        }

        void handshake() throws Exception {
            send(request(1, "initialize", Map.of("protocolVersion", "2025-11-25",
                    "capabilities", Map.of(), "clientInfo", Map.of("name", "ws", "version", "1"))));
            awaitAnswer(1);
            send(mapper.writeValueAsString(Map.of("jsonrpc", "2.0", "method", "notifications/initialized")));
        }

        void send(String message) throws Exception {
            handler.onStateChange(new AtmosphereResourceEventImpl(resource).setMessage(message));
        }

        JsonNode call(int id, String method, Map<String, Object> params) throws Exception {
            frames.clear();
            send(request(id, method, params));
            return awaitAnswer(id);
        }

        JsonNode awaitAnswer(int id) throws Exception {
            for (int i = 0; i < 250; i++) {
                for (var frame : new ArrayList<>(frames)) {
                    var node = mapper.readTree(frame);
                    if (node.has("id") && node.get("id").asInt() == id) {
                        frames.remove(frame);
                        return node;
                    }
                }
                Thread.sleep(20);
            }
            fail("no answer to request " + id + "; frames: " + frames);
            return null;
        }
    }

    private static final class FrameCapture extends AsyncIOWriterAdapter {
        private final List<String> frames;

        FrameCapture(List<String> frames) {
            this.frames = frames;
        }

        @Override
        public AsyncIOWriter write(AtmosphereResponse r, String data) {
            frames.add(data);
            return this;
        }

        @Override
        public AsyncIOWriter write(AtmosphereResponse r, byte[] data) {
            frames.add(new String(data, StandardCharsets.UTF_8));
            return this;
        }

        @Override
        public AsyncIOWriter write(AtmosphereResponse r, byte[] data, int offset, int length) {
            frames.add(new String(data, offset, length, StandardCharsets.UTF_8));
            return this;
        }
    }
}
