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

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link AtmosphereResourceEvent} implementation.
 *
 * @author Jeanfrancois Arcand
 */
public class AtmosphereResourceEventImpl implements AtmosphereResourceEvent {

    // Was the remote connection closed.
    private final AtomicBoolean isCancelled;
    // Is Resumed on Timeout?
    private final AtomicBoolean isResumedOnTimeout;
    private volatile Throwable throwable;
    // The current message
    protected volatile Object message;
    protected volatile AtmosphereResourceImpl resource;
    private final AtomicBoolean isClosedByClient;
    private volatile String uuid;
    private final AtomicBoolean isClosedByApplication;
    // The status code of the WebSocket close that ended the resource; -1 when none did.
    private volatile int webSocketCloseCode = -1;
    // Whether the close message that ended the resource said its page is going away.
    private volatile boolean closedGoingAway;
    // The resource's own dispatch, shared by every event built for it.
    private final DisconnectDispatch disconnectDispatch;
    // The resource's own event when this one is of a single delivery; null otherwise.
    private final AtmosphereResourceEventImpl shared;

    public AtmosphereResourceEventImpl(AtmosphereResourceImpl resource) {
        this(resource, false, false, false, null);
    }

    public AtmosphereResourceEventImpl(AtmosphereResourceImpl resource, boolean isCancelled,
                                       boolean isResumedOnTimeout) {
        this(resource, isCancelled, isResumedOnTimeout, false, null);
    }

    public AtmosphereResourceEventImpl(AtmosphereResourceImpl resource, boolean isCancelled,
                                       boolean isResumedOnTimeout,
                                       Throwable throwable) {
        this(resource, isCancelled, isResumedOnTimeout, false, throwable);
    }

    public AtmosphereResourceEventImpl(AtmosphereResourceImpl resource,
                                       boolean isCancelled,
                                       boolean isResumedOnTimeout,
                                       boolean isClosedByClient,
                                       Throwable throwable) {
        this.shared = null;
        this.isCancelled = new AtomicBoolean(isCancelled);
        this.isResumedOnTimeout = new AtomicBoolean(isResumedOnTimeout);
        this.isClosedByClient = new AtomicBoolean(isClosedByClient);
        this.isClosedByApplication = new AtomicBoolean();
        this.resource = resource;
        this.throwable = throwable;
        uuid = resource.uuid();
        disconnectDispatch = disconnectDispatchOf(resource);
    }

    /**
     * The event of one delivery. A resource in several
     * broadcasters is delivered to by several threads, and has one event: each
     * delivery hands the handler its own, which carries its message and says
     * everything else as the resource's event does, then and later.
     */
    private AtmosphereResourceEventImpl(AtmosphereResourceEventImpl shared, Object message) {
        this.shared = shared;
        this.resource = shared.resource;
        this.message = message;
        uuid = shared.uuid;
        isCancelled = shared.isCancelled;
        isResumedOnTimeout = shared.isResumedOnTimeout;
        isClosedByClient = shared.isClosedByClient;
        isClosedByApplication = shared.isClosedByApplication;
        disconnectDispatch = shared.disconnectDispatch;
    }

    /** An event for one delivery to the resource this event is of. */
    AtmosphereResourceEventImpl forDelivery() {
        return new AtmosphereResourceEventImpl(shared != null ? shared : this, message);
    }

    /**
     * The UUID of the {@link AtmosphereResource} this event was created for.
     * Captured at construction time, so it remains available after
     * {@link #destroy()} has stripped the resource reference — containers
     * (Tomcat) can fire async error/cancel listeners with a recycled request,
     * and disconnect-cleanup paths need the resource identity even then.
     *
     * @return the originating resource UUID; never null
     */
    public String uuid() {
        return uuid;
    }

    /** Follow the resource this event is of to the uuid it was given. */
    void uuid(String renewed) {
        uuid = renewed;
    }

    private static DisconnectDispatch disconnectDispatchOf(AtmosphereResourceImpl resource) {
        var dispatch = resource.disconnectDispatch();
        // A mocked resource has none; the event then guards itself.
        return dispatch != null ? dispatch : new DisconnectDispatch();
    }

    /**
     * Claims the dispatch of the handler's disconnect callback (e.g.
     * {@code @Disconnect}) for this event's resource. A close and an in-flight
     * broadcast can both hand the handler a cancelled event: the close thread
     * runs the disconnect, and a broadcast that passed the broadcaster's
     * validity check just before the cancel delivers the same event again.
     * Only the first caller may dispatch (Invariant #2). The claim survives
     * {@link #destroy()}.
     *
     * A caller that claimed it must call {@link #disconnectDispatchDone()} once
     * the callback returns: the resource is not torn down while it runs.
     *
     * @return true if the disconnect was already dispatched, false if this
     * call claimed it
     */
    public boolean getAndSetDisconnectDispatched() {
        return !disconnectDispatch.claim();
    }

    /**
     * The disconnect callback this caller claimed with
     * {@link #getAndSetDisconnectDispatched()} has returned or thrown; a close
     * waiting to tear the resource down may proceed.
     */
    public void disconnectDispatchDone() {
        disconnectDispatch.done();
    }

    @Override
    public boolean isResuming() {
        var r = resource;
        return r == null || r.isResumed();
    }

    @Override
    public boolean isSuspended() {
        var r = resource;
        return r != null && r.isSuspended();
    }

    @Override
    public boolean isClosedByClient() {
        return isClosedByClient.get();
    }

