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
package org.atmosphere.spring.boot.park;

import org.atmosphere.config.service.AtmosphereInterceptorService;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereResource;

/**
 * Copies the {@code userId} query parameter into the {@code ai.userId}
 * request attribute, so a run of {@code ParkedRunRestartTest} has the resolved
 * principal parking needs (an anonymous run never parks) without a security
 * stack.
 */
@AtmosphereInterceptorService
public class ParkUserInterceptor extends AtmosphereInterceptorAdapter {

    @Override
    public Action inspect(AtmosphereResource resource) {
        var request = resource.getRequest();
        if (request != null && request.getAttribute("ai.userId") == null) {
            var userId = request.getParameter("userId");
            if (userId != null && !userId.isBlank()) {
                request.setAttribute("ai.userId", userId);
            }
        }
        return Action.CONTINUE;
    }
}
