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
package org.atmosphere.config.managed;

import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereHandlerWrapper;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereMappingException;
import org.atmosphere.cpr.AtmosphereRequest;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.cpr.HeaderConfig;
import org.atmosphere.interceptor.InvokationOrder;
import org.atmosphere.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.inject.Named;
import java.io.IOException;

/**
 * Abstract sealed base class for service interceptors that handle wildcard path routing
 * and path parameter injection for annotated Atmosphere services. Subclasses inspect
 * incoming requests and map them to the appropriate annotated handler.
 */
public abstract sealed class ServiceInterceptor extends AtmosphereInterceptorAdapter
        permits AtmosphereHandlerServiceInterceptor, ManagedServiceInterceptor {
    private final Logger logger = LoggerFactory.getLogger(ServiceInterceptor.class);

    protected AtmosphereConfig config;

    public ServiceInterceptor() {
    }

    @Override
    public void configure(AtmosphereConfig config) {
        this.config = config;
    }

    @Override
    public Action inspect(AtmosphereResource r) {
        AtmosphereHandlerWrapper w = null;
        AtmosphereMappingException refused = null;
        try {
            w = (AtmosphereHandlerWrapper)
                                        r.getRequest().getAttribute(FrameworkConfig.ATMOSPHERE_HANDLER_WRAPPER);

            // None when a WebSocketHandler is registered at a path no AtmosphereHandler maps.
            if (w != null && w.wildcardMapping()) {
                mapAnnotatedService(r.getRequest(), w);
            }
        } finally {
            if (w != null && w.needRequestScopedInjection()) {
                try {
                    Utils.inject(r);
                } catch (IllegalAccessException e) {
                    logger.error("", e);
                } catch (AtmosphereMappingException e) {
                    refused = e;
                }
            }
        }
        return refused == null ? Action.CONTINUE : notFound(r, refused);
    }

    /**
     * The path names a broadcaster the service may not be given: answered as a
     * path nothing is mapped to, before the service runs.
     */
    private Action notFound(AtmosphereResource r, AtmosphereMappingException refused) {
        logger.debug("Returning 404 for {}: {}", r.getRequest().getRequestURI(), refused.getMessage());
        r.getResponse().setStatus(404);
        r.getResponse().addHeader(HeaderConfig.X_ATMOSPHERE_ERROR, "Not Found");
        try {
            r.getResponse().flushBuffer();
        } catch (IOException e) {
            logger.debug("Could not answer {}", r.uuid(), e);
        }
        return Action.CANCELLED;
    }

    /**
     * Inspect the request and its mapped {@link org.atmosphere.cpr.AtmosphereHandler} to determine if the '{}' was used when defined the
     * annotation's path value. It will create a new {@link org.atmosphere.cpr.AtmosphereHandler} in case {} is detected .
     */
    protected void mapAnnotatedService(AtmosphereRequest request, AtmosphereHandlerWrapper w) {
        Broadcaster b = w.broadcaster();

        String path;
        boolean reMap = false;

        path = Utils.pathInfo(request);

        // Remove the Broadcaster with curly braces
        if (b.getID().contains("{")) {
            reMap = true;
            config.getBroadcasterFactory().remove(b.getID());
        }

        request.localAttributes().put(Named.class.getName(), path);

        mapAnnotatedService(reMap, path, request, w);
    }

    @Override
    public PRIORITY priority() {
        return InvokationOrder.AFTER_DEFAULT;
    }

    protected abstract void mapAnnotatedService(boolean reMap, String path, AtmosphereRequest request, AtmosphereHandlerWrapper w);
}