    @Override
    public boolean isClosedByApplication() {
        return isClosedByApplication.get();
    }

    public AtmosphereResourceEventImpl setCloseByApplication(boolean b) {
        isClosedByApplication.set(b);
        return this;
    }

    @Override
    public Object getMessage() {
        return message;
    }

    @Override
    public AtmosphereResourceEventImpl setMessage(Object message) {
        this.message = message;
        if (shared != null) {
            // For code that reads it from the resource's own event.
            shared.message = message;
        }
        return this;
    }

    public AtmosphereResourceEventImpl isClosedByClient(boolean isClosedByClient) {
        this.isClosedByClient.set(isClosedByClient);
        return this;
    }

    /**
     * The status code of the WebSocket close that ended this event's resource:
     * {@code 1000} for a client that closed on purpose, {@code 1001} for a
     * browser leaving or reloading the page, {@code 1006} for a lost
     * connection. Both 1000 and 1001 report {@link #isClosedByClient()}; the
     * code is what tells a client that left from one that may come back.
     *
     * @return the close code, or {@code -1} when no WebSocket close ended the
     *         resource (an HTTP transport, or a resource still open)
     */
    public int webSocketCloseCode() {
        return shared != null ? shared.webSocketCloseCode() : webSocketCloseCode;
    }

    /**
     * Records the status code of the WebSocket close that ends this event's
     * resource; set before the disconnect is dispatched.
     *
     * @param closeCode the WebSocket close status code
     * @return this
     */
    public AtmosphereResourceEventImpl webSocketCloseCode(int closeCode) {
        if (shared != null) {
            shared.webSocketCloseCode(closeCode);
        } else {
            this.webSocketCloseCode = closeCode;
        }
        return this;
    }

    /**
     * Whether an HTTP transport's close message ended this event's resource with
     * {@link HeaderConfig#X_ATMOSPHERE_CLOSE_REASON} {@code going-away}: the page
     * that held the connection was hidden or unloaded (a reload, a navigation),
     * which a WebSocket reports with a 1001 close. Such a resource also reports
     * {@link #isClosedByClient()}; a close message without the reason is a client
     * that left on purpose.
     *
     * @return {@code true} when the close message said the page is going away
     */
    public boolean closedGoingAway() {
        return shared != null ? shared.closedGoingAway() : closedGoingAway;
    }

    /**
     * Records that the close message ending this event's resource said its page
     * is going away; set before the disconnect is dispatched.
     *
     * @param goingAway whether the page is going away
     * @return this
     */
    public AtmosphereResourceEventImpl closedGoingAway(boolean goingAway) {
        if (shared != null) {
            shared.closedGoingAway(goingAway);
        } else {
            this.closedGoingAway = goingAway;
        }
        return this;
    }

    @Override
    public boolean isResumedOnTimeout() {
        return isResumedOnTimeout.get();
    }

    @Override
    public boolean isCancelled() {
        return isCancelled.get();
    }

    public AtmosphereResourceEventImpl setCancelled(boolean isCancelled) {
        var r = resource;
        if (r != null) {
            r.setAction(new Action(Action.TYPE.CANCELLED, r.action().timeout()));
            this.isCancelled.set(isCancelled);
        }
        return this;
    }

    protected AtmosphereResourceEventImpl setIsResumedOnTimeout(boolean isResumedOnTimeout) {
        var r = resource;
        if (r != null) {
            r.setAction(new Action(Action.TYPE.TIMEOUT, r.action().timeout()));
            this.isResumedOnTimeout.set(isResumedOnTimeout);
        }
        return this;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;

        AtmosphereResourceEventImpl that = (AtmosphereResourceEventImpl) o;

        if (!isCancelled.equals(that.isCancelled)) return false;
        if (!isResumedOnTimeout.equals(that.isResumedOnTimeout))
            return false;
        if (!Objects.equals(message, that.message)) return false;
        if (!Objects.equals(resource, that.resource)) return false;
        if (!Objects.equals(throwable, that.throwable)) return false;

        return true;
    }

    @Override
    public int hashCode() {
        int result = isCancelled.hashCode();
        result = 31 * result + isResumedOnTimeout.hashCode();
        result = 31 * result + (throwable != null ? throwable.hashCode() : 0);
        result = 31 * result + (message != null ? message.hashCode() : 0);
        result = 31 * result + (resource != null ? resource.hashCode() : 0);
        return result;
    }

    @Override
    public Throwable throwable() {
        return shared != null ? shared.throwable() : throwable;
    }

    @Override
    public Broadcaster broadcaster() {
        var r = resource;
        return r != null ? r.getBroadcaster() : null;
    }

    @Override
    public AtmosphereResource getResource() {
        return resource;
    }

    public AtmosphereResourceEvent setThrowable(Throwable t) {
        if (shared != null) {
            shared.setThrowable(t);
        } else {
            this.throwable = t;
        }
        return this;
    }

    public AtmosphereResourceEvent destroy() {
        isCancelled.set(true);
        resource = null;
        message = null;
        return this;
    }

    @Override
    public String toString() {
        return "AtmosphereResourceEventImpl{" +
                " isCancelled=" + isCancelled +
                " isClosedByClient=" + isClosedByClient +
                " isClosedByApplication=" + isClosedByApplication +
                " webSocketCloseCode=" + webSocketCloseCode +
                " closedGoingAway=" + closedGoingAway +
                " isResumedOnTimeout=" + isResumedOnTimeout +
                " throwable=" + throwable +
                " resource=" + uuid +
                '}';
    }
}
