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
package org.atmosphere.admin.ai;

import org.atmosphere.ai.AiRequest;
import org.atmosphere.ai.governance.GovernancePolicy;
import org.atmosphere.ai.governance.KillSwitchPolicy;
import org.atmosphere.ai.governance.PolicyAdmissionGate;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** The admin routes read and change the policies registered in {@code META-INF/services}. */
class GovernanceControllerServiceLoadedPolicyTest {

    @Test
    void theKillSwitchItArmsIsTheOneThatDecides(@TempDir Path classPath) throws Exception {
        var file = classPath.resolve("META-INF/services/" + GovernancePolicy.class.getName());
        Files.createDirectories(file.getParent());
        Files.writeString(file, KillSwitchPolicy.class.getName());
        var before = Thread.currentThread().getContextClassLoader();
        var framework = new AtmosphereFramework();
        try (var services = new URLClassLoader(new URL[]{classPath.toUri().toURL()}, before)) {
            Thread.currentThread().setContextClassLoader(services);
            var controller = new GovernanceController(framework);
            var message = Map.<String, Object>of("action", "chat", "context", Map.of("message", "hi"));

            assertEquals(1, controller.listPolicies().size());
            assertEquals(true, controller.check(message).get("allowed"));

            controller.armKillSwitch("an incident", "alice");
            assertEquals(false, controller.check(message).get("allowed"));
            assertInstanceOf(PolicyAdmissionGate.Result.Denied.class,
                    PolicyAdmissionGate.admit(framework, new AiRequest("hi")));

            controller.disarmKillSwitch();
            assertEquals(true, controller.check(message).get("allowed"));
        } finally {
            Thread.currentThread().setContextClassLoader(before);
            framework.destroy();
        }
    }
}
