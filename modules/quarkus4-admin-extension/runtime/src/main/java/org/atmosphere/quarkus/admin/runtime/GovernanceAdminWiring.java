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
import org.atmosphere.admin.ai.GovernanceController;
import org.atmosphere.cpr.AtmosphereFramework;

/**
 * Wires the governance policy plane into the admin facade, as the Spring Boot 4
 * starter does. Without it {@code /api/admin/governance/check} allows every
 * call, whatever policies the application installed. Loaded only when
 * {@code atmosphere-ai} is present, like {@link CoordinatorAdminWiring}: the
 * controller links that module's types.
 */
final class GovernanceAdminWiring {

    private GovernanceAdminWiring() {
    }

    /** The controller reads the policies of {@code framework} on every call. */
    static void install(AtmosphereAdmin admin, AtmosphereFramework framework) {
        admin.setGovernanceController(new GovernanceController(framework));
    }
}
