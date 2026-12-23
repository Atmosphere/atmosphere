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
package org.atmosphere.spring.boot;

import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Application contexts for {@link AtmosphereConsoleInfoEndpoint} unit tests. */
final class ConsoleInfoTestContexts {

    private ConsoleInfoTestContexts() {
    }

    /**
     * A context holding no bean, so every capability probe of the console info
     * reports absent.
     */
    static ApplicationContext noBeans() {
        var context = mock(ApplicationContext.class);
        when(context.getClassLoader()).thenReturn(ConsoleInfoTestContexts.class.getClassLoader());
        when(context.getEnvironment()).thenReturn(new MockEnvironment());
        when(context.getBeanNamesForType(any(Class.class), anyBoolean(), anyBoolean()))
                .thenReturn(new String[0]);
        return context;
    }
}
