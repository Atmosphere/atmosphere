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

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkflowEnginesTest {

    @Test
    void thePlanEngineIsTheDefault() {
        for (var unset : new String[] {null, "", "  "}) {
            try (var engine = WorkflowEngines.create(unset, Map::of)) {
                assertInstanceOf(PlanWorkflowEngine.class, engine);
                assertEquals(WorkflowEngine.PLAN, engine.name());
            }
        }
    }

    @Test
    void eachEngineIsSelectedByName() {
        try (var plan = WorkflowEngines.create("Plan", Map::of);
             var graph = WorkflowEngines.create(" graph ", Map::of)) {
            assertInstanceOf(PlanWorkflowEngine.class, plan);
            assertInstanceOf(WorkflowRunner.class, graph);
            assertEquals(WorkflowEngine.GRAPH, graph.name());
        }
    }

    @Test
    void anUnknownEngineFailsNamingThePropertyAndTheAcceptedValues() {
        var refused = assertThrows(IllegalArgumentException.class, () -> WorkflowEngines.create("dag", Map::of));

        assertTrue(refused.getMessage().contains("atmosphere.admin.workflow.engine=dag"), refused.getMessage());
        assertTrue(refused.getMessage().contains("'plan'"), refused.getMessage());
        assertTrue(refused.getMessage().contains("'graph'"), refused.getMessage());
    }

    @Test
    void selectingChecksTheValueWithoutBuildingAnEngine() {
        assertEquals(WorkflowEngine.PLAN, WorkflowEngines.select(null));
        assertEquals(WorkflowEngine.GRAPH, WorkflowEngines.select(" Graph "));
        var refused = assertThrows(IllegalArgumentException.class, () -> WorkflowEngines.select("dag"));
        assertTrue(refused.getMessage().contains("atmosphere.admin.workflow.engine=dag"), refused.getMessage());
    }
}
