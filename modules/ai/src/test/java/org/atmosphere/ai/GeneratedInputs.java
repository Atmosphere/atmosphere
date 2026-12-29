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

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Random inputs for the {@code *PropertyTest} suites.
 *
 * <p>{@link #forAll} runs a property many times, each time with inputs drawn
 * from a new seed. A failure names the seed and every value the property drew,
 * and {@code -Datmosphere.test.seed=<seed>} replays exactly that one run.</p>
 *
 * <p>Numbers and lengths are drawn from the ends of their range more often than
 * a uniform draw would, because that is where parsers break.</p>
 */
public final class GeneratedInputs {

    /** System property holding the one seed to replay. */
    public static final String SEED_PROPERTY = "atmosphere.test.seed";

    public static final String LETTERS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    public static final String LETTERS_AND_DIGITS = LETTERS + "0123456789";

    private final Random random;
    private final List<Object> drawn = new ArrayList<>();

    private GeneratedInputs(long seed) {
        this.random = new Random(seed);
    }

    /** Runs {@code property} for {@code tries} seeds, or for the replayed seed only. */
    public static void forAll(int tries, Consumer<GeneratedInputs> property) {
        var replay = Long.getLong(SEED_PROPERTY);
        if (replay != null) {
            check(replay, property);
            return;
        }
        for (var i = 0; i < tries; i++) {
            check(ThreadLocalRandom.current().nextLong(), property);
        }
    }

    private static void check(long seed, Consumer<GeneratedInputs> property) {
        var inputs = new GeneratedInputs(seed);
        try {
            property.accept(inputs);
        } catch (Exception | AssertionError e) {
            throw new AssertionError("Property failed for inputs " + inputs.drawn
                    + "; replay with -D" + SEED_PROPERTY + "=" + seed + ": " + e, e);
        }
    }

    /** Draws a value and records it for the failure message. */
    public <T> T draw(Supplier<T> generator) {
        var value = generator.get();
        drawn.add(value);
        return value;
    }

    /** An integer in {@code [min, max]}; one draw in ten is an end of the range. */
    public int intBetween(int min, int max) {
        return switch (random.nextInt(20)) {
            case 0 -> min;
            case 1 -> max;
            default -> random.nextInt(min, max + 1);
        };
    }

    public boolean bool() {
        return random.nextBoolean();
    }

    @SafeVarargs
    public final <T> T oneOf(T... values) {
        return values[random.nextInt(values.length)];
    }

    /** A string of {@code minLength} to {@code maxLength} code points of {@code alphabet}. */
    public String string(String alphabet, int minLength, int maxLength) {
        var codePoints = alphabet.codePoints().toArray();
        var length = intBetween(minLength, maxLength);
        var text = new StringBuilder();
        for (var i = 0; i < length; i++) {
            text.appendCodePoint(codePoints[random.nextInt(codePoints.length)]);
        }
        return text.toString();
    }

    /** A list of up to {@code maxSize} generated elements. */
    public <T> List<T> list(int maxSize, Supplier<T> element) {
        var size = intBetween(0, maxSize);
        var values = new ArrayList<T>(size);
        for (var i = 0; i < size; i++) {
            values.add(element.get());
        }
        return values;
    }
}
