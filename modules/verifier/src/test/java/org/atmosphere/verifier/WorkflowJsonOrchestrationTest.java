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
package org.atmosphere.verifier;

import org.atmosphere.ai.StructuredOutputParser;
import org.atmosphere.verifier.ast.FanOutNode;
import org.atmosphere.verifier.ast.Workflow;
import org.atmosphere.verifier.policy.Policy;
import org.atmosphere.verifier.prompt.PlanPromptBuilder;
import org.atmosphere.verifier.prompt.WorkflowJsonParser;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.atmosphere.verifier.ast.Workflow.branch;
import static org.atmosphere.verifier.ast.Workflow.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JSON wire format of delegate, fan-out and human-gate steps, and the
 * prompt that offers them.
 */
class WorkflowJsonOrchestrationTest {

    private final WorkflowJsonParser parser = new WorkflowJsonParser();

    @Test
    void everyStepKindParsesToTheBuilderTree() {
        String json = """
                {
                  "goal": "Assess",
                  "steps": [
                    { "label": "emails", "toolName": "fetch_emails",
                      "arguments": { "folder": "inbox" }, "resultBinding": "emails" },
                    { "label": "research",
                      "branches": [
                        { "agent": "market", "skill": "analyze",
                          "arguments": { "c": "@input.company" }, "resultBinding": "market" },
                        { "agent": "finance", "skill": "analyze",
                          "arguments": { "c": "@input.company" }, "resultBinding": "finance",
                          "outputType": "java.lang.String" }
                      ],
                      "gather": { "kind": "atLeast", "n": 1, "deadlineSeconds": 60 },
                      "resultBinding": "research" },
                    { "label": "risk", "agent": "risk", "skill": "score",
                      "arguments": { "findings": "@research" }, "resultBinding": "risk" },
                    { "label": "step-4", "condition": "risk.score >= 80",
                      "then": [ { "label": "step-5", "approvalPrompt": "Proceed?",
                                  "timeoutSeconds": 3600, "reviewers": ["alice"] } ],
                      "otherwise": [ { "label": "notify", "toolName": "send_email", "arguments": {} } ] },
                    { "label": "pick",
                      "branches": [ { "agent": "a", "skill": "x", "resultBinding": "k" } ],
                      "gather": { "kind": "firstWhere", "condition": "text.ok == true" },
                      "resultBinding": "picked" },
                    { "label": "step-8", "approvalPrompt": "Final?" }
                  ]
                }
                """;
        Workflow expected = Workflow.of("Assess")
                .call(PlanFixtures.FETCH, Map.of("folder", "inbox"), "emails")
                .fanOut("research", FanOutNode.Rule.atLeast(1).within(Duration.ofSeconds(60)),
                        branch("market", "analyze", Map.of("c", ref("input.company")), "market"),
                        branch("finance", "analyze", Map.of("c", ref("input.company")), "finance", String.class))
                .delegate("risk", "score", Map.of("findings", ref("research")), "risk", null)
                .when("risk.score >= 80",
                        then -> then.approve("Proceed?", Duration.ofHours(1), "alice"),
                        otherwise -> otherwise.call("notify", PlanFixtures.SEND, Map.of(), null))
                .step("pick", new FanOutNode(List.of(branch("a", "x", Map.of(), "k")),
                        FanOutNode.Rule.firstWhere("text.ok == true"), "picked"))
                .approve("Final?", null)
                .build();
        assertEquals(expected, parser.parse(json));
    }

    @Test
    void gatherKindsAndDefault() {
        assertEquals(FanOutNode.Rule.all(), ruleOf("null"));
        assertEquals(FanOutNode.Rule.all(), ruleOf("{ \"kind\": \"all\" }"));
        assertEquals(FanOutNode.Rule.first(), ruleOf("{ \"kind\": \"first\" }"));
        assertEquals(FanOutNode.Rule.all().within(Duration.ofSeconds(5)), ruleOf("{ \"deadlineSeconds\": 5 }"));
    }

    private FanOutNode.Rule ruleOf(String gather) {
        String json = """
                { "goal": "g", "steps": [ { "label": "f",
                  "branches": [ { "agent": "a", "skill": "x", "resultBinding": "k" } ],
                  "gather": %s, "resultBinding": "out" } ] }
                """.formatted(gather);
        return ((FanOutNode) parser.parse(json).steps().get(0).node()).rule();
    }

    /** Models fill unused required fields with nulls and empty values. */
    @Test
    void toolStepWithEmptyPlaceholdersStillParses() {
        String json = """
                { "goal": "g", "steps": [ {
                    "label": "fetch", "toolName": "fetch_emails", "arguments": {}, "resultBinding": "e",
                    "condition": "", "then": [], "otherwise": null,
                    "agent": "", "skill": null, "outputType": "", "branches": [], "gather": null,
                    "approvalPrompt": "", "timeoutSeconds": null, "reviewers": [] } ] }
                """;
        assertEquals(Workflow.of("g").call("fetch", PlanFixtures.FETCH, Map.of(), "e").build(), parser.parse(json));
    }

    @Test
    void stepWithTwoShapesIsRefused() {
        String json = """
                { "goal": "g", "steps": [ { "label": "x", "toolName": "fetch_emails",
                  "agent": "a", "skill": "b" } ] }
                """;
        var ex = assertThrows(StructuredOutputParser.StructuredOutputException.class, () -> parser.parse(json));
        assertTrue(ex.getMessage().contains("more than one step shape"), ex::getMessage);
    }

