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
package org.atmosphere.ai.nativeimage;

import org.atmosphere.nativeimage.NativeImageMetadataProvider;

import java.util.Collection;
import java.util.List;

/**
 * What {@code atmosphere-ai} needs in a native image: the service
 * interfaces it looks up with {@link java.util.ServiceLoader}, so a Quarkus native
 * build registers their providers (Quarkus does not register them on its own).
 */
public class AiNativeImageMetadataProvider implements NativeImageMetadataProvider {

    @Override
    public String name() {
        return "atmosphere-ai";
    }

    @Override
    public Collection<String> serviceInterfaces() {
        return List.of(
                "org.atmosphere.ai.AgentRuntime",
                "org.atmosphere.ai.AiGuardrail",
                "org.atmosphere.ai.AiMetrics",
                "org.atmosphere.ai.ContextProvider",
                "org.atmosphere.ai.ConversationPersistence",
                "org.atmosphere.ai.EmbeddingRuntime",
                "org.atmosphere.ai.StructuredOutputParser",
                "org.atmosphere.ai.bridge.ProtocolBridge",
                "org.atmosphere.ai.code.EvalEngine",
                "org.atmosphere.ai.cost.TokenPricing",
                "org.atmosphere.ai.decision.DecisionModel",
                "org.atmosphere.ai.facts.FactResolver",
                "org.atmosphere.ai.governance.GovernancePolicy",
                "org.atmosphere.ai.governance.PolicyParser",
                "org.atmosphere.ai.governance.acs.AcsPolicyEngine",
                "org.atmosphere.ai.governance.rag.InjectionClassifier",
                "org.atmosphere.ai.governance.scope.ScopeGuardrail",
                "org.atmosphere.ai.memory.LongTermMemoryProvider",
                "org.atmosphere.ai.processor.AiHandlerDecorator",
                "org.atmosphere.ai.prompt.PromptRegistry",
                "org.atmosphere.ai.tool.ToolPermissionPolicy",
                "org.atmosphere.ai.tool.ToolSandboxBinding",
                "org.atmosphere.ai.voice.RealtimeVoiceProvider",
                "org.atmosphere.ai.websearch.WebSearchEngine",
                "org.atmosphere.ai.workspace.AgentWorkspace");
    }
}
