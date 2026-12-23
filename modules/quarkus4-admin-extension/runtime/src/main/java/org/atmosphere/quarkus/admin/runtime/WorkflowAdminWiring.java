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
package org.atmosphere.quarkus.admin.runtime;

import org.atmosphere.admin.AtmosphereAdmin;
import org.atmosphere.admin.workflow.InMemoryWorkflowStore;
import org.atmosphere.admin.workflow.WorkflowController;
import org.atmosphere.admin.workflow.WorkflowEngine;
import org.atmosphere.admin.workflow.WorkflowEngines;
import org.atmosphere.cpr.AtmosphereFramework;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Wires the workflow authoring + execution surface (registre#1). Kept
 * out of {@link AdminProducer} because the {@link WorkflowEngine}s
 * reference the optional modules ({@code atmosphere-coordinator} for fleet
 * dispatch and plans, {@code atmosphere-ai} for approval gates): this class
 * is only loaded behind {@code Class.forName} guards for both, so its
 * constant pool never links when either is absent.
 */
final class WorkflowAdminWiring {

    private static final Logger logger = LoggerFactory.getLogger(WorkflowAdminWiring.class);

    private WorkflowAdminWiring() {
    }

    /**
     * Wires the engine {@code atmosphere.admin.workflow.engine} selects:
     * {@code plan} (the default) or {@code graph}.
     *
     * @throws IllegalArgumentException for any other value: startup fails
     */
    static void install(AtmosphereAdmin admin, AtmosphereFramework framework) {
        install(admin, framework, configuredEngine());
    }

    /**
     * Checks {@code atmosphere.admin.workflow.engine} without building an engine.
     *
     * @throws IllegalArgumentException when it names no engine
     */
    static void checkConfiguredEngine() {
        WorkflowEngines.select(configuredEngine());
    }

    static void install(AtmosphereAdmin admin, AtmosphereFramework framework, String configuredEngine) {
        // The engine dispatches saved manifests against the same live
        // fleet roster the coordinator controller reports.
        var engine = WorkflowEngines.create(configuredEngine, CoordinatorAdminWiring.fleetsSupplier(framework));
        // Created here, closed with the application: gates still waiting fail closed.
        framework.getAtmosphereConfig().shutdownHook(engine::close);
        if (framework.isDestroyed()) {
            // Registered while or after the framework was destroyed: the hook may never run.
            engine.close();
        }
        admin.setWorkflowController(new WorkflowController(
                new InMemoryWorkflowStore(), admin.authorizer(), admin.auditLog(), engine));
        logger.debug("Atmosphere Admin: Workflow controller wired (execution enabled, engine={})", engine.name());
    }

    /** The configured engine, or {@code null} (the default) when unset or no config backend is available. */
    private static String configuredEngine() {
        org.eclipse.microprofile.config.Config config;
        try {
            config = org.eclipse.microprofile.config.ConfigProvider.getConfig();
        } catch (RuntimeException e) {
            // No MicroProfile Config backend (unit tests, embedded fixtures): the default engine.
            logger.debug("No MicroProfile Config backend; {} takes its default", WorkflowEngine.PROPERTY, e);
            return null;
        }
        // Read outside the catch above: a value that names no engine fails startup.
        return config.getOptionalValue(WorkflowEngine.PROPERTY, String.class).orElse(null);
    }
}