    /** A field of another shape counts toward it even beside the field that names the shape. */
    @Test
    void aToolStepCarryingTheFieldsOfAnotherShapeIsRefused() {
        for (String extra : List.of(
                "\"timeoutSeconds\": 3600",
                "\"reviewers\": [\"alice\"]",
                "\"then\": [ { \"label\": \"t\", \"approvalPrompt\": \"go?\" } ]",
                "\"otherwise\": [ { \"label\": \"o\", \"approvalPrompt\": \"go?\" } ]",
                "\"gather\": { \"kind\": \"all\" }")) {
            String json = "{ \"goal\": \"g\", \"steps\": [ { \"label\": \"x\", \"toolName\": \"fetch_emails\", "
                    + extra + " } ] }";
            var ex = assertThrows(StructuredOutputParser.StructuredOutputException.class, () -> parser.parse(json),
                    json);
            assertTrue(ex.getMessage().contains("more than one step shape"), ex::getMessage);
        }
        // A shape named only by a field it needs a partner for is a typed error.
        String thenOnly = "{ \"goal\": \"g\", \"steps\": [ { \"label\": \"x\", "
                + "\"then\": [ { \"label\": \"t\", \"approvalPrompt\": \"go?\" } ] } ] }";
        assertThrows(StructuredOutputParser.StructuredOutputException.class, () -> parser.parse(thenOnly));
    }

    @Test
    void aFanOutDeadlineIsCappedLikeAGateTimeout() {
        assertThrows(IllegalArgumentException.class, () -> FanOutNode.Rule.all().within(Duration.ofDays(31)));
        assertEquals(Duration.ofDays(30), FanOutNode.Rule.first().within(Duration.ofDays(30)).deadline());
        String json = "{ \"goal\": \"g\", \"steps\": [ { \"label\": \"f\", \"branches\": [ { \"agent\": \"a\", "
                + "\"skill\": \"x\", \"resultBinding\": \"k\" } ], \"gather\": { \"kind\": \"all\", "
                + "\"deadlineSeconds\": " + Duration.ofDays(31).toSeconds() + " }, \"resultBinding\": \"o\" } ] }";
        assertThrows(StructuredOutputParser.StructuredOutputException.class, () -> parser.parse(json));
        String huge = json.replace(String.valueOf(Duration.ofDays(31).toSeconds()), String.valueOf(Long.MAX_VALUE));
        assertThrows(StructuredOutputParser.StructuredOutputException.class, () -> parser.parse(huge));
    }

    @Test
    void invalidNodesBecomeTypedParseErrors() {
        for (String step : List.of(
                "{ \"label\": \"d\", \"agent\": \"a.b\", \"skill\": \"x\" }",
                "{ \"label\": \"d\", \"agent\": \"a\" }",
                "{ \"label\": \"f\", \"branches\": [ { \"agent\": \"a\", \"skill\": \"x\", \"resultBinding\": \"k\" },"
                        + " { \"agent\": \"b\", \"skill\": \"y\", \"resultBinding\": \"k\" } ], \"resultBinding\": \"o\" }",
                "{ \"label\": \"f\", \"branches\": [ { \"agent\": \"a\", \"skill\": \"x\", \"resultBinding\": \"k\" } ],"
                        + " \"gather\": { \"kind\": \"firstWhere\", \"condition\": \"nonsense\" }, \"resultBinding\": \"o\" }",
                "{ \"label\": \"f\", \"branches\": [ { \"agent\": \"a\", \"skill\": \"x\", \"resultBinding\": \"k\" } ],"
                        + " \"gather\": { \"kind\": \"atLeast\", \"n\": 2 }, \"resultBinding\": \"o\" }",
                "{ \"label\": \"f\", \"branches\": [ { \"agent\": \"a\", \"skill\": \"x\", \"resultBinding\": \"k\" } ],"
                        + " \"gather\": { \"kind\": \"most\" }, \"resultBinding\": \"o\" }",
                "{ \"label\": \"g\", \"approvalPrompt\": \"ok?\", \"timeoutSeconds\": 0 }")) {
            String json = "{ \"goal\": \"g\", \"steps\": [ " + step + " ] }";
            assertThrows(StructuredOutputParser.StructuredOutputException.class, () -> parser.parse(json), json);
        }
    }

    @Test
    void toolOnlySchemaLeavesFleetFieldsOut() {
        assertFalse(parser.schemaInstructions().contains("approvalPrompt"));
        assertEquals(parser.schemaInstructions(), parser.schemaInstructions(false));
        String full = parser.schemaInstructions(true);
        for (String field : List.of("agent", "skill", "branches", "gather", "approvalPrompt",
                "timeoutSeconds", "reviewers", "deadlineSeconds")) {
            assertTrue(full.contains("\"" + field + "\""), () -> field + " missing from " + full);
        }
    }

    @Test
    void promptOffersFleetStepsOnlyWhenTheAllowlistNamesAgentSkills() {
        var registry = PlanFixtures.registryWithFixtureTools();
        String toolOnly = new PlanPromptBuilder(
                Policy.allowlist("p", PlanFixtures.FETCH, PlanFixtures.SUMMARIZE), registry).build("g");
        assertFalse(toolOnly.contains("agent skills"));
        assertFalse(toolOnly.contains("approvalPrompt"));

        String fleet = new PlanPromptBuilder(
                Policy.allowlist("p", PlanFixtures.FETCH, "research.*", "risk.score"), registry).build("g");
        assertTrue(fleet.contains("- research.*\n"), fleet);
        assertTrue(fleet.contains("- risk.score\n"), fleet);
        assertTrue(fleet.contains("\"approvalPrompt\""), fleet);
        assertTrue(fleet.contains("fan-out step"), fleet);
    }
}
