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
package org.atmosphere.ai;

/**
 * Who an {@link AiPipeline} turn is for: the conversation it belongs to and the
 * user it acts for.
 *
 * <p>The user is asserted by the Java code that builds the caller and is
 * recorded as given (lineage, audit, per-user state); the pipeline does not
 * authenticate it. Protocol bridges that only know a conversation key pass a
 * {@code null} user.</p>
 *
 * @param conversationId the conversation key memory and lineage use, as the
 *                       {@code clientId} of {@link AiPipeline#execute(String, String, StreamingSession)}
 * @param userId         the user the turn acts for, or {@code null} when unknown
 */
public record PipelineCaller(String conversationId, String userId) {

    public PipelineCaller {
        if (userId != null && userId.isBlank()) {
            userId = null;
        }
    }
}
