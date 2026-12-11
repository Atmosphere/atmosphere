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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiEndpoint;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.tool.ToolScopes;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * An endpoint whose first run dies before its first model call: its
 * {@code @Prompt} body blocks, the way a process that crashed leaves the run.
 * Every later invocation of the body streams the prompt through the runtime.
 * Each invocation is recorded, with the run id and the durable scope its
 * session carried.
 */
@AiEndpoint(path = DurableEndpointHarness.PATH)
final class CrashOnceEndpoint {

    /**
     * One invocation of the body: its run, its scope, the message it got, the
     * conversation its tools are scoped to and the agent filesystem they got.
     */
    record Invocation(String runId, DurableRunContext scope, String message, String toolConversation,
                      Object fileSystem) {
    }

    static final List<Invocation> INVOCATIONS = new CopyOnWriteArrayList<>();
    private static volatile CountDownLatch crashed = new CountDownLatch(1);
    private static volatile CountDownLatch released = new CountDownLatch(1);
    /** Whether the body, invoked again, fails instead of streaming. */
    static volatile boolean failAgain;
    /** When set, the body invoked again waits for it before it streams. */
    static volatile CountDownLatch holdAgain;

    /** Forget earlier invocations and hold the next first one. */
    static void reset() {
        released.countDown();
        INVOCATIONS.clear();
        failAgain = false;
        if (holdAgain != null) {
            holdAgain.countDown();
        }
        holdAgain = null;
        crashed = new CountDownLatch(1);
        released = new CountDownLatch(1);
    }

    /** Waits for the first invocation to have started, and returns its run id. */
    static String awaitCrash() throws InterruptedException {
        if (!crashed.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("the first run never started");
        }
        return INVOCATIONS.get(0).runId();
    }

    /** Lets the blocked first invocation return: test teardown. */
    static void release() {
        released.countDown();
        var hold = holdAgain;
        if (hold != null) {
            hold.countDown();
        }
    }

    @Prompt
    public void onPrompt(String message, StreamingSession session) throws InterruptedException {
        INVOCATIONS.add(new Invocation(session.runId().orElseThrow(), DurableRunContext.of(session), message,
                ToolScopes.conversationId(session.injectables()),
                session.injectables().get(org.atmosphere.ai.fs.AgentFileSystem.class)));
        if (INVOCATIONS.size() == 1) {
            crashed.countDown();
            released.await(30, TimeUnit.SECONDS);
            return;
        }
        if (failAgain) {
            throw new IllegalStateException("the body failed again");
        }
        var hold = holdAgain;
        if (hold != null) {
            hold.await(30, TimeUnit.SECONDS);
        }
        session.stream(message);
    }
}
