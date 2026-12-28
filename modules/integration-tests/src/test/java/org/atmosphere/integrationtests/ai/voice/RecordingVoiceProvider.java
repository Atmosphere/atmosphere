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
package org.atmosphere.integrationtests.ai.voice;

import org.atmosphere.ai.voice.RealtimeVoiceProvider;
import org.atmosphere.ai.voice.VoiceCallbacks;
import org.atmosphere.ai.voice.VoiceConnection;
import org.atmosphere.ai.voice.VoiceSessionConfig;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Records each session opened, what it was sent and whether it was closed. Off unless a test turns it on. */
public class RecordingVoiceProvider implements RealtimeVoiceProvider {

    static final List<Session> SESSIONS = new CopyOnWriteArrayList<>();
    static volatile boolean available;

    static final class Session implements VoiceConnection {
        final List<String> texts = new CopyOnWriteArrayList<>();
        volatile boolean closed;

        @Override
        public void sendAudio(byte[] audioChunk) {
        }

        @Override
        public void sendText(String text) {
            texts.add(text);
        }

        @Override
        public void commitInput() {
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Override
    public String name() {
        return "recording";
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    @Override
    public VoiceConnection connect(VoiceSessionConfig config, VoiceCallbacks callbacks) {
        var session = new Session();
        SESSIONS.add(session);
        return session;
    }
}
