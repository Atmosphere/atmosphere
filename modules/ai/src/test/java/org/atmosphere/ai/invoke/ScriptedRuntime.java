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
package org.atmosphere.ai.invoke;

import org.atmosphere.ai.AgentExecutionContext;
import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiGuardrail;
import org.atmosphere.ai.AiMetrics;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.TokenUsage;
import org.atmosphere.ai.tool.ToolRegistry;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/** A runtime whose turn is a script, and pipelines over it, for the in-process tests. */
final class ScriptedRuntime implements AgentRuntime {

    final BiConsumer<AgentExecutionContext, StreamingSession> script;
    final AtomicInteger nativeCancels = new AtomicInteger();
    final CountDownLatch started = new CountDownLatch(1);
    volatile AgentExecutionContext lastContext;
    private final boolean holds;

    private ScriptedRuntime(BiConsumer<AgentExecutionContext, StreamingSession> script, boolean holds) {
        this.script = script;
        this.holds = holds;
    }

    /** Runs {@code script} to the end of the turn. */
    static ScriptedRuntime of(BiConsumer<AgentExecutionContext, StreamingSession> script) {
        return new ScriptedRuntime(script, false);
    }

    /** Streams one chunk, then holds the turn open until it is cancelled. */
    static ScriptedRuntime holding() {
        return new ScriptedRuntime((context, session) -> session.send("partial"), true);
    }

    /** Streams {@code chunks}, reports usage and completes. */
    static ScriptedRuntime answering(String... chunks) {
        return of((context, session) -> {
            for (var chunk : chunks) {
                session.send(chunk);
            }
            session.usage(TokenUsage.of(7, 3, 10));
            session.complete();
        });
    }

    @Override public String name() { return "scripted"; }
    @Override public boolean isAvailable() { return true; }
    @Override public int priority() { return 0; }
    @Override public void configure(AiConfig.LlmSettings settings) { }

    @Override
    public Set<AiCapability> capabilities() {
        return Set.of(AiCapability.TEXT_STREAMING, AiCapability.TOOL_CALLING);
    }

    @Override
    public void execute(AgentExecutionContext context, StreamingSession session) {
        lastContext = context;
        started.countDown();
        script.accept(context, session);
    }

    @Override
    public ExecutionHandle executeWithHandle(AgentExecutionContext context, StreamingSession session) {
        if (!holds) {
            execute(context, session);
            var done = new ExecutionHandle.Settable(null);
            done.complete();
            return done;
        }
        var handle = new ExecutionHandle.Settable(() -> {
            nativeCancels.incrementAndGet();
            session.complete();
        });
        lastContext = context;
        script.accept(context, session);
        started.countDown();
        return handle;
    }

    AiPipeline pipeline() {
        return pipeline(null, List.of(), null);
    }

    AiPipeline pipeline(ToolRegistry tools, List<AiGuardrail> guardrails, Class<?> responseType) {
        return new AiPipeline(this, "sys", "model", null, tools, guardrails, List.of(), AiMetrics.NOOP,
                responseType);
    }

    static List<AiEvent> drain(AiEventCursor<?> cursor) throws InterruptedException {
        var events = new java.util.ArrayList<AiEvent>();
        while (!cursor.finished()) {
            events.add(cursor.next());
        }
        return events;
    }
}
