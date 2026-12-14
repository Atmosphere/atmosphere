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
package org.atmosphere.ai.human;

import org.atmosphere.ai.AgentRuntime;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiStreamingSession;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A turn whose desk asks, with what it emitted, for the human desk tests. */
final class HumanDeskTestSupport {

    private HumanDeskTestSupport() {
    }

    /** One {@code @AiEndpoint}-style turn: an {@link AiStreamingSession} on connection {@code uuid}. */
    static final class Turn implements AutoCloseable {
        final String uuid;
        final AtmosphereResource resource;
        final AiStreamingSession session;
        final BlockingQueue<AiEvent> events = new LinkedBlockingQueue<>();

        Turn(String uuid, String principal) {
            this.uuid = uuid;
            resource = mock(AtmosphereResource.class);
            when(resource.uuid()).thenReturn(uuid);
            when(resource.getRequest()).thenReturn(mock(AtmosphereRequest.class));
            var delegate = mock(StreamingSession.class);
            when(delegate.sessionId()).thenReturn("session-" + uuid + "-" + java.util.UUID.randomUUID());
            doAnswer(invocation -> {
                events.add(invocation.getArgument(0));
                return null;
            }).when(delegate).emit(any());
            session = new AiStreamingSession(delegate, mock(AgentRuntime.class), "sys", null, List.of(), resource);
            if (principal != null) {
                session.setRunPrincipal(principal);
            }
            AiStreamingSession.registerActive(session);
        }

        /** The next question this turn showed its client. */
        AiEvent.HumanInputRequired nextQuestion() throws InterruptedException {
            while (true) {
                var event = events.poll(10, TimeUnit.SECONDS);
                assertNotNull(event, "the turn must have shown its question");
                if (event instanceof AiEvent.HumanInputRequired question) {
                    return question;
                }
            }
        }

        /** Whether this turn showed a question within {@code millis}. */
        boolean showedQuestionWithin(long millis) throws InterruptedException {
            var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (System.nanoTime() < deadline) {
                var event = events.poll(10, TimeUnit.MILLISECONDS);
                if (event instanceof AiEvent.HumanInputRequired) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public void close() {
            AiStreamingSession.removeAllForResource(uuid);
        }
    }

    /** Run {@code ask} on a virtual thread of its own, as a {@code @Prompt} body would. */
    static <T> Asking<T> asking(Supplier<HumanAnswer<T>> ask) {
        var result = new CompletableFuture<HumanAnswer<T>>();
        var thread = Thread.ofVirtual().start(() -> {
            try {
                result.complete(ask.get());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        return new Asking<>(thread, result);
    }

    record Asking<T>(Thread thread, CompletableFuture<HumanAnswer<T>> answer) {
        HumanAnswer<T> await() throws Exception {
            return answer.get(10, TimeUnit.SECONDS);
        }
    }

    static String respond(String requestId, String json) {
        return "/__approval/" + requestId + "/respond " + json;
    }

    static String deny(String requestId, String reason) {
        return "/__approval/" + requestId + "/deny" + (reason == null ? "" : " " + reason);
    }
}
