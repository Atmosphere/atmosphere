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

import org.atmosphere.ai.resume.EffectKeys;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A question a {@code @Prompt} body asks a human through its
 * {@link HumanDesk}, and the type the answer is read as.
 *
 * <pre>{@code
 * record Refund(int amount, String reason) { }
 *
 * var answer = desk.ask(HumanQuestion.of("refund", "How much do we refund?", Refund.class)
 *         .timeout(Duration.ofMinutes(2))
 *         .reviewers("support-lead"));
 * }</pre>
 *
 * <p>Bounds, checked when the question is built: the key matches
 * {@code [A-Za-z0-9_.-]{1,64}} (it names the question in a durable run's
 * journal, so a body asks the same question under the same key on every
 * drive); the prompt is not blank and at most {@value #MAX_PROMPT_BYTES} UTF-8
 * bytes; the timeout is positive ({@link #DEFAULT_TIMEOUT} by default; one
 * longer than {@link #MAX_TIMEOUT} is taken as {@link #MAX_TIMEOUT}, the turn's
 * deadline bounding the wait sooner in any case); the
 * context is JSON-serializable and at most {@value #MAX_CONTEXT_BYTES} bytes
 * once rendered; a reviewer role is not blank.</p>
 *
 * @param key           names the question within a run; stable across drives
 * @param prompt        what the human is asked
 * @param answerType    the type a given answer is read as ({@code String} accepts
 *                      a bare string as well as a JSON one)
 * @param timeout       how long the question waits, bounded by its turn's deadline
 * @param context       what the client is shown beside the prompt
 * @param reviewerRoles roles whose holders may answer besides the run's own
 *                      principal; none by default
 * @param <T>           the answer's type
 * @since 4.0
 */
public record HumanQuestion<T>(String key, String prompt, Class<T> answerType, Duration timeout,
                               Map<String, Object> context, Set<String> reviewerRoles) {

    /** How long a question waits unless it says otherwise. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

    /**
     * The longest timeout a question keeps; a longer one is taken as this. A
     * wait is bounded sooner by its turn's deadline.
     */
    public static final Duration MAX_TIMEOUT = Duration.ofDays(30);

    /** The largest prompt, in UTF-8 bytes. */
    public static final int MAX_PROMPT_BYTES = 4 * 1024;

    /** The largest context, in bytes of its JSON rendering. */
    public static final int MAX_CONTEXT_BYTES = 16 * 1024;

    /** The most reviewer roles a question names. */
    public static final int MAX_REVIEWER_ROLES = 32;

    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    public HumanQuestion {
        Objects.requireNonNull(key, "key");
        if (!KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("A question key matches [A-Za-z0-9_.-]{1,64}: " + key);
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("A question needs a prompt");
        }
        if (prompt.getBytes(StandardCharsets.UTF_8).length > MAX_PROMPT_BYTES) {
            throw new IllegalArgumentException("A question's prompt is at most " + MAX_PROMPT_BYTES + " bytes");
        }
        Objects.requireNonNull(answerType, "answerType");
        if (answerType == Void.class || answerType == void.class) {
            throw new IllegalArgumentException("A question needs an answer type");
        }
        timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("A question's timeout is positive: " + timeout);
        }
        if (timeout.compareTo(MAX_TIMEOUT) > 0) {
            timeout = MAX_TIMEOUT;
        }
        context = context == null || context.isEmpty() ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(context));
        if (!context.isEmpty()) {
            // Throws IllegalArgumentException when not JSON-serializable.
            var rendered = EffectKeys.canonicalJson(context);
            if (rendered.getBytes(StandardCharsets.UTF_8).length > MAX_CONTEXT_BYTES) {
                throw new IllegalArgumentException("A question's context is at most "
                        + MAX_CONTEXT_BYTES + " bytes of JSON");
            }
        }
        if (reviewerRoles == null || reviewerRoles.isEmpty()) {
            reviewerRoles = Set.of();
        } else {
            if (reviewerRoles.size() > MAX_REVIEWER_ROLES) {
                throw new IllegalArgumentException("A question names at most " + MAX_REVIEWER_ROLES
                        + " reviewer roles");
            }
            for (var role : reviewerRoles) {
                if (role == null || role.isBlank()) {
                    throw new IllegalArgumentException("A reviewer role is not blank");
                }
            }
            reviewerRoles = Collections.unmodifiableSet(new LinkedHashSet<>(reviewerRoles));
        }
    }

    /**
     * A question with the default timeout, no context and no reviewer roles.
     *
     * @param key        names the question within a run
     * @param prompt     what the human is asked
     * @param answerType the type a given answer is read as
     * @param <T>        the answer's type
     * @return the question
     */
    public static <T> HumanQuestion<T> of(String key, String prompt, Class<T> answerType) {
        return new HumanQuestion<>(key, prompt, answerType, DEFAULT_TIMEOUT, Map.of(), Set.of());
    }

    /** This question waiting {@code timeout}, bounded by its turn's deadline. */
    public HumanQuestion<T> timeout(Duration timeout) {
        return new HumanQuestion<>(key, prompt, answerType, Objects.requireNonNull(timeout, "timeout"),
                context, reviewerRoles);
    }

    /** This question showing {@code context} beside its prompt. */
    public HumanQuestion<T> context(Map<String, Object> context) {
        return new HumanQuestion<>(key, prompt, answerType, timeout, context, reviewerRoles);
    }

    /** This question answerable by the holders of {@code roles} besides the run's principal. */
    public HumanQuestion<T> reviewers(String... roles) {
        Objects.requireNonNull(roles, "roles");
        var set = new LinkedHashSet<String>();
        for (var role : roles) {
            if (role == null || role.isBlank()) {
                throw new IllegalArgumentException("A reviewer role is not blank");
            }
            set.add(role);
        }
        return new HumanQuestion<>(key, prompt, answerType, timeout, context, set);
    }
}
