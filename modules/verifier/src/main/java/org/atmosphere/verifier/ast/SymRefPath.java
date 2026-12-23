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
package org.atmosphere.verifier.ast;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Path syntax shared by {@link SymRef} references and
 * {@link org.atmosphere.verifier.policy.Condition} variable names:
 * {@code head(.name | [index])*}, e.g. {@code risk.score},
 * {@code input.company} or {@code results[0].title}.
 *
 * <p>The {@linkplain #head(String) head} names a binding of the run
 * environment; scope, taint and ordering checks reason about the head. The
 * tail navigates into the bound value: a {@link Map} by key, a {@link List}
 * by index, and a {@link String} holding a JSON object or array is parsed
 * first (tool and agent results are bound as their output text). A value
 * that is neither, a missing key or an index out of range leaves the path
 * unresolved. JSON text holding a duplicate key is not parsed (which of the
 * two values a reader sees is not something a verifier can prove over), so
 * a path into it is unresolved too.</p>
 *
 * <p>The head and every name are identifiers,
 * {@code [A-Za-z_][A-Za-z0-9_-]*}: a name holding a space, a quote or an
 * operator character is malformed, so a path never reads as part of the
 * expression around it.</p>
 *
 * <p>A plain name (no tail) is never navigated: callers look it up as is,
 * so a bound value is returned untouched.</p>
 */
public final class SymRefPath {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** The head of a path and each of its names. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*");

    private SymRefPath() {
    }

    /**
     * The binding a path reads: everything before the first {@code .} or
     * {@code [}. A plain name is its own head.
     */
    public static String head(String path) {
        Objects.requireNonNull(path, "path");
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '.' || c == '[') {
                return path.substring(0, i);
            }
        }
        return path;
    }

    /** Whether {@code path} has a tail after its head. */
    public static boolean hasTail(String path) {
        return !head(path).equals(path);
    }

    /**
     * Whether {@code path} follows {@code head(.name | [index])*} with a head
     * and names matching {@code [A-Za-z_][A-Za-z0-9_-]*} and decimal indexes.
     */
    public static boolean isWellFormed(String path) {
        return segments(path).isPresent();
    }

    /**
     * Resolve {@code path} against {@code env}: the head's value, navigated
     * through the tail. Returns empty when the head is unbound, a segment is
     * missing, or the path is malformed. A {@code null} leaf also reads as
     * unresolved.
     */
    public static Optional<Object> resolve(Map<String, ?> env, String path) {
        Objects.requireNonNull(env, "env");
        var parsed = segments(path);
        if (parsed.isEmpty()) {
            return Optional.empty();
        }
        String head = head(path);
        if (!env.containsKey(head)) {
            return Optional.empty();
        }
        Object current = env.get(head);
        for (Segment segment : parsed.get()) {
            current = step(current, segment);
            if (current == null) {
                return Optional.empty();
            }
        }
        return Optional.ofNullable(current);
    }

    private static Object step(Object value, Segment segment) {
        Object container = value instanceof String text ? parseJson(text) : value;
        return switch (segment) {
            case Segment.Name name -> container instanceof Map<?, ?> map ? map.get(name.name()) : null;
            case Segment.Index index -> container instanceof List<?> list
                    && index.index() < list.size() ? list.get(index.index()) : null;
        };
    }

    private static Object parseJson(String text) {
        String trimmed = text.strip();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return null;
        }
        try {
            return MAPPER.readValue(trimmed, Object.class);
        } catch (JacksonException notJson) {
            // Text that only looks like JSON, or holds a duplicate key, has no
            // fields to navigate; the caller reports the path as unresolved.
            return null;
        }
    }

    /** Parse the tail into segments; empty when the path is malformed. */
    private static Optional<List<Segment>> segments(String path) {
        Objects.requireNonNull(path, "path");
        String head = head(path);
        if (!NAME.matcher(head).matches()) {
            return Optional.empty();
        }
        var out = new ArrayList<Segment>();
        int i = head.length();
        while (i < path.length()) {
            char c = path.charAt(i);
            if (c == '.') {
                int end = i + 1;
                while (end < path.length() && path.charAt(end) != '.' && path.charAt(end) != '[') {
                    end++;
                }
                String name = path.substring(i + 1, end);
                if (!NAME.matcher(name).matches()) {
                    return Optional.empty();
                }
                out.add(new Segment.Name(name));
                i = end;
            } else if (c == '[') {
                int close = path.indexOf(']', i);
                if (close < 0) {
                    return Optional.empty();
                }
                String digits = path.substring(i + 1, close);
                if (digits.isEmpty() || digits.length() > 9 || !digits.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
                    return Optional.empty();
                }
                out.add(new Segment.Index(Integer.parseInt(digits)));
                i = close + 1;
            } else {
                return Optional.empty();
            }
        }
        return Optional.of(out);
    }

    private sealed interface Segment {
        record Name(String name) implements Segment {
        }

        record Index(int index) implements Segment {
        }
    }
}
