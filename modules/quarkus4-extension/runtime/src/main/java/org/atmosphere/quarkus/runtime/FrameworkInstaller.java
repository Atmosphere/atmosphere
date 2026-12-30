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
package org.atmosphere.quarkus.runtime;

import org.atmosphere.cpr.AtmosphereFramework;

/**
 * A CDI bean that installs something on the application's
 * {@link AtmosphereFramework} before it serves its first request. A
 * {@code StartupEvent} observer is too late for that: the HTTP server may
 * accept requests before it runs. Make the bean unremovable, nothing injects it.
 *
 * @since 4.0.84
 */
public interface FrameworkInstaller {

    /**
     * Called once per framework, when it is initialized and before it serves
     * a request. A failure is logged and leaves the other installers to run.
     *
     * @param framework the initialized framework
     */
    void install(AtmosphereFramework framework);
}
