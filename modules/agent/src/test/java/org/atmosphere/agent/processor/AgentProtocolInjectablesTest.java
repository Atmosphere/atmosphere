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
package org.atmosphere.agent.processor;

import org.atmosphere.a2a.runtime.A2aHandler;
import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.agui.runtime.AgUiHandler;
import org.atmosphere.agui.runtime.RunContext;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AgentScope;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.identity.AgentIdentity;
import org.atmosphere.ai.invoke.AgentDirectory;
import org.atmosphere.ai.state.AgentState;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code @Agent}'s {@code @Prompt} method that declares its framework
 * injectables (here {@link AgentState}, {@link AgentIdentity} and the
 * application's {@link AgentDirectory}) answers over A2A and AG-UI as it does
 * on the web path and in-process. Both bridges used to invoke the method with
 * no injectables, so such a method failed there with an unsupported-parameter
 * error (Mode Parity, Invariant #7).
 */
class AgentProtocolInjectablesTest {

    static final List<Object> SEEN = new CopyOnWriteArrayList<>();

    @Agent(name = "injectables-support", description = "Answers support tickets")
    @AgentScope(unrestricted = true, justification = "Test agent")
    public static class SupportAgent {
        @Prompt
        public void onPrompt(String message, StreamingSession session, AgentState state,
                             AgentIdentity identity, AgentDirectory directory) {
            SEEN.add(state);
            SEEN.add(identity);
            SEEN.add(directory);
            session.send("answered: " + message);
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
            new AgentProcessor().handle(framework, (Class) SupportAgent.class);
            var a2a = assertInstanceOf(A2aHandler.class,
                    handler(framework, "/atmosphere/agent/injectables-support/a2a"));

            var response = a2a.dispatchLocal("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"SendMessage\","
                    + "\"params\":{\"message\":{\"messageId\":\"m\",\"role\":\"ROLE_USER\","
                    + "\"parts\":[{\"text\":\"my invoice is wrong\"}]}}}");

            assertTrue(response.contains("answered: my invoice is wrong"), response);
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
            new AgentProcessor().handle(framework, (Class) SupportAgent.class);
            var agUi = assertInstanceOf(AgUiHandler.class,
                    handler(framework, "/atmosphere/agent/injectables-support/agui"));
            var session = new RecordingSession();

            onAction(agUi, new RunContext("thread-1", "run-1",
                    List.of(Map.<String, Object>of("role", "user", "content", "my invoice is wrong")),
                    Map.of(), Map.of(), List.of()), session);

            assertNull(session.error, () -> "the AG-UI turn failed: " + session.error);
            assertEquals("answered: my invoice is wrong", session.sent.toString());
            assertInjected(framework);
        } finally {
            framework.destroy();
        }
    }

    private static void assertInjected(AtmosphereFramework framework) {
        assertEquals(3, SEEN.size(), "the @Prompt method ran once, with its injectables");
        assertInstanceOf(AgentState.class, SEEN.get(0), "the agent's state reaches the turn");
        assertInstanceOf(AgentIdentity.class, SEEN.get(1), "the agent's identity reaches the turn");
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
