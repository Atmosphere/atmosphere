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

import org.atmosphere.ai.JacksonStructuredOutputParser;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads and writes what a human answer is made of: the JSON schema the client is
 * shown for an answer type, an answer's payload read as that type, and the
 * {@link org.atmosphere.ai.resume.EffectKind#HUMAN_INPUT} record of a durable
 * run's answer.
 */
final class AnswerCodec {

    /** Strict: unknown properties, trailing tokens and nulls for primitives fail. */
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private static final Map<Class<?>, String> SCALARS = Map.ofEntries(
            Map.entry(String.class, "string"), Map.entry(Character.class, "string"),
            Map.entry(char.class, "string"),
            Map.entry(Integer.class, "integer"), Map.entry(int.class, "integer"),
            Map.entry(Long.class, "integer"), Map.entry(long.class, "integer"),
            Map.entry(Short.class, "integer"), Map.entry(short.class, "integer"),
            Map.entry(Byte.class, "integer"), Map.entry(byte.class, "integer"),
            Map.entry(java.math.BigInteger.class, "integer"),
            Map.entry(Double.class, "number"), Map.entry(double.class, "number"),
            Map.entry(Float.class, "number"), Map.entry(float.class, "number"),
            Map.entry(java.math.BigDecimal.class, "number"),
            Map.entry(Boolean.class, "boolean"), Map.entry(boolean.class, "boolean"));

    private AnswerCodec() {
    }

    /**
     * The JSON schema of {@code type} the client renders its input from: a
     * scalar's or an enum's own, else the structured-output schema of the
     * record or bean; {@code null} when none can be rendered.
     */
    static String jsonSchema(Class<?> type) {
        try {
            var scalar = SCALARS.get(type);
            if (scalar != null) {
                return JSON.writeValueAsString(Map.of("type", scalar));
            }
            if (type.isEnum()) {
                var values = new java.util.ArrayList<String>();
                for (var constant : type.getEnumConstants()) {
                    values.add(((Enum<?>) constant).name());
                }
                var schema = new LinkedHashMap<String, Object>();
                schema.put("type", "string");
                schema.put("enum", values);
                return JSON.writeValueAsString(schema);
            }
            if (List.class.isAssignableFrom(type) || type.isArray()) {
                return JSON.writeValueAsString(Map.of("type", "array"));
            }
            if (Map.class.isAssignableFrom(type) || type == Object.class) {
                return JSON.writeValueAsString(Map.of("type", "object"));
            }
            return new JacksonStructuredOutputParser().jsonSchema(type);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * {@code payload} read as {@code type}. A {@code String} answer type also
     * accepts a bare, non-JSON string, and any JSON other than a string literal
     * is taken as written.
     *
     * @throws IllegalArgumentException when the payload is empty, JSON
     *         {@code null}, or not a {@code type}
     */
    static <T> T read(String payload, Class<T> type) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("empty answer");
        }
        if (type == String.class) {
            try {
                var node = JSON.readTree(payload);
                if (node != null && node.isString()) {
                    return type.cast(node.stringValue());
                }
            } catch (JacksonException e) {
                // A bare string: taken as written.
            }
            return type.cast(payload);
        }
        try {
            var node = JSON.readTree(payload);
            if (node == null || node.isNull() || node.isMissingNode()) {
                throw new IllegalArgumentException("null answer");
            }
            var value = JSON.treeToValue(node, type);
            if (value == null) {
                throw new IllegalArgumentException("null answer");
            }
            return value;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("not a " + type.getSimpleName(), e);
        }
    }

    /** The record of a human's (or the clock's) answer in a durable run. */
    static String encode(HumanAnswer<?> answer) {
        ObjectNode node = JSON.createObjectNode();
        switch (answer) {
            case HumanAnswer.Given<?> given -> {
                node.put("outcome", "GIVEN");
                node.set("answer", JSON.valueToTree(given.answer()));
                node.put("answeredBy", given.answeredBy());
            }
            case HumanAnswer.Declined<?> declined -> {
                node.put("outcome", "DECLINED");
                node.put("answeredBy", declined.answeredBy());
                node.put("reason", declined.reason());
            }
            case HumanAnswer.Expired<?> expired -> {
                node.put("outcome", "EXPIRED");
                node.put("deadline", expired.deadline().toString());
            }
            case HumanAnswer.Withdrawn<?> withdrawn ->
                    throw new IllegalArgumentException("a withdrawn question is not recorded");
        }
        return JSON.writeValueAsString(node);
    }

    /**
     * The answer {@code payload} records, read as {@code type}.
     *
     * @throws IllegalArgumentException when the payload cannot be read
     */
    static <T> HumanAnswer<T> decode(String payload, Class<T> type) {
        try {
            var node = JSON.readTree(payload);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("not a recorded answer");
            }
            var outcome = text(node, "outcome");
            return switch (outcome == null ? "" : outcome) {
                case "GIVEN" -> {
                    var answer = node.get("answer");
                    if (answer == null || answer.isNull()) {
                        throw new IllegalArgumentException("a given answer without its value");
                    }
                    var value = type == String.class && answer.isString()
                            ? type.cast(answer.stringValue()) : JSON.treeToValue(answer, type);
                    if (value == null) {
                        throw new IllegalArgumentException("a given answer without its value");
                    }
                    yield new HumanAnswer.Given<>(value, text(node, "answeredBy"));
                }
                case "DECLINED" -> new HumanAnswer.Declined<>(text(node, "answeredBy"), text(node, "reason"));
                case "EXPIRED" -> {
                    var deadline = text(node, "deadline");
                    if (deadline == null) {
                        throw new IllegalArgumentException("an expired answer without its deadline");
                    }
                    yield new HumanAnswer.Expired<>(Instant.parse(deadline));
                }
                default -> throw new IllegalArgumentException("unknown outcome " + outcome);
            };
        } catch (JacksonException | DateTimeParseException e) {
            throw new IllegalArgumentException("not a recorded answer", e);
        }
    }

    private static String text(JsonNode node, String field) {
        var value = node.get(field);
        return value == null || value.isNull() ? null : value.asString();
    }
}
