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
package org.atmosphere.cpr;

import org.atmosphere.inject.AtmosphereConfigAware;

/**
 * Intercept the dispatch of {@link AtmosphereResource} before they get dispatched to {@link AtmosphereHandler}s.
 * An implementation of this class can intercept the dispatch and modify the AtmosphereResource and its
 * associated {@link AtmosphereRequest} and {@link AtmosphereResponse}.
 * <p/>
 * This class can be used to implement custom protocols like Server-Sent Events, Socket.IO, etc.
 *
 * @author Jeanfrancois Arcand
 */
public interface AtmosphereInterceptor extends AtmosphereConfigAware {

    /**
     * Invoked before an {@link AtmosphereResource} gets dispatched to {@link AtmosphereHandler}.
     *
     * @param r a {@link AtmosphereResource}
     * @return {@link Action#CONTINUE} or {@link Action#SUSPEND}
     *         to dispatch the {@link AtmosphereResource} to other {@link AtmosphereInterceptor} or {@link AtmosphereHandler}.
     *         Return {@link Action.TYPE#CANCELLED} to stop the processing.
     *         <p>
     *         An implementation that throws has the request refused, as nobody knows what it would have
     *         decided: neither the interceptors after it nor the {@link AtmosphereHandler} see the request. Over
     *         HTTP it is answered {@code 500} and is not suspended; a WebSocket being opened is closed; a
     *         WebSocket message is dropped and its connection stays open. Catch what must not refuse the request,
     *         such as the failure of an optional service.
     */
    Action inspect(AtmosphereResource r);

    /**
     * Invoked after an {@link AtmosphereResource} gets dispatched to {@link AtmosphereHandler}.
     * <p>
     * Also invoked when an interceptor after this one threw from {@link #inspect}, to release what this one's
     * {@code inspect} acquired: the request then carries {@link FrameworkConfig#REJECTED_REQUEST}, it can no longer
     * be suspended, and what it carries must be left alone. Not invoked on the interceptor that threw.
     * <p>
     * The request was decided on by now: an exception thrown here is logged, and refuses nothing.
     *
     * @param r a {@link AtmosphereResource}
     */
    void postInspect(AtmosphereResource r);

    /**
     * Clean the AtmosphereInterceptor when removed or when the Atmosphere is undeployed.
     */
    void destroy();
}
