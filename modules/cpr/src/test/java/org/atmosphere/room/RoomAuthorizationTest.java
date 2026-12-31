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
package org.atmosphere.room;

import org.atmosphere.config.managed.ManagedAtmosphereHandler;
import org.atmosphere.config.service.ManagedService;
import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.AsyncSupport;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.AtmosphereHandler;
import org.atmosphere.cpr.AtmosphereRequestImpl;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceImpl;
import org.atmosphere.cpr.AtmosphereResponseImpl;
import org.atmosphere.cpr.DefaultBroadcaster;
import org.atmosphere.cpr.DefaultBroadcasterFactory;
import org.atmosphere.room.auth.RoomAuth;
import org.atmosphere.room.auth.RoomAuthorizer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Who {@code @RoomAuth} lets do what in a room. */
class RoomAuthorizationTest {

    private final AtmosphereFramework framework = new AtmosphereFramework();
    private final AtmosphereConfig config = framework.getAtmosphereConfig();
    private RoomManager rooms;
    private final RoomProtocolInterceptor interceptor = new RoomProtocolInterceptor();

    @BeforeEach
    void setUp() {
        var factory = new DefaultBroadcasterFactory();
        factory.configure(DefaultBroadcaster.class, "NEVER", config);
        framework.setBroadcasterFactory(factory);
        rooms = RoomManager.getOrCreate(framework);
    }

    @AfterEach
    void tearDown() {
        rooms.destroyAll();
        framework.destroy();
    }

    @Test
    void anAuthorizerThatCannotBeCreatedLetsNobodyIn() throws Exception {
        framework.addAtmosphereHandler("/raw", new Unprotectable());
        interceptor.configure(config);
        send(resource(), "join");
        assertFalse(rooms.exists("lobby"), "a refused join does not create the room either");
    }

    @Test
    void theAuthorizerOfAManagedServiceDecides() throws Exception {
        framework.addAtmosphereHandler("/managed", new ManagedAtmosphereHandler().configure(config, new Managed()));
        interceptor.configure(config);
        readersOnly();
    }

    @Test
    void theAuthorizerOfASubclassOfTheHandlerDecides() throws Exception {
        framework.addAtmosphereHandler("/raw", new Raw() { });
        interceptor.configure(config);
        readersOnly();
    }

    @Test
    void aHandlerRegisteredAfterTheInterceptorIsProtected() throws Exception {
        interceptor.configure(config);
        framework.addAtmosphereHandler("/raw", new Raw());
        readersOnly();
    }

    @Test
    void aHandlerThatReplacesAnotherIsProtected() throws Exception {
        framework.addAtmosphereHandler("/raw", new Unannotated());
        interceptor.configure(config);
        send(resource(), "leave");
        framework.addAtmosphereHandler("/raw", new Raw());
        readersOnly();
    }

    @Test
    void aHandlerRegisteredAsAnotherIsRemovedIsProtected() throws Exception {
        framework.addAtmosphereHandler("/before", new Unannotated());
        interceptor.configure(config);
        framework.removeAtmosphereHandler("/before");
        framework.getAtmosphereHandlers().put("/raw",
                new org.atmosphere.cpr.AtmosphereHandlerWrapper(framework.getBroadcasterFactory(), new Raw(), "/raw", config));
        readersOnly();
    }

    @Test
    void allTheAuthorizersThatAHandlerInheritsHaveToAgree() throws Exception {
        framework.addAtmosphereHandler("/raw", new Inheriting());
        interceptor.configure(config);
        readersOnly();
    }

