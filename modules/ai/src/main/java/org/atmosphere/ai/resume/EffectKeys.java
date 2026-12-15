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

import tools.jackson.core.JacksonException;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * Single source of truth for {@link EffectJournal} idempotency-key derivation, so
 * the BuiltIn round seam and the cross-runtime tool seam compute identical keys
 * for identical effects.
 *
 * <p>Keys are SHA-256 hex digests over null-separated parts (the separator makes
 * the parts unambiguous — {@code ("a","bc")} and {@code ("ab","c")} hash
 * differently). Tool-call keys fold in a <em>canonical</em> (recursively
 * sorted-key) JSON rendering of the arguments so the same logical call hashes
 * identically regardless of map iteration order (Boundary Safety, Correctness
 * Invariant #4).</p>
 *
 * @since 4.0
 */
public final class EffectKeys {

    /**
     * Canonicalizing mapper: {@code ORDER_MAP_ENTRIES_BY_KEYS} sorts every map's
     * entries (recursively) so equal argument maps serialize byte-identically.
     */
    private static final JsonMapper CANONICAL = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    private EffectKeys() {
    }

    /** Key for the once-per-run input seed effect. */
    public static String runInput(String runId) {
        return sha256Hex(runId, "input");
    }

    /** Key for the once-per-run {@code @Prompt} input effect ({@link EffectKind#PROMPT_INPUT}). */
    public static String promptInput(String runId) {
        return sha256Hex(runId, "prompt");
    }

    /**
     * Key for an LLM round, derived positionally from the tool-loop round index.
     * Stable under full replay because replay re-walks rounds {@code 0, 1, 2, …}
     * in order.
     */
    public static String llmRound(String runId, int toolRound) {
        return llmRound(runId, 0, toolRound);
    }

    /**
     * Key for an LLM round of the {@code modelTurn}-th model turn of a run
     * ({@link DurableRunContext#modelTurn()}), so two turns of one run never
     * share their rounds' keys. The first turn's keys are those of
     * {@link #llmRound(String, int)}, so a run journaled before turns were
     * counted keeps replaying its rounds.
     */
    public static String llmRound(String runId, int modelTurn, int toolRound) {
        if (modelTurn == 0) {
            return sha256Hex(runId, "llm", Integer.toString(toolRound));
        }
        return sha256Hex(runId, "llm", Integer.toString(toolRound), "turn", Integer.toString(modelTurn));
    }

    /** Key for the {@code ordinal}-th model turn of a run ({@link EffectKind#MODEL_TURN}). */
    public static String modelTurn(String runId, int ordinal) {
        return step(runId, EffectKind.MODEL_TURN, "", ordinal);
    }

    /**
     * Key for the write of {@code part} ({@code user} or {@code assistant}) of
     * the {@code ordinal}-th model turn of a run to the conversation memory
     * ({@link EffectKind#MEMORY_WRITE}).
     */
    public static String memoryWrite(String runId, int ordinal, String part) {
        return step(runId, EffectKind.MEMORY_WRITE, part, ordinal);
    }

    /**
     * Key for a tool call, content-addressed by tool name + canonical args +
     * an occurrence ordinal. The ordinal disambiguates identical repeated calls
     * (e.g. {@code delete_row(7)} twice → ordinals 0, 1) so they never collide;
     * the caller advances it once per call in both first-drive and replay.
     */
    public static String toolCall(String runId, String toolName,
                                  Map<String, Object> args, int occurrence) {
        return sha256Hex(runId, "tool", toolName, canonicalJson(args), Integer.toString(occurrence));
    }

    /**
     * Key for a HITL approval decision on a gated tool call, content-addressed
     * like {@link #toolCall} but under its own {@code "approval"} namespace so
     * the decision effect and the tool effect for the same call never collide.
     * The ordinal comes from
     * {@link DurableRunContext#nextApprovalOccurrence}, advanced only when the
     * gate is reached.
     */
    public static String approval(String runId, String toolName,
                                  Map<String, Object> args, int occurrence) {
        return sha256Hex(runId, "approval", toolName, canonicalJson(args),
                Integer.toString(occurrence));
    }

    /**
     * Key for the {@code occurrence}-th question a run asked a human under
     * {@code questionKey} ({@link EffectKind#HUMAN_INPUT}) on a drive for
     * {@code principal}, the ordinal coming from
     * {@link DurableRunContext#nextOccurrence}. The principal is part of the
     * key: drives of one run for two principals never share a step, so one's
     * answer is never committed where the other's drive looks it up. A question
     * key never holds {@code '/'}, so the discriminator is unambiguous.
     */
    public static String humanInput(String runId, String questionKey, String principal, int occurrence) {
        return step(runId, EffectKind.HUMAN_INPUT, questionKey + "/" + principal, occurrence);
    }

    /**
     * Key of the park record of the {@link EffectKind#HUMAN_INPUT} step
     * {@code stepKey} ({@link #humanInput}): committed, with a
     * {@link ParkRecord}, when the run parked on that question, so the run's
     * question is known to outlive the drive that asked it.
     */
    public static String humanInputPark(String stepKey) {
        return sha256Hex(stepKey, "park");
    }

    /**
     * Key of the marker that closes the park of the {@link EffectKind#HUMAN_INPUT}
     * step {@code stepKey} ({@link #humanInputPark}): committed when the run
     * that parked on it ends, before the run is marked terminal, so a timer
     * that fires later finds nothing left to wake.
     */
    public static String humanInputParkClosed(String stepKey) {
        return sha256Hex(stepKey, "park-closed");
    }

    /**
     * Key for the {@code occurrence}-th step of {@code kind} identified by
     * {@code discriminator} in a run, the ordinal coming from
     * {@link DurableRunContext#nextOccurrence}. A step kind without a key
     * helper of its own ({@link EffectKind#AGENT_CALL}) is keyed here.
     */
    public static String step(String runId, EffectKind kind, String discriminator, int occurrence) {
        return sha256Hex(runId, kind.name(), discriminator, Integer.toString(occurrence));
    }

    /**
     * Recursively sorted-key JSON rendering of {@code args}; the same logical
     * arguments produce the same string regardless of key order. A {@code null}
     * map renders as {@code "null"}.
     */
    public static String canonicalJson(Map<String, Object> args) {
        if (args == null) {
            return "null";
        }
        try {
            return CANONICAL.writeValueAsString(args);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Tool arguments are not JSON-serializable", e);
        }
    }

    /**
     * SHA-256 hex over the given parts, each part written as its UTF-8 bytes
     * followed by a {@code 0x00} separator so concatenations are unambiguous. A
     * {@code null} part contributes only its separator.
     */
    public static String sha256Hex(String... parts) {
        var digest = newDigest();
        for (var part : parts) {
            if (part != null) {
                digest.update(part.getBytes(StandardCharsets.UTF_8));
            }
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
