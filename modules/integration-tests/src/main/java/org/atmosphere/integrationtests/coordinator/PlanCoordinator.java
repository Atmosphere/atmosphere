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
package org.atmosphere.integrationtests.coordinator;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.coordinator.annotation.AgentRef;
import org.atmosphere.coordinator.annotation.Coordinator;
import org.atmosphere.coordinator.annotation.Fleet;
import org.atmosphere.coordinator.annotation.Orchestration;
import org.atmosphere.coordinator.fleet.AgentFleet;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.ControlFlowMode;

import java.util.Map;

/**
 * Test coordinator whose {@code @Prompt} runs a plan verified at startup: an
 * analysis by worker-alpha, a fan-out to both workers over it, then a
 * digest by worker-beta when the prompt asks for depth ({@code deep:<topic>}),
 * a brief by worker-alpha otherwise.
 */
@Coordinator(name = "plan-coordinator",
        description = "Test coordinator running a verified plan")
@Fleet({
        @AgentRef(type = WorkerAlpha.class),
        @AgentRef(type = WorkerBeta.class)
})
public class PlanCoordinator {

    static final String PLAN = "review";

    @Orchestration(name = PLAN, controlFlow = ControlFlowMode.BRANCHING)
    Workflow review() {
        return Workflow.of("Analyze a topic, gather two views, then go deeper on request")
                .delegate("worker-alpha", "analyze", Map.of("topic", Workflow.ref("input.topic")), "analysis")
                .fanOut("views", FanOutNode.Rule.all(),
                        Workflow.branch("worker-alpha", "analyze",
                                Map.of("topic", Workflow.ref("analysis")), "second"),
                        Workflow.branch("worker-beta", "summarize",
                                Map.of("content", Workflow.ref("analysis")), "summary"))
                .when("input.depth == deep",
                        then -> then.delegate("worker-beta", "summarize",
                                Map.of("content", Workflow.ref("views.summary")), "digest"),
                        otherwise -> otherwise.delegate("worker-alpha", "analyze",
                                Map.of("topic", Workflow.ref("input.topic")), "brief"))
                .build();
    }

    @Prompt
    public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
        var deep = message.startsWith("deep:");
        var topic = deep ? message.substring("deep:".length()) : message;
        var outcome = fleet.execute(PLAN, Map.of("topic", topic, "depth", deep ? "deep" : "quick"), session);
        String text;
        if (outcome.completed()) {
            Map<?, ?> views = outcome.bindings().get("views") instanceof Map<?, ?> map ? map : Map.of();
            var arm = deep ? "digest=[" + outcome.bindings().get("digest") + "]"
                    : "brief=[" + outcome.bindings().get("brief") + "]";
            text = "Plan " + PLAN + " completed: analysis=[" + outcome.bindings().get("analysis")
                    + "] second=[" + views.get("second") + "] summary=[" + views.get("summary") + "] " + arm;
        } else {
            text = "Plan " + PLAN + " failed at " + outcome.failedStep() + ": " + outcome.reason();
        }
        session.send(text);
        session.complete(text);
    }
}
