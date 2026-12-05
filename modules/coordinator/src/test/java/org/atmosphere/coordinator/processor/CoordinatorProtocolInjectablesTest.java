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
package org.atmosphere.coordinator.processor;

import org.atmosphere.a2a.runtime.A2aHandler;
import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.agui.runtime.AgUiHandler;
import org.atmosphere.agui.runtime.RunContext;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.ai.state.AgentState;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code @Coordinator}'s {@code @Prompt} method that declares the injectables
 * its web path binds ({@link AgentState}, the application's
 * {@link AgentDirectory}, the turn's {@link AgentFleet}) answers over A2A and
 * AG-UI. Both bridges used to bind only the message, the session and the fleet,
 * leaving every other parameter {@code null} (Mode Parity, Invariant #7).
 */
class CoordinatorProtocolInjectablesTest {

    static final List<Object> SEEN = new CopyOnWriteArrayList<>();

    @Agent(name = "injectables-worker")
    public static class Worker {
    }

    @Coordinator(name = "injectables-coordinator")
    @Fleet(@AgentRef(type = Worker.class))
    @AgentScope(unrestricted = true, justification = "Test coordinator")
    public static class InjectablesCoordinator {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentFleet fleet,
                             AgentState state, AgentDirectory directory) {
            SEEN.add(fleet);
            SEEN.add(state);
            SEEN.add(directory);
            session.send("coordinated: " + message);
            session.complete();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void anA2aTurnGetsThePromptMethodsInjectables() throws Exception {
        SEEN.clear();
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new CoordinatorProcessor().handle(framework, (Class) InjectablesCoordinator.class);
            var a2a = assertInstanceOf(A2aHandler.class,
                    handler(framework, "/atmosphere/agent/injectables-coordinator/a2a"));

            var response = a2a.dispatchLocal("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m\",\"role\":\"ROLE_USER\","
                    + "\"parts\":[{\"text\":\"plan it\"}]}}}");

            assertTrue(response.contains("coordinated: plan it"), response);
            assertInjected(framework);
        } finally {
            framework.destroy();
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"}) // Processor.handle takes Class<Object>
    void anAgUiTurnGetsThePromptMethodsInjectables() throws Exception {
        SEEN.clear();
        var framework = new AtmosphereFramework();
        framework.init();
        try {
            new CoordinatorProcessor().handle(framework, (Class) InjectablesCoordinator.class);
            var agUi = assertInstanceOf(AgUiHandler.class,
                    handler(framework, "/atmosphere/agent/injectables-coordinator/agui"));
            var session = new RecordingSession();

            onAction(agUi, new RunContext("thread-1", "run-1",
                    List.of(Map.<String, Object>of("role", "user", "content", "plan it")),
                    Map.of(), Map.of(), List.of()), session);

            assertNull(session.error, () -> "the AG-UI turn failed: " + session.error);
            assertEquals("coordinated: plan it", session.sent.toString());
            assertInjected(framework);
        } finally {
            framework.destroy();
        }
    }

    private static void assertInjected(AtmosphereFramework framework) {
        assertEquals(3, SEEN.size(), "the @Prompt method ran once, with its injectables");
        assertInstanceOf(AgentFleet.class, SEEN.get(0), "the turn's fleet reaches the method");
        @SuppressWarnings("unchecked") // the processor publishes Map<String, AgentFleet> under this key
        var fleets = (java.util.Map<String, AgentFleet>) framework.getAtmosphereConfig().properties()
                .get("org.atmosphere.coordinator.fleets");
        var registered = fleets.get("injectables-coordinator");
        assertTrue(registered != null, "the coordinator's fleet is registered");
        assertNotSame(registered, SEEN.get(0), "the method gets the fleet bound to its turn, not the shared one");
        assertInstanceOf(AgentState.class, SEEN.get(1), "the coordinator's state reaches the turn");
        assertSame(AgentDirectory.of(framework.getAtmosphereConfig()), SEEN.get(2),
                "the @Prompt method gets its application's directory");
    }

    private static AtmosphereHandler handler(AtmosphereFramework framework, String path) {
        var wrapper = framework.getAtmosphereHandlers().get(path);
        assertTrue(wrapper != null, () -> path + " not registered: " + framework.getAtmosphereHandlers().keySet());
        return wrapper.atmosphereHandler();
    }

    /** Runs the AG-UI action the handler dispatches to, as AgUiHandler does. */
    private static void onAction(AgUiHandler handler, RunContext context, StreamingSession session)
            throws Exception {
        var endpoint = AgUiHandler.class.getDeclaredField("endpoint");
        endpoint.setAccessible(true);
        var action = AgUiHandler.class.getDeclaredField("actionMethod");
        action.setAccessible(true);
        ((Method) action.get(handler)).invoke(endpoint.get(handler), context, session);
    }

    private static final class RecordingSession implements StreamingSession {
        final StringBuilder sent = new StringBuilder();
        volatile Throwable error;
        volatile boolean closed;

        @Override public String sessionId() { return "thread-1"; }
        @Override public void send(String text) { sent.append(text); }
        @Override public void sendMetadata(String key, Object value) { }
        @Override public void progress(String message) { }
        @Override public void complete() { closed = true; }
        @Override public void complete(String summary) { closed = true; }
        @Override public void error(Throwable t) { error = t; closed = true; }
        @Override public boolean isClosed() { return closed; }
    }
}
