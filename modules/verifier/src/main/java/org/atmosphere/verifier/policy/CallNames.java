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
package org.atmosphere.verifier.policy;

import java.util.Objects;

/**
 * How a policy rule names the calls it applies to, shared by every verifier
 * so a rule means the same thing to each of them. A rule keyed on a call name
 * applies to the call of that exact name. A delegate is named
 * {@code agent.skill} ({@link org.atmosphere.verifier.ast.DelegateNode#toolName()}),
 * and a rule keyed {@code agent.*} also applies to every delegate of that
 * agent: {@code crm.*} applies to {@code crm.send} and {@code crm.sync}. The
 * wildcard never applies to a tool call, whose name may hold a {@code .} of
 * its own.
 *
 * <p>The allowlist, the capability requirements, the taint rules' source and
 * sink, the automata's transitions and the numeric invariants all match
 * through {@link #matches}.</p>
 */
public final class CallNames {

    /** The suffix of a rule that names every skill of one agent. */
    public static final String AGENT_WILDCARD_SUFFIX = ".*";

    private CallNames() {
    }

    /**
     * Whether a rule keyed {@code ruleName} applies to the call named
     * {@code callName}.
     *
     * @param ruleName the name a rule is keyed on: a call name, or
     *                 {@code agent.*}
     * @param callName the call's name: a tool name, or {@code agent.skill}
     * @param delegate whether the call delegates to a fleet agent
     * @return {@code true} for the exact name, or for {@code agent.*} when
     *         the call is a delegate of {@code agent}
     */
    public static boolean matches(String ruleName, String callName, boolean delegate) {
        Objects.requireNonNull(ruleName, "ruleName");
        Objects.requireNonNull(callName, "callName");
        if (ruleName.equals(callName)) {
            return true;
        }
        if (!delegate || !ruleName.endsWith(AGENT_WILDCARD_SUFFIX)) {
            return false;
        }
        int dot = callName.indexOf('.');
        // ruleName is callName's agent followed by ".*".
        return dot > 0 && ruleName.length() == dot + AGENT_WILDCARD_SUFFIX.length()
                && callName.regionMatches(0, ruleName, 0, dot + 1);
    }

    /**
     * The wildcard that names every skill of the agent of a delegate named
     * {@code delegateName} ({@code agent.skill}): {@code agent.*}.
     */
    public static String agentWildcard(String delegateName) {
        Objects.requireNonNull(delegateName, "delegateName");
        int dot = delegateName.indexOf('.');
        if (dot <= 0) {
            throw new IllegalArgumentException("'" + delegateName + "' is not a delegate name (agent.skill)");
        }
        return delegateName.substring(0, dot) + AGENT_WILDCARD_SUFFIX;
    }
}
