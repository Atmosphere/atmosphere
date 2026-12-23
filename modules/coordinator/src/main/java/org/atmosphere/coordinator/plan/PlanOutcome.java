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
package org.atmosphere.coordinator.plan;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * How a plan run by {@code AgentFleet.execute} ended.
 *
 * <p>{@code completed} is {@code true} when every step the plan reached
 * settled; {@code failedStep} and {@code reason} are then {@code null}. A
 * plan the verifier chain refused dispatches nothing and ends with
 * {@code completed == false}, {@code failedStep == null} and the violations
 * in {@code reason}. A plan stopped by a step names the step's label path
 * ({@code label}, or {@code conditional/then/label} inside a conditional's
 * arm) in {@code failedStep}.</p>
 *
 * <p>{@code bindings} holds what the plan's steps bound, in the order they
 * bound it, up to the step that stopped it: a delegate binds its result text
 * ({@link String}), a fan-out a map of each accepted branch's binding to its
 * text. The caller's input is not repeated here.</p>
 *
 * @param completed  whether the plan ran to its end
 * @param bindings   what the plan's steps bound; never {@code null}
 * @param failedStep the label path of the step that stopped the plan, or
 *                   {@code null}
 * @param reason     why the plan did not complete, or {@code null}
 */
public record PlanOutcome(boolean completed, Map<String, Object> bindings, String failedStep, String reason) {

    private static final Logger logger = LoggerFactory.getLogger(PlanOutcome.class);

    private static final JsonMapper JSON = JsonMapper.builder().build();

    public PlanOutcome {
        // Insertion order kept; a binding may hold null (a delegate whose text was null).
        bindings = bindings == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(bindings));
    }

    /** A plan that ran to its end. */
    public static PlanOutcome completed(Map<String, Object> bindings) {
        return new PlanOutcome(true, bindings, null, null);
    }

    /** A plan stopped at {@code failedStep} (or refused before it ran, {@code null}). */
    public static PlanOutcome failed(Map<String, Object> bindings, String failedStep, String reason) {
        return new PlanOutcome(false, bindings, failedStep, Objects.requireNonNull(reason, "reason"));
    }

    /**
     * The value bound to {@code name}, read as {@code type}.
     *
     * <p>A value already of {@code type} is returned as is. A {@link String}
     * asked as another type is read as JSON text (a delegate's result text);
     * any other value (a fan-out's map) is converted with Jackson. Empty when
     * nothing is bound to {@code name}, the bound value is {@code null}, or it
     * cannot be read or converted as {@code type}: this method never throws a
     * {@link ClassCastException} nor a conversion error.</p>
     *
     * @param name the binding
     * @param type the type to read it as
     * @param <T>  the type
     * @return the value, or empty
     */
    public <T> Optional<T> binding(String name, Class<T> type) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        var value = bindings.get(name);
        if (value == null) {
            return Optional.empty();
        }
        if (type.isInstance(value)) {
            return Optional.of(type.cast(value));
        }
        try {
            if (value instanceof String text) {
                return Optional.ofNullable(JSON.readValue(text, type));
            }
            return Optional.ofNullable(JSON.convertValue(value, type));
        } catch (JacksonException | IllegalArgumentException e) {
            logger.debug("Binding '{}' cannot be read as {}", name, type.getName(), e);
            return Optional.empty();
        }
    }
}
