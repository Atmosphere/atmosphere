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
package org.atmosphere.cpr;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Several broadcasters, each with its own threads, write to one HTTP response. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class ConcurrentResponseWritesTest {

    /** As a container's: it takes one thread at a time. */
    private static final class Native extends ServletOutputStream {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final AtomicBoolean busy = new AtomicBoolean();
        final AtomicInteger overlaps = new AtomicInteger();
        volatile boolean broken;

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b});
        }

        @Override
        public void write(byte[] bytes) throws IOException {
            enter();
            try {
                if (broken) {
                    throw new IOException("Broken pipe");
                }
                Thread.yield();
                written.write(bytes);
            } finally {
                busy.set(false);
            }
        }

        void enter() {
            if (!busy.compareAndSet(false, true)) {
                overlaps.incrementAndGet();
            }
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener listener) {
        }
    }

    private final Native stream = new Native();
    private final AtmosphereResourceImpl resource = mock(AtmosphereResourceImpl.class);
    private AtmosphereResponse response;

    @BeforeEach
    void setUp() throws Exception {
        var container = mock(HttpServletResponse.class);
        when(container.getOutputStream()).thenReturn(stream);
        when(container.getCharacterEncoding()).thenReturn("UTF-8");
        doAnswer(call -> {
            stream.enter();
            Thread.yield();
            stream.busy.set(false);
            return null;
        }).when(container).flushBuffer();
        when(resource.uuid()).thenReturn("one");
        var request = AtmosphereRequestImpl.newInstance();
        request.setAttribute(FrameworkConfig.ATMOSPHERE_RESOURCE, resource);
        response = new AtmosphereResponseImpl(container, null, request, false);
        response.asyncIOWriter(new AtmosphereInterceptorWriter().interceptor(new AsyncIOInterceptorAdapter() {
            @Override
            public void prePayload(AtmosphereResponse to, byte[] data, int offset, int length) {
                to.write("[".getBytes(StandardCharsets.UTF_8), true);
            }

            @Override
            public void postPayload(AtmosphereResponse to, byte[] data, int offset, int length) {
                to.write("]".getBytes(StandardCharsets.UTF_8), true);
            }
        }));
    }

    @Test
    void framesAreWrittenWholeAndOneAtATime() throws Exception {
        var writers = new Thread[8];
        for (var i = 0; i < writers.length; i++) {
            var payload = String.valueOf((char) ('a' + i)).repeat(5).getBytes(StandardCharsets.UTF_8);
            writers[i] = Thread.ofPlatform().start(() -> {
                for (var n = 0; n < 200; n++) {
                    response.write(payload);
                    try {
                        response.flushBuffer();
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
            });
        }
        for (var writer : writers) {
            writer.join();
        }
        var frames = stream.written.toString(StandardCharsets.UTF_8);
        assertEquals("", frames.replaceAll("\\[([a-h])\\1{4}]", ""), "each payload in its own frame");
        assertEquals(8 * 200 * 7, frames.length());
        assertEquals(0, stream.overlaps.get());
    }

    /** What is told of a failed write runs application code, which may wait for another writer. */
    @Test
    void aFailedWriteIsToldOnceTheResponseIsFree() throws Exception {
        var told = new AtomicInteger();
        var free = new AtomicBoolean();
        doAnswer(call -> {
            told.incrementAndGet();
            stream.broken = false;
            var other = Thread.ofPlatform().start(() -> response.write("other".getBytes(StandardCharsets.UTF_8)));
            free.set(other.join(java.time.Duration.ofSeconds(5)));
            return null;
        }).when(resource).notifyListeners(any());
        stream.broken = true;
        var failed = false;
        try {
            response.write("lost".getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            failed = true;
        }
        assertTrue(failed, "the caller is told");
        assertEquals(1, told.get(), "the listeners are, once");
        assertTrue(free.get(), "another thread could write meanwhile");
        assertFalse(stream.busy.get());
    }
}
