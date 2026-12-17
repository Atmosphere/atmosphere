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

import java.util.List;

/**
 * What the plan verifier found in a plan, without running it.
 *
 * @param verified    {@code true} when nothing was found: the plan would be
 *                    dispatched
 * @param coordinator the coordinator whose fleet and policy it was checked
 *                    against
 * @param subject     the manifest id or the plan name
 * @param findings    each refusal: a manifest node the plan IR cannot express,
 *                    an agent outside the fleet, or a verifier violation
 */
public record PlanVerification(boolean verified, String coordinator, String subject, List<String> findings) {

    public PlanVerification {
        findings = findings != null ? List.copyOf(findings) : List.of();
    }
}