    @Test
    void anAuthorizerDeclaredOnAnInterfaceDecides() throws Exception {
        framework.addAtmosphereHandler("/raw", (AtmosphereHandler) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{Declaring.class}, (proxy, method, args) ->
                        method.getName().equals("hashCode") ? 1 : null));
        interceptor.configure(config);
        readersOnly();
    }

    @Test
    void whenSeveralAuthorizersAreDeclaredAllHaveToAgree() throws Exception {
        for (int i = 0; i < 20; i++) {
            framework.addAtmosphereHandler("/open/" + i, new Open());
        }
        framework.addAtmosphereHandler("/raw", new Raw());
        interceptor.configure(config);
        readersOnly();

        // As each new path of a templated @ManagedService does.
        int created = Everyone.CREATED.get();
        framework.addAtmosphereHandler("/open/later", new Open());
        interceptor.configure(config);
        readersOnly();
        assertEquals(created, Everyone.CREATED.get(), "an authorizer keeps its instance, and its state");
    }

    @Test
    void aMissingAuthorizerClassLetsNobodyIn() throws Exception {
        var name = Unprotectable.class.getName();
        var loader = new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String type, boolean resolve) throws ClassNotFoundException {
                if (type.equals(Failing.class.getName())) {
                    throw new ClassNotFoundException(type);
                }
                if (!type.equals(name) && !type.equals(Unannotated.class.getName())) {
                    return super.loadClass(type, resolve);
                }
                var loaded = findLoadedClass(type);
                if (loaded != null) {
                    return loaded;
                }
                try (var in = getResourceAsStream(type.replace('.', '/') + ".class")) {
                    var bytes = in.readAllBytes();
                    return defineClass(type, bytes, 0, bytes.length);
                } catch (java.io.IOException e) {
                    throw new ClassNotFoundException(type, e);
                }
            }
        };
        var constructor = loader.loadClass(name).getDeclaredConstructor();
        constructor.setAccessible(true);
        interceptor.configure(config);
        framework.addAtmosphereHandler("/raw", (AtmosphereHandler) constructor.newInstance());
        send(resource(), "join");
        assertFalse(rooms.exists("lobby"));
    }

    @Test
    void aClientThatIsNotInTheRoomHasNothingToLeave() throws Exception {
        interceptor.configure(config);
        send(resource(), "leave");
        assertFalse(rooms.exists("lobby"));

        send(resource(), "join");
        var heard = listen();
        send(resource(), "leave");
        assertEquals(List.of(), heard, "a stranger's leave is not announced");
        assertEquals(1, rooms.room("lobby").size());
    }

    /** May join and leave, but not send to the room. */
    private void readersOnly() throws Exception {
        var reader = resource();
        send(reader, "join");
        var room = rooms.room("lobby");
        assertTrue(room.contains(reader));

        var heard = listen();
        send(reader, "broadcast");
        send(reader, "typing");
        assertEquals(List.of(), heard, "neither a message nor a typing notice");

        send(reader, "leave");
        assertFalse(room.contains(reader), "a member may always leave");
    }

    private List<String> listen() {
        var heard = new CopyOnWriteArrayList<String>();
        rooms.room("lobby").joinVirtual(new VirtualRoomMember() {
            @Override
            public String id() {
                return "listener";
            }

            @Override
            public void onMessage(Room room, String senderId, Object message) {
                heard.add(String.valueOf(message));
            }
        });
        return heard;
    }

    private void send(AtmosphereResource r, String type) throws Exception {
        ((AtmosphereRequestImpl) r.getRequest()).body("{\"type\":\"" + type
                + "\",\"room\":\"lobby\",\"memberId\":\"alice\",\"data\":\"hi\",\"typing\":true}");
        assertEquals(Action.CANCELLED, interceptor.inspect(r));
    }

    @SuppressWarnings({"deprecation", "unchecked"}) // the mock of the generic AsyncSupport
    private AtmosphereResource resource() throws Exception {
        return new AtmosphereResourceImpl(config, framework.getBroadcasterFactory().get("r-" + System.nanoTime()),
                AtmosphereRequestImpl.newInstance(), AtmosphereResponseImpl.newInstance(), mock(AsyncSupport.class),
                new Unannotated());
    }

    public static class ReadersOnly implements RoomAuthorizer {
        @Override
        public boolean authorize(AtmosphereResource resource, String roomName, RoomAction action) {
            return action == RoomAction.JOIN;
        }
    }

    public static class Everyone implements RoomAuthorizer {
        static final java.util.concurrent.atomic.AtomicInteger CREATED = new java.util.concurrent.atomic.AtomicInteger();

        public Everyone() {
            CREATED.incrementAndGet();
        }

        @Override
        public boolean authorize(AtmosphereResource resource, String roomName, RoomAction action) {
            return true;
        }
    }

    public static class Failing implements RoomAuthorizer {
        public Failing() {
            throw new IllegalStateException("not configured");
        }

        @Override
        public boolean authorize(AtmosphereResource resource, String roomName, RoomAction action) {
            return true;
        }
    }

    @ManagedService(path = "/managed")
    @RoomAuth(authorizer = ReadersOnly.class)
    public static class Managed {
    }

    static class Unannotated implements AtmosphereHandler {
        @Override
        public void onRequest(AtmosphereResource resource) {
        }

        @Override
        public void onStateChange(AtmosphereResourceEvent event) {
        }

        @Override
        public void destroy() {
        }
    }

    @RoomAuth(authorizer = ReadersOnly.class)
    interface Declaring extends AtmosphereHandler {
    }

    @RoomAuth(authorizer = Everyone.class)
    interface DeclaringEveryone {
    }

    static class Inheriting extends Unannotated implements DeclaringEveryone, Declaring {
    }

    @RoomAuth(authorizer = Everyone.class)
    static class Open extends Unannotated {
    }

    @RoomAuth(authorizer = ReadersOnly.class)
    static class Raw extends Unannotated {
    }

    @RoomAuth(authorizer = Failing.class)
    static class Unprotectable extends Unannotated {
    }
}
