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
package org.atmosphere.adminmcpws;

import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;

/**
 * Leaves Boot's Spring Security auto-configuration out of the servers this
 * module's tests boot. Spring Security is on the test classpath for {@link
 * AdminMcpWebSocketRoleTest}, which sets it up itself; auto-configured, it would
 * put a login in front of all the others. A filter rather than the
 * {@code spring.autoconfigure.exclude} property, which a test that sets it for
 * itself replaces.
 */
public final class NoSecurityAutoConfiguration implements AutoConfigurationImportFilter {

    @Override
    public boolean[] match(String[] candidates, AutoConfigurationMetadata metadata) {
        var keep = new boolean[candidates.length];
        for (var i = 0; i < candidates.length; i++) {
            // null: another filter left it out already
            keep[i] = candidates[i] == null
                    || !candidates[i].startsWith("org.springframework.boot.")
                    || !candidates[i].contains(".security.");
        }
        return keep;
    }
}
