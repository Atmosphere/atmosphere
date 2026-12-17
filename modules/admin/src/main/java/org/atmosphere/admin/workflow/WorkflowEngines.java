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
package org.atmosphere.admin.workflow;

import org.atmosphere.coordinator.fleet.AgentFleet;

import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Builds the {@link WorkflowEngine} {@value WorkflowEngine#PROPERTY} selects;
 * the Spring Boot and Quarkus admin wirings call it with the configured value.
 */
public final class WorkflowEngines {

    private WorkflowEngines() {
    }

    /**
     * The engine {@code configured} names: {@value WorkflowEngine#PLAN} (also
     * when {@code null} or blank) or {@value WorkflowEngine#GRAPH}, case
     * ignored.
     *
     * @param configured     the value of {@value WorkflowEngine#PROPERTY}, or
     *                       {@code null} when unset
     * @param fleetsSupplier live view of the application's coordinator fleets
     * @return the engine; its creator closes it
     * @throws IllegalArgumentException for any other value, naming the property
     *         and the accepted values
     */
    public static WorkflowEngine create(String configured, Supplier<Map<String, AgentFleet>> fleetsSupplier) {
        return switch (select(configured)) {
            case WorkflowEngine.PLAN -> new PlanWorkflowEngine(fleetsSupplier);
            case WorkflowEngine.GRAPH -> new WorkflowRunner(fleetsSupplier);
            default -> throw new IllegalStateException("unhandled engine " + configured);
        };
    }

    /**
     * The name of the engine {@code configured} names, building nothing: a
     * host that wires the engine later checks the value when it starts.
     *
     * @param configured the value of {@value WorkflowEngine#PROPERTY}, or
     *                   {@code null} when unset
     * @return {@value WorkflowEngine#PLAN} or {@value WorkflowEngine#GRAPH}
     * @throws IllegalArgumentException for any other value, naming the property
     *         and the accepted values
     */
    public static String select(String configured) {
        if (configured == null || configured.isBlank()) {
            return WorkflowEngine.PLAN;
        }
        var name = configured.strip().toLowerCase(Locale.ROOT);
        return switch (name) {
            case WorkflowEngine.PLAN, WorkflowEngine.GRAPH -> name;
            default -> throw new IllegalArgumentException(unknown(configured));
        };
    }

    private static String unknown(String configured) {
        return WorkflowEngine.PROPERTY + "=" + configured + " names no admin workflow engine: use '"
                + WorkflowEngine.PLAN + "' (the default) or '" + WorkflowEngine.GRAPH + "'";
    }
}
