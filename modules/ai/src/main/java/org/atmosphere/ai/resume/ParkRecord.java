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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The record of a durable run parked on a human's question, committed under
 * {@link EffectKeys#humanInputPark} as an {@link EffectKind#HUMAN_INPUT} step:
 * the question's request id, its deadline and the node that parked the run,
 * nothing the person was asked or answered. Its payload is
 * {@code {"v":1,"requestId":…,"deadline":…,"owner":…}}; {@code owner} is
 * absent from a record written before nodes were recorded, which reads as a
 * park no node holds.
 *
 * @param requestId the question's request id ({@code hin_…})
 * @param deadline  when the question expires; a question asked again on a
 *                  later drive keeps it
 * @param owner     the lease owner of the node that parked the run last
 *                  ({@link EffectJournal#isNodeAlive}): the node whose answer
 *                  or timer wakes it; {@code null} when not recorded
 * @since 4.0
 */
public record ParkRecord(String requestId, Instant deadline, String owner) {

    private static final Logger logger = LoggerFactory.getLogger(ParkRecord.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The version of the payload this class writes. */
    static final int VERSION = 1;

    public ParkRecord {
        Objects.requireNonNull(requestId, "requestId");
        Objects.requireNonNull(deadline, "deadline");
    }

    /** A park record that names no node: one no node holds. */
    public ParkRecord(String requestId, Instant deadline) {
        this(requestId, deadline, null);
    }

    /** This record, parked by the node whose lease owner is {@code owner}. */
    public ParkRecord withOwner(String owner) {
        return new ParkRecord(requestId, deadline, owner);
    }

    /** This record's journal payload. */
    public String encode() {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("v", VERSION);
        fields.put("requestId", requestId);
        fields.put("deadline", deadline.toString());
        if (owner != null) {
            fields.put("owner", owner);
        }
        return MAPPER.writeValueAsString(fields);
    }

    /**
     * Read a park record from its journal payload.
     *
     * @throws IllegalArgumentException when the payload is not a park record
     *         of a version this class reads
     */
    public static ParkRecord decode(String payload) {
        if (payload == null) {
            throw new IllegalArgumentException("no park record");
        }
        try {
            var node = MAPPER.readTree(payload);
            if (node == null || !node.isObject() || node.path("v").asInt(-1) != VERSION
                    || !node.path("requestId").isString() || !node.path("deadline").isString()) {
                throw new IllegalArgumentException("not a park record of version " + VERSION);
            }
            // The owner is optional: a record written before nodes were recorded has none.
            var owner = node.path("owner").isString() ? node.get("owner").asString() : null;
            return new ParkRecord(node.get("requestId").asString(), Instant.parse(node.get("deadline").asString()),
                    owner);
        } catch (JacksonException | DateTimeParseException e) {
            throw new IllegalArgumentException("unreadable park record: " + e.getMessage(), e);
        }
    }

    /**
     * The last question a run parked on, as its journal records it.
     *
     * @param stepKey  the key of the question's {@link EffectKind#HUMAN_INPUT} step
     * @param record   its park record
     * @param question the status of the question's step: {@link EffectStatus#PENDING}
     *                 while it waits (the park is open),
     *                 {@link EffectStatus#COMMITTED} once it ended (the run
     *                 must be driven on), {@link EffectStatus#FAILED} once it
     *                 was withdrawn
     * @param closed   whether the run that parked on it ended since
     *                 ({@link EffectKeys#humanInputParkClosed}): nothing waits
     *                 on the park any more, whatever its question's status
     */
    public record Scan(String stepKey, ParkRecord record, EffectStatus question, boolean closed) {

        public Scan {
            Objects.requireNonNull(stepKey, "stepKey");
            Objects.requireNonNull(record, "record");
            Objects.requireNonNull(question, "question");
        }

        /** Whether the run waits on the question: its step is pending, its park record committed, its park not closed. */
        public boolean open() {
            return !closed && question == EffectStatus.PENDING;
        }

        /** Whether the question ended (answered or expired), the run not, so it is to be driven on. */
        public boolean ended() {
            return !closed && question == EffectStatus.COMMITTED;
        }

        /** Whether the run is still held by the park: it waits on its question, or is to be driven on. */
        public boolean live() {
            return open() || ended();
        }
    }

    /**
     * The last question the run whose history is {@code fold} parked on: of
     * its {@link EffectKind#HUMAN_INPUT} steps whose park record
     * ({@link EffectKeys#humanInputPark}) is committed and readable, the one
     * recorded last. A park record, and the marker that closes a park, are
     * themselves {@code HUMAN_INPUT} steps and are never taken for a question.
     *
     * @param fold the run's history ({@link EffectJournal#fold}), oldest first
     * @return empty when the run never parked
     */
    public static Optional<Scan> scan(List<EffectRecord> fold) {
        if (fold == null || fold.isEmpty()) {
            return Optional.empty();
        }
        var byKey = new HashMap<String, EffectRecord>();
        for (var effect : fold) {
            if (effect.kind() == EffectKind.HUMAN_INPUT) {
                byKey.put(effect.idempotencyKey(), effect);
            }
        }
        Scan last = null;
        long lastSeq = Long.MIN_VALUE;
        for (var effect : byKey.values()) {
            var park = byKey.get(EffectKeys.humanInputPark(effect.idempotencyKey()));
            if (park == null || park.status() != EffectStatus.COMMITTED || effect.seq() < lastSeq) {
                continue;
            }
            try {
                var closed = byKey.get(EffectKeys.humanInputParkClosed(effect.idempotencyKey()));
                last = new Scan(effect.idempotencyKey(), decode(park.resultPayload()), effect.status(),
                        closed != null && closed.status() == EffectStatus.COMMITTED);
                lastSeq = effect.seq();
            } catch (IllegalArgumentException unreadable) {
                // A record this version cannot read parks nothing it can wake.
                logger.debug("Durable run {}: unreadable park record for step {}", effect.runId(),
                        effect.idempotencyKey(), unreadable);
            }
        }
        return Optional.ofNullable(last);
    }
}
