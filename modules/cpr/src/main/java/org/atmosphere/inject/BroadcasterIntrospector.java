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
package org.atmosphere.inject;

import org.atmosphere.cpr.AtmosphereMappingException;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.Broadcaster;
import org.atmosphere.cpr.InternalChannels;
import org.atmosphere.inject.annotation.RequestScoped;
import org.atmosphere.util.ThreadLocalProxy;

import jakarta.inject.Named;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;

/**
 * {@link Broadcaster} and {@link Named} injection support.
 *
 * @author Jeanfrancois Arcand
 */
@RequestScoped
public class BroadcasterIntrospector extends InjectIntrospectorAdapter<Broadcaster> {
    private final ThreadLocal<String> nameLocal = new ThreadLocal<>();

    @Override
    public boolean supportedType(Type t) {
        return t instanceof Class<?> c && Broadcaster.class.isAssignableFrom(c);
    }

    @SuppressWarnings("rawtypes")
    @Override
    public Broadcaster injectable(AtmosphereResource r) {
        String named = nameLocal.get();

        if (named == null) {
            named = Broadcaster.ROOT_MASTER;
        }

        String s = (String) r.getRequest().getAttribute(Named.class.getName());
        int indx = named.indexOf("{");
        if (s != null && indx != -1) {
            named = named.substring(0, indx) + s;
            if (InternalChannels.isInternal(named)) {
                throw new AtmosphereMappingException("The request's path names a reserved broadcaster: " + named);
            }
        }

        final Broadcaster broadcaster = r.getAtmosphereConfig().getBroadcasterFactory().lookup(named, true);

        return (Broadcaster) Proxy.newProxyInstance(this.getClass().getClassLoader(),
                new Class[]{Broadcaster.class}, new ThreadLocalProxy<Broadcaster>() {
                    {
                        set(broadcaster);
                    }

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        return method.invoke(broadcaster, args);
                    }
                });
    }

    @Override
    @SuppressWarnings("rawtypes")
    public void introspectField(Class clazz, Field f) {
        if (f.isAnnotationPresent(Named.class)) {
            String name = f.getAnnotation(Named.class).value();

            if (name.isEmpty()) {
                name = f.getName();
            }
            nameLocal.set(name);
        }
    }
}
