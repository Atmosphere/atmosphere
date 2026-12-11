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
package org.atmosphere.ai.resume;

import tools.jackson.databind.ObjectMapper;

/**
 * Shared (de)serialization for the {@link EffectRecord.PromptSeed} payload, so the
 * writer (the endpoint recording the seed before its {@code @Prompt} body
 * dispatches) and the reader (the resume engine invoking the body again) agree
 * on one wire shape. The seed is a plain record of {@link String}s, which
 * Jackson maps against the known {@code PromptSeed} type.
 *
 * @since 4.0
 */
public final class PromptSeeds {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PromptSeeds() {
        // static helper
    }

    /** Serialize a prompt seed to its journal payload string. */
    public static String serialize(EffectRecord.PromptSeed seed) {
        return MAPPER.writeValueAsString(seed);
    }

    /** Parse a prompt seed from its journal payload string. */
    public static EffectRecord.PromptSeed deserialize(String payload) {
        return MAPPER.readValue(payload, EffectRecord.PromptSeed.class);
    }
}
