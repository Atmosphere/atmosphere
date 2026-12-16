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

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What a question may be: its bounds are checked when it is built. */
class HumanQuestionTest {

    /** Not JSON-serializable: reading its only property fails. */
    public static final class Unreadable {
        public String getValue() {
            throw new IllegalStateException("unreadable");
        }
    }

    @Test
    void defaultsAndWithers() {
        var question = HumanQuestion.of("refund.amount-1", "How much?", Integer.class)
                .timeout(Duration.ofSeconds(30)).context(Map.of("order", "42")).reviewers("lead");
        assertEquals(Duration.ofSeconds(30), question.timeout());
        assertEquals(Map.of("order", "42"), question.context());
        assertEquals(Set.of("lead"), question.reviewerRoles());
        assertEquals(HumanQuestion.DEFAULT_TIMEOUT, HumanQuestion.of("k", "p", String.class).timeout());
    }

    @Test
    void boundsAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> HumanQuestion.of("has space", "p", String.class));
        assertThrows(IllegalArgumentException.class, () -> HumanQuestion.of("k".repeat(65), "p", String.class));
        assertThrows(IllegalArgumentException.class, () -> HumanQuestion.of("k", " ", String.class));
        assertThrows(IllegalArgumentException.class,
                () -> HumanQuestion.of("k", "p".repeat(HumanQuestion.MAX_PROMPT_BYTES + 1), String.class));
        assertThrows(IllegalArgumentException.class, () -> HumanQuestion.of("k", "p", Void.class));
        assertThrows(IllegalArgumentException.class,
                () -> HumanQuestion.of("k", "p", String.class).timeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> HumanQuestion.of("k", "p", String.class).context(Map.of("x", new Unreadable())));
        assertThrows(IllegalArgumentException.class, () -> HumanQuestion.of("k", "p", String.class)
                .context(Map.of("x", "y".repeat(HumanQuestion.MAX_CONTEXT_BYTES))));
        assertThrows(IllegalArgumentException.class,
                () -> HumanQuestion.of("k", "p", String.class).reviewers(" "));
        var roles = new String[HumanQuestion.MAX_REVIEWER_ROLES + 1];
        for (int i = 0; i < roles.length; i++) {
            roles[i] = "role-" + i;
        }
        assertThrows(IllegalArgumentException.class, () -> HumanQuestion.of("k", "p", String.class).reviewers(roles));
        assertEquals(HumanQuestion.MAX_REVIEWER_ROLES, HumanQuestion.of("k", "p", String.class)
                .reviewers(java.util.Arrays.copyOf(roles, HumanQuestion.MAX_REVIEWER_ROLES)).reviewerRoles().size());
    }

    @Test
    void aTimeoutPastTheLongestIsTakenAsTheLongest() {
        assertEquals(HumanQuestion.MAX_TIMEOUT, HumanQuestion.of("k", "p", String.class)
                .timeout(Duration.ofSeconds(Long.MAX_VALUE)).timeout());
        assertEquals(HumanQuestion.MAX_TIMEOUT, HumanQuestion.of("k", "p", String.class)
                .timeout(HumanQuestion.MAX_TIMEOUT).timeout());
    }
}
