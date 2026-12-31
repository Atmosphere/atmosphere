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

import org.atmosphere.cache.BroadcastMessage;
import org.atmosphere.cache.CacheMessage;
import org.atmosphere.cpr.BroadcastFilter.BroadcastAction;
import org.atmosphere.inject.CallbackScope;
import org.atmosphere.interceptor.BackpressureInterceptor;
import org.atmosphere.lifecycle.LifecycleHandler;
import org.atmosphere.pool.PoolableBroadcasterFactory;
import org.atmosphere.util.Utils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import static org.atmosphere.cpr.ApplicationConfig.BACKWARD_COMPATIBLE_WEBSOCKET_BEHAVIOR;
import static org.atmosphere.cpr.ApplicationConfig.BROADCASTER_BACKPRESSURE_HIGH_WATER_MARK;
import static org.atmosphere.cpr.ApplicationConfig.BROADCASTER_BACKPRESSURE_POLICY;
import static org.atmosphere.cpr.ApplicationConfig.BROADCASTER_CACHE_STRATEGY;
import static org.atmosphere.cpr.ApplicationConfig.BROADCASTER_SHAREABLE_LISTENERS;
import static org.atmosphere.cpr.ApplicationConfig.BROADCASTER_WAIT_TIME;
import static org.atmosphere.cpr.ApplicationConfig.CACHE_MESSAGE_ON_IO_FLUSH_EXCEPTION;
import static org.atmosphere.cpr.ApplicationConfig.MAX_INACTIVE;
import static org.atmosphere.cpr.ApplicationConfig.OUT_OF_ORDER_BROADCAST;
import static org.atmosphere.cpr.ApplicationConfig.SUSPENDED_ATMOSPHERE_RESOURCE_UUID;
import static org.atmosphere.cpr.ApplicationConfig.WRITE_TIMEOUT;
import static org.atmosphere.cpr.FrameworkConfig.INJECTED_ATMOSPHERE_RESOURCE;


/**
 * The default {@link Broadcaster} implementation.
 * <p/>
 * Broadcast messages to suspended responses using the caller's Thread.
 * This basic {@link Broadcaster} use an {@link java.util.concurrent.ExecutorService}
 * to broadcast messages, hence the broadcast operation is asynchronous. Make sure
 * you block on {@link #broadcast(Object)}.get()} if you need synchronous operations.
 *
 * <h2>Lock Ordering</h2>
 * This class uses multiple locks to minimize contention. To prevent deadlocks,
 * locks <b>must</b> be acquired in the following order:
 * <ol>
 *   <li>{@code resourcesLock} — guards the {@code resources} collection and cache interactions</li>
 *   <li>{@code lock} — general state/lifecycle guard (destroy, setID)</li>
 *   <li>{@code awaitLock} — condition signaling only; used in finally-blocks for {@code awaitCondition.signalAll()}</li>
 *   <li>Per-resource lock from {@code resourceLocks} — fine-grained write serialization per {@link AtmosphereResource}</li>
 *   <li>{@code WriteQueue.lock} — per-queue monitoring flag</li>
 * </ol>
 * <p>
 * Note: {@link #setScope(SCOPE)} acquires {@code resourcesLock} then calls {@link #destroy()},
 * which acquires {@code lock}. No code path must acquire {@code lock} before {@code resourcesLock}.
 *
 * @author Jeanfrancois Arcand
 */
public class DefaultBroadcaster implements Broadcaster {
    public static final int POLLING_DEFAULT = 100;
    public static final String CACHED = DefaultBroadcaster.class.getName() + ".messagesCached";

    private static final Logger logger = LoggerFactory.getLogger(DefaultBroadcaster.class);
    private static final String DESTROYED = "This Broadcaster has been destroyed and cannot be used {} by invoking {}";
    private static final List<AtmosphereResourceEventListener> EMPTY_LISTENERS = new ArrayList<>();

    private final BroadcasterMembership membership = new BroadcasterMembership();
    private final BroadcasterLifecycle lifecycle = new BroadcasterLifecycle();

    /**
     * Backward-compatible reference to the underlying resource queue.
     * Subclasses (e.g. {@link org.atmosphere.util.ExcludeSessionBroadcaster}) may access this directly.
     */
    protected final ConcurrentLinkedQueue<AtmosphereResource> resources = membership.queue();
    protected volatile BroadcasterConfig bc;
    private static final int MAX_QUEUE_SIZE = 1_048_576;
    protected final BlockingQueue<Deliver> messages = new LinkedBlockingQueue<>(MAX_QUEUE_SIZE);
    protected Collection<BroadcasterListener> broadcasterListeners;

    protected final AtomicBoolean started = new AtomicBoolean(false);
    protected final AtomicBoolean initialized = new AtomicBoolean(false);
    protected final AtomicBoolean destroyed = new AtomicBoolean(false);

    protected volatile SCOPE scope = SCOPE.APPLICATION;
    protected volatile String name = DefaultBroadcaster.class.getSimpleName();
    protected final ConcurrentLinkedQueue<Deliver> delayedBroadcast = new ConcurrentLinkedQueue<>();
    /** The scheduled tasks of pending {@link #delayBroadcast(Object, long, TimeUnit)} calls. */
    private final ConcurrentHashMap<Deliver, Future<?>> delayedTasks = new ConcurrentHashMap<>();
    protected final ConcurrentLinkedQueue<Deliver> broadcastOnResume = new ConcurrentLinkedQueue<>();
    protected final ConcurrentHashMap<String, WriteQueue> writeQueues = new ConcurrentHashMap<>();
    protected final WriteQueue uniqueWriteQueue = new WriteQueue("-1");
    protected final AtomicInteger dispatchThread = new AtomicInteger();

    // Lock ordering: resourcesLock → lock → awaitLock → per-resource rLock → WriteQueue.lock
    private final ReentrantLock awaitLock = new ReentrantLock();
    private final Condition awaitCondition = awaitLock.newCondition();
    private final ReentrantLock lock = new ReentrantLock();
    private final ReentrantLock resourcesLock = new ReentrantLock();
    private final ConcurrentHashMap<AtmosphereResource, ReentrantLock> resourceLocks = new ConcurrentHashMap<>();

    protected volatile Future<?>[] notifierFuture;
    protected volatile Future<?>[] asyncWriteFuture;

    private volatile POLICY policy = POLICY.FIFO;
    private final AtomicLong maxSuspendResource = new AtomicLong(-1);
    private final AtomicBoolean requestScoped = new AtomicBoolean(false);
    protected volatile URI uri;
    protected volatile AtmosphereConfig config;
    private final AtomicBoolean outOfOrderBroadcastSupported = new AtomicBoolean(false);
    protected volatile int writeTimeoutInSecond = -1;
    protected volatile int waitTime = POLLING_DEFAULT;
    private volatile boolean backwardCompatible;
    private volatile boolean cacheOnIOFlushException = true;
    // Optional, config-gated backpressure drop policy applied on the per-resource async write path.
    // Null (the default) means no drop policy — the write queue is allowed to backlog and no message is dropped.
    private volatile BackpressureInterceptor backpressure;
    protected boolean sharedListeners;
    protected boolean candidateForPoolable;
    protected final String usingTokenIdForAttribute = UUID.randomUUID().toString();

    public DefaultBroadcaster() {
    }

    public Broadcaster initialize(String name, URI uri, AtmosphereConfig config) {
        this.name = name;
        this.uri = uri;
        this.config = config;

        bc = createBroadcasterConfig(config);
        String s = config.getInitParameter(BROADCASTER_CACHE_STRATEGY);
        if (s != null) {
            logger.warn("{} is no longer supported. Use BroadcastInterceptor instead. By default the original message will be cached.", BROADCASTER_CACHE_STRATEGY);
        }
        s = config.getInitParameter(OUT_OF_ORDER_BROADCAST);
        if (s != null) {
            outOfOrderBroadcastSupported.set(Boolean.parseBoolean(s));
        }

        s = config.getInitParameter(BROADCASTER_WAIT_TIME);
        if (s != null) {
            waitTime = Integer.parseInt(s);
        }

        s = config.getInitParameter(WRITE_TIMEOUT);
        if (s != null) {
            writeTimeoutInSecond = Integer.parseInt(s);
        }
        if (outOfOrderBroadcastSupported.get()) {
            logger.trace("{} supports Out Of Order Broadcast: {}", name, outOfOrderBroadcastSupported.get());
        }

        configureBackpressure(config);

        initialized.set(true);
        backwardCompatible = Boolean.parseBoolean(config.getInitParameter(BACKWARD_COMPATIBLE_WEBSOCKET_BEHAVIOR));
        cacheOnIOFlushException = config.getInitParameter(CACHE_MESSAGE_ON_IO_FLUSH_EXCEPTION, true);
        sharedListeners = config.getInitParameter(BROADCASTER_SHAREABLE_LISTENERS, false);

        if (sharedListeners) {
            broadcasterListeners = config.getBroadcasterFactory().broadcasterListeners();
        } else {
            broadcasterListeners = new ConcurrentLinkedQueue<>();
        }

        candidateForPoolable = config.getBroadcasterFactory() instanceof PoolableBroadcasterFactory;

        return this;
    }

    public Broadcaster initialize(String name, AtmosphereConfig config) {
        return initialize(name, URI.create("http://localhost"), config);
    }

    /**
     * Resolve the optional, config-gated backpressure drop policy. When
     * {@link ApplicationConfig#BROADCASTER_BACKPRESSURE_POLICY} is unset (the default) the write queue is allowed
     * to backlog and no message is ever dropped — this preserves the historical behavior and honors Correctness
     * Invariant #3 (never silently drop by default). When an operator explicitly configures a policy, the resolved
     * {@link BackpressureInterceptor} becomes the decision authority applied on the per-resource async write path.
     */
    private void configureBackpressure(AtmosphereConfig config) {
        String policyStr = config.getInitParameter(BROADCASTER_BACKPRESSURE_POLICY);
        if (policyStr == null || policyStr.trim().isEmpty()) {
            backpressure = null;
            return;
        }
        if (outOfOrderBroadcastSupported.get()) {
            logger.warn("{} ignores {}={}: the drop policy applies only to the per-resource (in-order) write queue",
                    name, BROADCASTER_BACKPRESSURE_POLICY, policyStr);
            backpressure = null;
            return;
        }
        int highWaterMark = config.getInitParameter(BROADCASTER_BACKPRESSURE_HIGH_WATER_MARK, 1000);
        BackpressureInterceptor bp = new BackpressureInterceptor();
        bp.configure(highWaterMark, BackpressureInterceptor.policyFromString(policyStr));
        backpressure = bp;
        logger.info("{} backpressure drop policy enabled: policy={}, highWaterMark={}", name, bp.policy(), bp.highWaterMark());
    }

    /**
     * Create {@link BroadcasterConfig}.
     *
     * @param config the {@link AtmosphereConfig}
     * @return an instance of {@link BroadcasterConfig}
     */
    protected BroadcasterConfig createBroadcasterConfig(AtmosphereConfig config) {
        return new BroadcasterConfig(config.framework().broadcasterFilters(), config, getID()).init();
    }

    @Override
    public void destroy() {
        lock.lock();
        try {
            logger.trace("Broadcaster {} will be pooled: {}", getID(), candidateForPoolable);
            if (!candidateForPoolable) {
                if (notifyOnPreDestroy()) return;

                logger.trace("Broadcaster {} is being destroyed and cannot be re-used. Policy was {}", getID(), policy);
                logger.trace("Broadcaster {} is being destroyed and cannot be re-used. Resources are {}", getID(), resources);

                if (destroyed.getAndSet(true)) return;

                started.set(false);

                releaseExternalResources();
                killReactiveThreads();

                if (bc != null) {
                    bc.destroy();
                }

                var lifecycleTask = lifecycle.currentLifecycleTask();
                if (lifecycleTask != null) {
                    lifecycleTask.cancel(false);
                }

                lifecycle.clearListeners();
                if (!sharedListeners) {
                    broadcasterListeners.clear();
                }
            }

            membership.clear();
            // Never delivered: release whoever waits on them, pooled or not.
            for (Deliver delayed : delayedTasks.keySet()) {
                cancelDelayedTask(delayed);
            }
            cancelPending(delayedBroadcast);
            cancelPending(broadcastOnResume);
            cancelPending(messages);
            for (WriteQueue writeQueue : writeQueues.values()) {
                drain(writeQueue);
            }
            writeQueues.clear();
            resourceLocks.clear();

            if (config.getBroadcasterFactory() != null) {
                config.getBroadcasterFactory().remove(this, this.getID());
            }
        } catch (Throwable t) {
            logger.error("Unexpected exception during Broadcaster destroy {}", getID(), t);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Collection<AtmosphereResource> getAtmosphereResources() {
        return membership.getResources();
    }

    @Override
    public void setScope(SCOPE scope) {
        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "setScope");
            return;
        }

        this.scope = scope;
        if (scope != SCOPE.REQUEST) {
            return;
        }

        logger.debug("Changing broadcaster scope for {}. This broadcaster will be destroyed.", getID());
        // Acquires resourcesLock then calls destroy() which acquires lock (lock ordering: resourcesLock → lock)
        resourcesLock.lock();
        try {
            try {
                // Next, we need to create a new broadcaster per resource.
                for (AtmosphereResource resource : resources) {
                    Broadcaster b = config.getBroadcasterFactory()
                            .get(getClass(), getClass().getSimpleName() + "/" + config.uuidProvider().generateUuid());

                    /**
                     * REQUEST_SCOPE means one BroadcasterCache per Broadcaster,
                     */
                    if (this instanceof DefaultBroadcaster) {
                        BroadcasterCache cache = config.framework().newClassInstance(BroadcasterCache.class, bc.getBroadcasterCache().getClass());
                        cache.configure(config);
                        b.getBroadcasterConfig().setBroadcasterCache(cache);
                    }

                    resource.setBroadcaster(b);
                    b.setScope(SCOPE.REQUEST);
                    if (resource.getAtmosphereResourceEvent().isSuspended()) {
                        b.addAtmosphereResource(resource);
                    }
                    logger.debug("Resource {} not using broadcaster {}", resource, b.getID());
                }

                // Do not destroy because this is a new Broadcaster
                if (resources.isEmpty()) {
                    return;
                }

                destroy();
            } catch (Exception e) {
                logger.error("Failed to set request scope for current resources", e);
            }
        } finally {
            resourcesLock.unlock();
        }
    }

    @Override
    public SCOPE getScope() {
        return scope;
    }

    @Override
    public void setID(String id) {
        lock.lock();
        try {
            if (id == null) {
                id = getClass().getSimpleName() + "/" + config.uuidProvider().generateUuid();
            }

            if (config.getBroadcasterFactory() == null)
                return; // we are shutdown or destroyed, but someone still reference

            Broadcaster b = config.getBroadcasterFactory().lookup(this.getClass(), id);
            if (b != null && b.getScope() == SCOPE.REQUEST) {
                throw new IllegalStateException("Broadcaster ID already assigned to SCOPE.REQUEST. Cannot change the id");
            } else if (b != null) {
                return;
            }

            config.getBroadcasterFactory().remove(this, name);
            this.name = id;
            config.getBroadcasterFactory().add(this, name);

            bc.broadcasterID(name);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Rename this Broadcaster without invoking it's associated {@link org.atmosphere.cpr.BroadcasterFactory}. This
     * method must be carefully used as it could easily create memory leak as the Broadcaster won't be removed
     * from its {@link org.atmosphere.cpr.BroadcasterFactory}.
     *
     * @param id the new name
     * @return this;
     */
    public Broadcaster rename(String id) {
        this.name = id;
        return this;
    }

    @Override
    public String getID() {
        return name;
    }

    @Override
    public void resumeAll() {
        resourcesLock.lock();
        try {
            for (AtmosphereResource r : resources) {
                try {
                    r.resume();
                } catch (Exception t) {
                    logger.trace("resumeAll", t);
                } finally {
                    removeAtmosphereResource(r);
                }
            }
        } finally {
            resourcesLock.unlock();
        }
    }

    @Override
    public void releaseExternalResources() {
    }

    @Override
    public void setBroadcasterLifeCyclePolicy(final BroadcasterLifeCyclePolicy lifeCyclePolicy) {
        lifecycle.setPolicy(lifeCyclePolicy, this);
    }

    @Override
    public BroadcasterLifeCyclePolicy getBroadcasterLifeCyclePolicy() {
        return lifecycle.policy();
    }

    @Override
    public void addBroadcasterLifeCyclePolicyListener(BroadcasterLifeCyclePolicyListener b) {
        lifecycle.addLifeCycleListener(b);
    }

    @Override
    public void removeBroadcasterLifeCyclePolicyListener(BroadcasterLifeCyclePolicyListener b) {
        lifecycle.removeLifeCycleListener(b);
    }

    @Override
    public boolean isDestroyed() {
        return destroyed.get();
    }

    @Override
    public Future<Object> awaitAndBroadcast(Object t, long time, TimeUnit timeUnit) {
        if (resources.isEmpty()) {
            awaitLock.lock();
            try {
                logger.trace("Awaiting for AtmosphereResource for {} {}", time, timeUnit);
                awaitCondition.await(translateTimeUnit(time, timeUnit), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                logger.warn("awaitAndBroadcast", e);
                Thread.currentThread().interrupt();
                return null;
            } finally {
                awaitLock.unlock();
            }
        }
        return broadcast(t);
    }

    @Override
    public Broadcaster addBroadcasterListener(BroadcasterListener b) {
        if (!sharedListeners) {
            // ConcurrentLinkedQueue does not deduplicate; guard with atomic add-if-absent
            if (!broadcasterListeners.contains(b)) {
                broadcasterListeners.add(b);
            }
        }
        return this;
    }

    @Override
    public Broadcaster removeBroadcasterListener(BroadcasterListener b) {
        if (!sharedListeners) broadcasterListeners.remove(b);
        return this;
    }

    protected Runnable getBroadcastHandler() {
        return () -> {
            while (!isDestroyed()) {
                Deliver msg = null;
                try {
                    msg = messages.poll(waitTime, TimeUnit.MILLISECONDS);
                    if (msg == null) {
                        dispatchThread.decrementAndGet();
                        return;
                    }
                } catch (InterruptedException ex) {
                    logger.trace("{} got interrupted for Broadcaster {}", Thread.currentThread().getName(), getID());
                    logger.trace("", ex);
                    dispatchThread.decrementAndGet();
                    return;
                } finally {
                    if (msg != null && outOfOrderBroadcastSupported.get()) {
                        bc.getExecutorService().submit(getBroadcastHandler());
                    }
                }

                try {
                    logger.trace("{} is about to broadcast {}", getID(), msg);
                    push(msg);
                } catch (Error ex) {
                    throw ex;
                } catch (Throwable ex) {
                    if (!started.get() || destroyed.get()) {
                        logger.trace("Failed to submit broadcast handler runnable on shutdown for Broadcaster {}", getID(), ex);
                        dispatchThread.decrementAndGet();
                        return;
                    } else {
                        logger.warn("This message {} will be lost", msg);
                        logger.warn("Failed to submit broadcast handler runnable for Broadcaster {}", getID(), ex);
                    }
                } finally {
                    if (outOfOrderBroadcastSupported.get()) {
                        dispatchThread.decrementAndGet();
                        return;
                    }
                }
            }
        };
    }

    protected Runnable getAsyncWriteHandler(final WriteQueue writeQueue) {
        return () -> {
            while (!isDestroyed()) {
                AsyncWriteToken token;
                try {
                    token = writeQueue.queue.poll(waitTime, TimeUnit.MILLISECONDS);
                    if (token == null && !outOfOrderBroadcastSupported.get()) {
                        writeQueue.lock.lock();
                        try {
                            if (writeQueue.queue.isEmpty()) {
                                writeQueue.monitored.set(false);
                                writeQueues.remove(writeQueue.uuid);
                                return;
                            }
                        } finally {
                            writeQueue.lock.unlock();
                        }
                    } else if (token == null) {
                        return;
                    }
                } catch (InterruptedException ex) {
                    logger.trace("{} got interrupted for Broadcaster {}", Thread.currentThread().getName(), getID());
                    logger.trace("", ex);
                    return;
                } finally {
                    if (!bc.getAsyncWriteService().isShutdown() && outOfOrderBroadcastSupported.get()) {
                        bc.getAsyncWriteService().submit(getAsyncWriteHandler(writeQueue));
                    }
                }

                // A message left the per-resource write queue — balance the backpressure pending count so a
                // configured drop policy tracks the live queue depth rather than leaking upward.
                BackpressureInterceptor bp = backpressure;
                if (bp != null && token != null && token.resource != null && !outOfOrderBroadcastSupported.get()) {
                    bp.messageDelivered(token.resource.uuid());
                }

                // Shield us from https://github.com/Atmosphere/atmosphere/issues/1187
                if (token != null && token.resource != null) {
                    ReentrantLock rLock = resourceLocks.computeIfAbsent(token.resource, k -> new ReentrantLock());
                    rLock.lock();
                    try {
                        try {
                            logger.trace("About to write to {}", token.resource);
                            executeAsyncWrite(token);
                        } catch (Throwable ex) {
                            if (!started.get() || destroyed.get()) {
                                logger.trace("Failed to execute a write operation. Broadcaster is destroyed or not yet started for Broadcaster {}", getID(), ex);
                                return;
                            } else {
                                try {
                                    logger.warn("This message {} will be lost for AtmosphereResource {}, adding it to the BroadcasterCache",
                                            token.originalMessage, token.resource != null ? token.resource.uuid() : "null");
                                    cacheLostMessage(token.resource, token, true);
                                } finally {
                                    removeWrittenResource(token.resource);
                                    logger.warn("Failed to execute a write operation for Broadcaster {}", getID(), ex);
                                }
                            }
                        } finally {
                            if (!bc.getAsyncWriteService().isShutdown() && outOfOrderBroadcastSupported.get()) {
                                return;
                            }
                        }
                    } finally {
                        rLock.unlock();
                    }
                }
            }
        };
    }

    protected void start() {
        if (!initialized.get()) {
            logger.warn("Broadcaster {} not initialized", getID());
        }

        if (destroyed.get()) return;

        if (!started.getAndSet(true)) {
            bc.getBroadcasterCache().start();

            // Only start if we know a child haven't started them.
            if (notifierFuture == null && asyncWriteFuture == null) {
                spawnReactor();
            }
        }
    }

    protected void spawnReactor() {
        killReactiveThreads();

        int threads = outOfOrderBroadcastSupported.get() ? reactiveThreadsCount() : 1;
        notifierFuture = new Future<?>[threads];

        if (outOfOrderBroadcastSupported.get()) {
            asyncWriteFuture = new Future<?>[threads];
            for (int i = 0; i < threads; i++) {
                notifierFuture[i] = bc.getExecutorService().submit(getBroadcastHandler());
                asyncWriteFuture[i] = bc.getAsyncWriteService().submit(getAsyncWriteHandler(uniqueWriteQueue));
            }
        } else {
            notifierFuture[0] = bc.getExecutorService().submit(getBroadcastHandler());
        }
        dispatchThread.set(threads);
    }

    protected void killReactiveThreads() {
        if (notifierFuture != null) {
            for (Future<?> f : notifierFuture) {
                if (f != null)
                    f.cancel(false);
            }
        }

        if (asyncWriteFuture != null) {
            for (Future<?> f : asyncWriteFuture) {
                if (f != null)
                    f.cancel(false);
            }
        }
    }

    /**
     * Return the default number of reactive threads that will be waiting for work when a broadcast operation
     * is executed.
     *
     * @return the default number of reactive threads
     */
    protected int reactiveThreadsCount() {
        return Runtime.getRuntime().availableProcessors() * 2;
    }

    protected void push(Deliver deliver) {
        if (destroyed.get()) {
            return;
        }

        deliverPush(deliver, true);
    }

    protected void deliverPush(Deliver deliver, boolean rec) {
        lifecycle.recentActivity().set(true);

        Object prevMessage = deliver.message;
        if (rec && !delayedBroadcast.isEmpty()) {
            var i = delayedBroadcast.iterator();
            var b = new StringBuilder();
            while (i.hasNext()) {
                Deliver e = i.next();
                e.future.cancel(true);
                try {
                    // Append so we do a single flush
                    if (e.message instanceof String msg
                            && deliver.message instanceof String) {
                        b.append(msg);
                    } else {
                        deliverPush(e, false);
                    }
                } finally {
                    i.remove();
                }
            }

            if (b.length() > 0) {
                deliver.message = b.append(deliver.message).toString();
            }
        }

        Object finalMsg = callable(deliver.message);
        if (finalMsg == null) {
            logger.error("Callable exception. Please catch all exceptions from your callable. Message {} will be lost and all AtmosphereResource " +
                    "associated with this Broadcaster resumed.", deliver.message);
            undelivered(deliver);
            switch (deliver.type) {
                case ALL -> {
                    resourcesLock.lock();
                    try {
                        for (AtmosphereResource r : resources) {
                            if (Utils.resumableTransport(r.transport()))
                                try {
                                    r.resume();
                                } catch (Exception t) {
                                    logger.trace("resumeAll", t);
                                }
                        }
                    } finally {
                        resourcesLock.unlock();
                    }
                }
                case RESOURCE -> deliver.resource.resume();
                case SET -> {
                    for (AtmosphereResource r : deliver.resources) {
                        r.resume();
                    }
                }
            }
            return;
        }

        Object prevM = deliver.originalMessage;
        deliver.originalMessage = (deliver.originalMessage != deliver.message ? callable(deliver.originalMessage) : finalMsg);

        if (deliver.originalMessage == null) {
            logger.trace("Broadcasted message was null {}", prevM);
            undelivered(deliver);
            return;
        }

        deliver.message = finalMsg;

        Map<String, CacheMessage> cacheForSet = deliver.type == Deliver.TYPE.SET ? new HashMap<>() : null;
        List<AtmosphereResource> targets = null;
        // We cache first, and if the broadcast succeed, we will remove it.
        switch (deliver.type) {
            case ALL -> {
                // Cache and snapshot the members together: a rejoin (cacheAndSuspend) reads the
                // cache and re-adds its member under this lock, so the message reaches it one way.
                resourcesLock.lock();
                try {
                    deliver.cache = bc.getBroadcasterCache().addToCache(getID(), BroadcasterCache.NULL, new BroadcastMessage(deliver.originalMessage));
                    targets = new ArrayList<>(resources);
                } finally {
                    resourcesLock.unlock();
                }
            }
            case RESOURCE ->
                deliver.cache = bc.getBroadcasterCache().addToCache(getID(), deliver.resource.uuid(), new BroadcastMessage(deliver.originalMessage));
            case SET -> {
                for (AtmosphereResource r : deliver.resources) {
                    cacheForSet.put(r.uuid(), bc.getBroadcasterCache().addToCache(getID(), r.uuid(), new BroadcastMessage(deliver.originalMessage)));
                }
            }
        }

        notifyOnMessage(deliver);
        if (resources.isEmpty()) {
            logger.trace("No resource available for {} and message {}", getID(), finalMsg);
            undelivered(deliver);
            if (cacheForSet != null) {
                cacheForSet.clear();
            }
            return;
        }

        try {
            if (logger.isTraceEnabled()) {
                for (AtmosphereResource r : resources) {
                    logger.trace("AtmosphereResource {} available for {}", r.uuid(), deliver.message);
                }
            }

            boolean hasFilters = bc.hasPerRequestFilters();
            Object beforeProcessingMessage = deliver.message;
            switch (deliver.type) {
                case ALL -> {
                    var count = new AtomicInteger(targets.size());
                    int reached = 0;

                    try {
                        for (AtmosphereResource r : targets) {
                            reached++;
                            deliver.message = beforeProcessingMessage;
                            boolean deliverMessage = perRequestFilter(r, deliver);

                            if (endBroadcast(deliver, r, deliver.cache, deliverMessage)) continue;

                            if (deliver.writeLocally) {
                                queueWriteIO(r, hasFilters ? new Deliver(r, deliver) : deliver, count);
                            }
                        }
                    } finally {
                        // A resource that left between broadcast() and now holds a share of the future.
                        if (deliver.future != null) {
                            deliver.future.reached(reached);
                        }
                    }
                }
                case RESOURCE -> {
                    boolean deliverMessage = perRequestFilter(deliver.resource, deliver);

                    if (endBroadcast(deliver, deliver.resource, deliver.cache, deliverMessage)) return;

                    if (deliver.writeLocally) {
                        queueWriteIO(deliver.resource, deliver, new AtomicInteger(1));
                    }
                }
                case SET -> {
                    var count = new AtomicInteger(deliver.resources.size());

                    for (AtmosphereResource r : deliver.resources) {
                        deliver.message = beforeProcessingMessage;
                        boolean deliverMessage = perRequestFilter(r, deliver);

                        CacheMessage cacheMsg = cacheForSet.remove(r.uuid());

                        if (endBroadcast(deliver, r, cacheMsg, deliverMessage)) continue;

                        if (deliver.writeLocally) {
                            queueWriteIO(r, new Deliver(r, deliver, cacheMsg), count);
                        }
                    }
                }
            }

            deliver.message = prevMessage;
        } catch (InterruptedException ex) {
            logger.debug(ex.getMessage(), ex);
            if (cacheForSet != null) {
                cacheForSet.clear();
            }
        }
    }

    protected boolean endBroadcast(Deliver deliver, AtmosphereResource r, CacheMessage cacheMsg, boolean deliverMessage) {
        if (!deliverMessage || deliver.message == null) {
            logger.debug("Skipping broadcast delivery {} for resource {} ", deliver.message, deliver.resource != null ? deliver.resource.uuid() : "null");
            bc.getBroadcasterCache().clearCache(getID(), r.uuid(), cacheMsg);
            entryDone(deliver.future);

            return true;
        }
        return false;
    }

    protected void queueWriteIO(AtmosphereResource r, Deliver deliver, AtomicInteger count) throws InterruptedException {
        if (deliver.async) {
            // The onStateChange/onRequest may change the isResumed value, hence we need to make sure only one thread flip
            // the switch to garantee the Entry will be cached in the order it was broadcasted.
            // Without synchronizing we may end up with a out of order BroadcasterCache queue.
            if (!bc.getBroadcasterCache().getClass().equals(BroadcasterCache.DEFAULT.getClass())) {
                if (r.isResumed() || r.isCancelled()) {
                    // The message was cached before delivery and stays there: the cache hands it
                    // to the next resource of this uuid added here (a long-polling client's next poll).
                    logger.trace("AtmosphereResource {} has been resumed or cancelled, unable to Broadcast message {}", r.uuid(), deliver.message);
                    writeDropped(deliver.future, count);
                    return;
                }
            }

            var w = new AsyncWriteToken(r, deliver.message, deliver.future, deliver.originalMessage, deliver.cache, count);
            if (!outOfOrderBroadcastSupported.get()) {
                WriteQueue writeQueue = writeQueues.computeIfAbsent(r.uuid(), k -> new WriteQueue(r.uuid()));

                if (!applyBackpressure(r, writeQueue)) {
                    // DROP_NEWEST / DISCONNECT: the incoming message is rejected and must not be queued.
                    writeDropped(deliver.future, count);
                    return;
                }
                writeQueue.queue.put(w);
                writeQueue.lock.lock();
                try {
                    if (!writeQueue.monitored.getAndSet(true)) {
                        logger.trace("Broadcaster {} is about to queueWriteIO for AtmosphereResource {}", name, r.uuid());
                        bc.getAsyncWriteService().submit(getAsyncWriteHandler(writeQueue));
                    }
                } finally {
                    writeQueue.lock.unlock();
                }
            } else {
                uniqueWriteQueue.queue.offer(w);
            }
        } else {
            executeBlockingWrite(r, deliver, count);
        }
    }

    /**
     * Apply the configured backpressure drop policy (if any) to an incoming message for the given resource's
     * per-resource write queue. Returns {@code true} if the incoming message should be enqueued (the default and
     * the DROP_OLDEST case, after evicting the oldest queued message), {@code false} if the incoming message must be
     * dropped (DROP_NEWEST) or the slow client disconnected (DISCONNECT).
     * <p>
     * When no policy is configured this always returns {@code true} — the write queue is allowed to backlog and no
     * message is dropped (Correctness Invariant #3: never silently drop by default).
     *
     * @param r          the target resource
     * @param writeQueue the resource's per-resource write queue
     * @return whether the incoming message should be enqueued
     */
    boolean applyBackpressure(AtmosphereResource r, WriteQueue writeQueue) {
        BackpressureInterceptor bp = backpressure;
        if (bp == null) {
            return true;
        }

        String uuid = r.uuid();
        if (bp.allowMessage(uuid)) {
            // Under the mark, or DROP_OLDEST over the mark (allowMessage keeps the newest). For DROP_OLDEST we must
            // physically evict the oldest queued message so the queue stays bounded and the pending count balances.
            if (bp.policy() == BackpressureInterceptor.Policy.DROP_OLDEST
                    && writeQueue.queue.size() >= bp.highWaterMark()) {
                AsyncWriteToken oldest = writeQueue.queue.poll();
                if (oldest != null) {
                    bp.messageDelivered(uuid);
                    writeDropped(oldest.future, oldest.count);
                    logger.warn("Backpressure DROP_OLDEST on Broadcaster {}: evicted oldest queued message for "
                                    + "AtmosphereResource {} (queueDepth={}, highWaterMark={})",
                            name, uuid, writeQueue.queue.size(), bp.highWaterMark());
                }
            }
            return true;
        }

        // allowMessage() returned false: DROP_NEWEST or DISCONNECT.
        if (bp.policy() == BackpressureInterceptor.Policy.DISCONNECT) {
            logger.warn("Backpressure DISCONNECT on Broadcaster {}: disconnecting slow AtmosphereResource {} "
                    + "(highWaterMark={})", name, uuid, bp.highWaterMark());
            try {
                r.close();
            } catch (IOException e) {
                logger.trace("Error closing slow AtmosphereResource {} for Broadcaster {}", uuid, name, e);
            }
        } else {
            logger.warn("Backpressure DROP_NEWEST on Broadcaster {}: dropped incoming message for "
                    + "AtmosphereResource {} (highWaterMark={})", name, uuid, bp.highWaterMark());
        }
        return false;
    }

    /**
     * @return the resolved backpressure drop-policy engine, or {@code null} when no policy is configured
     */
    BackpressureInterceptor backpressurePolicy() {
        return backpressure;
    }

    protected void executeBlockingWrite(AtmosphereResource r, Deliver deliver, AtomicInteger count) throws InterruptedException {
        // We deliver using the calling thread.
        ReentrantLock rLock = resourceLocks.computeIfAbsent(r, k -> new ReentrantLock());
        rLock.lock();
        try {
            executeAsyncWrite(new AsyncWriteToken(r, deliver.message, deliver.future, deliver.originalMessage, deliver.cache, count));
        } finally {
            rLock.unlock();
        }
    }

    public final static class WriteQueue {
        final BlockingQueue<AsyncWriteToken> queue = new LinkedBlockingQueue<>();
        final AtomicBoolean monitored = new AtomicBoolean();
        final ReentrantLock lock = new ReentrantLock();
        final String uuid;

        WriteQueue(String uuid) {
            this.uuid = uuid;
        }

        public List<String> asString() {
            var l = new ArrayList<String>();
            for (AsyncWriteToken w : queue) {
                l.add(w.toString());
            }
            return l;
        }
    }

    protected boolean perRequestFilter(AtmosphereResource r, Deliver msg) {
        // A broadcaster#broadcast(msg,Set) may contains null value.
        if (r == null) {
            logger.trace("Null AtmosphereResource passed inside a Set");
            return false;
        }

        if (bc.hasPerRequestFilters()) {
            BroadcastAction a = bc.filter(r, msg.message, msg.originalMessage);
            if (a.action() == BroadcastAction.ACTION.ABORT) {
                return false;
            }
            msg.message = a.message();
        }
        return true;
    }

    private Object callable(Object msg) {
        if (msg instanceof Callable<?> c) {
            try {
                return c.call();
            } catch (Exception e) {
                logger.warn("Callable exception", e);
                return null;
            }
        }
        return msg;
    }

    protected void executeAsyncWrite(final AsyncWriteToken token) {
        boolean notifyListeners = true;
        boolean lostCandidate = false;
        boolean accepted = false;

        if (token.resource == null) {
            logger.trace("AsyncWriteToken has null resource — token already destroyed. Skipping write.");
            return;
        }

        AtmosphereResourceEventImpl event = (AtmosphereResourceEventImpl) token.resource.getAtmosphereResourceEvent();
        final AtmosphereResourceImpl r = (AtmosphereResourceImpl) token.resource;
        final boolean willBeResumed = r.endsWithMessage();
        boolean delivering = false;
        List<AtmosphereResourceEventListener> listeners = willBeResumed ? new ArrayList<>() : EMPTY_LISTENERS;
        final AtmosphereRequest request = r.getRequest(false);
        try {

            // Make sure we cache the message in case the AtmosphereResource has been cancelled, resumed or the client disconnected.
            if (!isAtmosphereResourceValid(r)) {
                logger.trace("AtmosphereResource {} state is invalid for Broadcaster {}. Message will be cached", r.uuid(), name);
                removeWrittenResource(r);
                return;
            }

            if (willBeResumed) {
                delivering = r.deliver();
                if (!delivering) {
                    // Not removed: it is still suspended, and the cache would take that for
                    // the application excluding the client. The resume to come removes it.
                    logger.trace("AtmosphereResource {} is being answered. Message will be cached", r.uuid());
                    return;
                }
            }

            // Only once the resource is accepted: a rejected token must not
            // overwrite the message of the event a closing resource shares.
            accepted = true;
            event = event.forDelivery().setMessage(token.msg);

            bc.getBroadcasterCache().clearCache(getID(), r.uuid(), token.cache);
            try {
                request.setAttribute(getID(), token.future);
                // The idle clock IdleResourceInterceptor sweeps. A WebSocket refreshes it
                // with every frame it sends, heartbeats included, and a write into a
                // half-open socket proves nothing: stamping it here would keep a dead
                // member of a busy room alive. The other transports send their messages and
                // heartbeats on separate requests, which leave the clock of the connection
                // the server writes to untouched, so the write is their refresh.
                if (r.transport() != AtmosphereResource.TRANSPORT.WEBSOCKET) {
                    request.setAttribute(MAX_INACTIVE, System.currentTimeMillis());
                }
                request.setAttribute(usingTokenIdForAttribute, token);

                if (willBeResumed && !r.atmosphereResourceEventListener().isEmpty()) {
                    listeners.addAll(r.atmosphereResourceEventListener());
                }
                var failure = event.throwable();
                prepareInvokeOnStateChange(r, event);
                // A handler that threw does not reach this catch: invokeOnStateChange hands
                // it to onException, which records it on the event.
                if (event.throwable() == failure) {
                    notifyOnDelivered(r, token.msg);
                }
            } catch (Error t) {
                throw t;
            } catch (Throwable t) {
                logger.debug("Invalid AtmosphereResource state {}. The connection has been remotely" +
                        " closed and message {} will be added to the configured BroadcasterCache for later retrieval", r.uuid(), event.getMessage());
                logger.trace("If you are using Tomcat 7.0.22 and lower, you're most probably hitting http://is.gd/NqicFT");
                logger.trace("ApplicationConfig.CACHE_MESSAGE_ON_IO_FLUSH_EXCEPTION {}", cacheOnIOFlushException, t);

                lostCandidate = cacheOnIOFlushException ? cacheOnIOFlushException : cacheMessageOnIOException(t);
                // The Request/Response associated with the AtmosphereResource has already been written and commited
                removeWrittenResource(r);
                r.leaveAllBroadcasters();
                event.setCancelled(true);
                event.setThrowable(t);
                r.setIsInScope(false);
                return;
            }
        } finally {
            try {
                if (notifyListeners) {
                    // Long Polling listener will be cleared when the resume() is called.
                    if (willBeResumed) {
                        // listeners is only filled for an accepted token
                        if (accepted) {
                            event.setMessage(token.msg);
                        }
                        for (AtmosphereResourceEventListener e : listeners) {
                            e.onBroadcast(event);
                        }
                        // Listener wil be called later
                    } else if (!event.isResumedOnTimeout()) {
                        r.notifyListeners(event);
                    }
                }

                if (token.lastBroadcasted()) {
                    notifyBroadcastListener();
                }

                if (token.future != null) token.future.done();

                if (lostCandidate) {
                    cacheLostMessage(r, token, true);
                }

                try {
                    request.removeAttribute(getID());
                    request.removeAttribute(usingTokenIdForAttribute);
                } catch (NullPointerException | IllegalStateException ex) {
                    // NPE: resource already recycled.
                    // IllegalStateException: Tomcat's RequestFacade throws this when
                    // the async request was already cancelled/completed before our
                    // write scheduler reaches it (e.g. long LLM response after the
                    // client-side async timeout expired). The write itself is lost
                    // — the broadcaster cache catches it above — so treat the
                    // attribute cleanup as best-effort rather than failing the
                    // write path and producing a noisy stack trace.
                    logger.trace("Request recycled while cleaning broadcast attributes for {}", r.uuid());
                }
                token.destroy();
            } finally {
                if (delivering) {
                    r.delivered();
                }
            }
        }
    }

    protected boolean cacheMessageOnIOException(Throwable cause) {
        for (StackTraceElement element : cause.getStackTrace()) {
            if (element.getMethodName().equals("flush") || element.getMethodName().equals("flushBuffer")) {
                return false;
            }
        }
        return true;
    }

    /** @return whether that ended the resource */
    private boolean replayCached(AtmosphereResourceImpl r) {
        var ends = r.endsWithMessage();
        if (ends && !r.deliver()) {
            // Being answered: the cache keeps its messages for the next poll.
            return true;
        }
        try {
            return checkCachedAndPush(r, r.getAtmosphereResourceEvent().forDelivery());
        } finally {
            if (ends) {
                r.delivered();
            }
        }
    }

    @SuppressWarnings("unchecked")
    protected boolean checkCachedAndPush(final AtmosphereResource r, final AtmosphereResourceEvent e) {
        boolean cache = retrieveTrackedBroadcast(r, e);

        if (!cache) return false;

        if (!((List<?>) e.getMessage()).isEmpty()) {
            logger.debug("Sending cached message {} to {}", e.getMessage(), r.uuid());

            List<Object> cacheMessages = (List<Object>) e.getMessage();
            var f = new BroadcasterFuture<>(e.getMessage(), 1);
            var filteredMessage = new LinkedList<Object>();
            LinkedList<Object> filteredMessageClone = null;
            Deliver deliver;
            Object newMessage;
            for (Object o : cacheMessages) {
                // A replay goes to this one resource: the cluster filters already ran,
                // or were skipped, when the message was first broadcast.
                newMessage = filterForResources(o);
                if (newMessage == null) {
                    continue;
                }

                deliver = new Deliver(newMessage, r, f, o);
                // Can be aborted by a Filter
                if (!perRequestFilter(r, deliver)) {
                    continue;
                }

                if (deliver.message != null) {
                    filteredMessage.addLast(deliver.message);  // SequencedCollection method
                }
            }

            if (filteredMessage.isEmpty()) {
                return false;
            }
            e.setMessage(filteredMessage);

            AtmosphereResourceImpl rImpl = (AtmosphereResourceImpl) r;
            final boolean willBeResumed = rImpl.endsWithMessage();

            if (willBeResumed) {
                filteredMessageClone = new LinkedList<>(filteredMessage);  // Copy constructor
            }

            List<AtmosphereResourceEventListener> listeners = willBeResumed ? new ArrayList<>() : EMPTY_LISTENERS;
            if (willBeResumed && !rImpl.atmosphereResourceEventListener().isEmpty()) {
                listeners.addAll(rImpl.atmosphereResourceEventListener());
            }

            // Must make sure execute only one thread
            ReentrantLock rLock = resourceLocks.computeIfAbsent(rImpl, k -> new ReentrantLock());
            rLock.lock();
            try {
                try {
                    rImpl.getRequest().setAttribute(CACHED, "true");
                    var replayed = List.copyOf(filteredMessage);
                    var failure = e.throwable();
                    prepareInvokeOnStateChange(r, e);
                    // One write replays them all; each is a message delivered.
                    if (e.throwable() == failure) {
                        for (Object message : replayed) {
                            notifyOnDelivered(r, message);
                        }
                    }
                } catch (Throwable t) {
                    // An exception occurred
                    logger.error("Unable to write cached message {} for {}", e.getMessage(), r.uuid());
                    logger.error("", t);
                    for (Object o : cacheMessages) {
                        bc.getBroadcasterCache().addToCache(getID(), r.uuid(), new BroadcastMessage(o));
                    }
                    return true;
                }

                // If long-polling is used we need to set the messages for the event again, because onResume() have cleared them
                if (willBeResumed) {
                    e.setMessage(filteredMessageClone);
                }

                for (AtmosphereResourceEventListener l : willBeResumed ? listeners : rImpl.atmosphereResourceEventListener()) {
                    l.onBroadcast(e);
                }

                switch (r.transport()) {
                    case UNDEFINED, AJAX -> {
                        return true;
                    }
                    case LONG_POLLING -> {
                        // Not a room's long-polling member: it is in for the messages to come.
                        return willBeResumed;
                    }
                    case SSE -> {}
                    default -> {
                        try {
                            r.getResponse().flushBuffer();
                        } catch (IOException ioe) {
                            logger.trace("", ioe);
                            ((AtmosphereResourceImpl) r)._destroy();
                        }
                    }
                }
            } finally {
                rLock.unlock();
            }
        }
        return false;
    }

    protected boolean retrieveTrackedBroadcast(final AtmosphereResource r, final AtmosphereResourceEvent e) {
        logger.trace("Checking cached message for {}", r.uuid());
        List<?> missedMsg = bc.getBroadcasterCache().retrieveFromCache(getID(), r.uuid());
        if (missedMsg != null && !missedMsg.isEmpty()) {
            e.setMessage(missedMsg);
            return true;
        }
        return false;
    }

    protected void invokeOnStateChange(final AtmosphereResource r, final AtmosphereResourceEvent e) {
        try {
            logger.trace("{} is broadcasting to {}", name, r.uuid());
            r.getAtmosphereHandler().onStateChange(e);
        } catch (Throwable t) {
            if (!(t instanceof InterruptedException)) {
                onException(t, r);
            }
        }
    }

    protected void prepareInvokeOnStateChange(final AtmosphereResource r, final AtmosphereResourceEvent e) {
        if (writeTimeoutInSecond != -1) {
            logger.trace("Registering Write timeout {} for {}", writeTimeoutInSecond, r.uuid());
            var w = new WriteOperation(r, e, Thread.currentThread());
            bc.getScheduledExecutorService().schedule(w, writeTimeoutInSecond, TimeUnit.MILLISECONDS);

            try {
                w.call();
            } catch (Exception ex) {
                logger.warn("", ex);
            }
        } else {
            invokeOnStateChange(r, e);
        }
    }

    final class WriteOperation implements Callable<Object> {

        private final AtmosphereResource r;
        private final AtmosphereResourceEvent e;
        private final AtomicBoolean completed = new AtomicBoolean();
        private final AtomicBoolean executed = new AtomicBoolean();
        private final Thread ioThread;

        private WriteOperation(AtmosphereResource r, AtmosphereResourceEvent e, Thread ioThread) {
            this.r = r;
            this.e = e;
            this.ioThread = ioThread;
        }

        @Override
        public Object call() throws Exception {
            if (!completed.getAndSet(true)) {
                invokeOnStateChange(r, e);
                logger.trace("Cancelling Write timeout {} for {}", writeTimeoutInSecond, r.uuid());
                executed.set(true);
            } else if (!executed.get()) {
                // https://github.com/Atmosphere/atmosphere/issues/902
                try {
                    ioThread.interrupt();
                } catch (SecurityException t) {
                    logger.trace("I/O failure, unable to interrupt the thread", t);
                }

                logger.trace("Honoring Write timeout {} for {}", writeTimeoutInSecond, r.uuid());
                onException(new IOException("Unable to write after " + writeTimeoutInSecond), r);
                ((AtmosphereResourceImpl) r).cancel();
            }
            return null;
        }

        public void interrupt() {
        }
    }

    public void onException(Throwable t, final AtmosphereResource ar) {
        onException(t, ar, true);
    }

    public void onException(Throwable t, final AtmosphereResource ar, boolean notifyAndCache) {
        final AtmosphereResourceImpl r = AtmosphereResourceImpl.class.cast(ar);

        logger.trace("I/O Exception (or related) during execution of the write operation for " +
                        "AtmosphereResource {} and Broadcaster {}. Message will be cached {}",
                ar.uuid(), getID(), String.valueOf(notifyAndCache), t);

        // Remove to prevent other broadcast to re-use it. By identity: the write failed on
        // this resource, not on the client's next poll suspended under the same uuid.
        removeAtmosphereResource(r, true, true);

        if (notifyAndCache) {
            final AtmosphereResourceEventImpl event = r.getAtmosphereResourceEvent();
            event.setThrowable(t);

            r.notifyListeners(event);
            r.removeEventListeners();
        }

        if (notifyAndCache) {
            cacheLostMessage(r, (AsyncWriteToken) r.getRequest(false).getAttribute(usingTokenIdForAttribute), notifyAndCache);
        }

        /*
         * Make sure we resume the connection on every IOException.
         */
        if (bc != null && bc.getAsyncWriteService() != null) {
            bc.getAsyncWriteService().execute(() -> {
                try {
                    logger.trace("Forcing connection close {}", ar.uuid());
                    completeLostWebSocket(r);
                    r.resume();
                    // Still suspended: others write to the poll, the last of them resumes it.
                    if (!r.endsWithMessage() || !r.isSuspended()) {
                        r.close();
                    }
                } catch (Exception t1) {
                    logger.trace("Was unable to resume a corrupted AtmosphereResource {}", r);
                    logger.trace("Cause", t1);
                }
            });
        } else {
            r.resume();
        }
    }

    /**
     * A write to a WebSocket failed: its connection is gone. Complete the
     * resource's lifecycle as a cancel, so its handler is told the client
     * left ({@code @Disconnect}, once) while the resource is still whole.
     *
     * <p>The forced {@link AtmosphereResource#close()} that follows tears the
     * resource down without telling the handler (the failure above already
     * removed the resource's listeners), and the container's own close of the
     * dead connection then finds it closed and dispatches nothing: a member
     * dropped mid-stream was never counted out. Whichever of this and the
     * container's close comes first dispatches; the other finds the
     * lifecycle complete. When the container's close came first and is still
     * completing it, the forced close waits for it ({@link AtmosphereResourceImpl#cancel()}).</p>
     */
    private void completeLostWebSocket(AtmosphereResourceImpl r) {
        if (r.transport() != AtmosphereResource.TRANSPORT.WEBSOCKET || config == null) {
            return;
        }
        if (config.framework().getAsyncSupport() instanceof AsynchronousProcessor processor) {
            processor.completeLifecycle(r, true);
        }
    }

    /**
     * Cache the message because an unexpected exception occurred.
     *
     * @param r {@link AtmosphereResource}
     */
    public void cacheLostMessage(AtmosphereResource r, boolean force) {
        AtmosphereRequest request = ((AtmosphereResourceImpl) r).getRequest(false);
        try {
            cacheLostMessage(r, (AsyncWriteToken) request.getAttribute(usingTokenIdForAttribute), force);
        } finally {
            request.removeAttribute(usingTokenIdForAttribute);
        }
    }

    /**
     * Cache the message because an unexpected exception occurred.
     *
     * @param r {@link AtmosphereResource}
     */
    public void cacheLostMessage(AtmosphereResource r, AsyncWriteToken token) {
        cacheLostMessage(r, token, false);
    }

    /**
     * Cache the message because an unexpected exception occurred.
     *
     * @param r {@link AtmosphereResource}
     */
    public void cacheLostMessage(AtmosphereResource r, AsyncWriteToken token, boolean force) {
        if (!force) {
            return;
        }

        try {
            if (token != null && token.originalMessage != null) {
                bc.getBroadcasterCache().addToCache(getID(), r != null ? r.uuid() : BroadcasterCache.NULL,
                        new BroadcastMessage(String.valueOf(token.future.hashCode()), token.originalMessage));
                logger.trace("Lost message cached {}", token.originalMessage);
            }
        } catch (Throwable t2) {
            logger.error("Unable to cache message {} for AtmosphereResource {}", token.originalMessage, r != null ? r.uuid() : "");
            logger.error("Unable to cache message", t2);
        }
    }

    @Override
    public void setSuspendPolicy(long maxSuspendResource, POLICY policy) {
        this.policy = policy;
        this.maxSuspendResource.set(maxSuspendResource);
    }

    @Override
    public Future<Object> broadcast(Object msg) {

        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "broadcast(T msg)");
            return futureDone(msg);
        }

        start();
        Object newMsg = filter(msg);
        if (newMsg == null) {
            logger.debug("Broadcast Interrupted {}", msg);
            return futureDone(msg);
        }

        int callee = resources.isEmpty() ? 1 : membership.size();

        var f = new BroadcasterFuture<>(newMsg, callee);
        dispatchMessages(new Deliver(newMsg, f, msg));
        return f;
    }

    protected BroadcasterFuture<Object> futureDone(Object msg) {
        notifyBroadcastListener();
        return (new BroadcasterFuture<>(msg)).done();
    }

    protected void dispatchMessages(Deliver e) {
        if (!messages.offer(e)) {
            logger.warn("Broadcast queue full for Broadcaster {} (capacity {}). Message dropped.",
                    getID(), MAX_QUEUE_SIZE);
            if (e.future != null) {
                e.future.cancel(true);
            }
            return;
        }

        if (dispatchThread.get() == 0) {
            dispatchThread.incrementAndGet();
            try {
                getBroadcasterConfig().getExecutorService().submit(getBroadcastHandler());
            } catch (RejectedExecutionException ex) {
                dispatchThread.decrementAndGet();
                // Remove the enqueued message so callers don't block indefinitely
                messages.remove(e);
                if (e.future != null) {
                    e.future.cancel(true);
                }
                logger.warn("Failed to dispatch message for Broadcaster {}: executor rejected task", getID());
            }
        }
    }

    /**
     * Invoke the {@link BroadcastFilter}
     *
     * @param msg
     * @return
     */
    protected Object filter(Object msg) {
        BroadcastAction a = bc.filter(msg);
        if (a.action() == BroadcastAction.ACTION.ABORT || msg == null)
            return null;
        else
            return a.message();
    }

    /**
     * Invoke the {@link BroadcastFilter}s for a broadcast to chosen resources:
     * every filter but the {@link ClusterBroadcastFilter}s. The resources are this
     * node's, and a cluster filter would have the other nodes deliver the message
     * to all their subscribers, as {@code RedisBroadcaster} and
     * {@code KafkaBroadcaster} never do, publishing only {@link #broadcast(Object)}.
     *
     * @param msg the message
     * @return the filtered message, or {@code null} when a filter aborted it
     */
    protected Object filterForResources(Object msg) {
        BroadcastAction a = bc.filter(msg, false);
        if (a.action() == BroadcastAction.ACTION.ABORT || msg == null)
            return null;
        else
            return a.message();
    }

    @Override
    public Future<Object> broadcast(Object msg, AtmosphereResource r) {
        Objects.requireNonNull(r, "AtmosphereResource must not be null");

        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "broadcast(T msg, AtmosphereResource r");
            return futureDone(msg);
        }

        start();
        Object newMsg = filterForResources(msg);
        if (newMsg == null) return futureDone(msg);

        var f = new BroadcasterFuture<>(newMsg, 1);
        dispatchMessages(new Deliver(newMsg, r, f, msg));
        return f;
    }

    @Override
    public Future<Object> broadcastOnResume(Object msg) {

        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "broadcastOnResume(T msg)");
            return futureDone(msg);
        }

        start();
        Object newMsg = filter(msg);
        if (newMsg == null) return futureDone(msg);

        var f = new BroadcasterFuture<>(newMsg, membership.size());
        if (!broadcastOnResume.offer(new Deliver(newMsg, f, msg))) {
            logger.warn("broadcastOnResume queue full for Broadcaster {}", getID());
            f.cancel(true);
        }
        return f;
    }

    protected void broadcastOnResume(AtmosphereResource r) {
        for (Deliver e : broadcastOnResume) {
            var copy = new Deliver(r, e);
            copy.async = false;
            push(copy);
        }

        if (resources.isEmpty()) {
            completePending(broadcastOnResume);
        }
    }

    @Override
    public Future<Object> broadcast(Object msg, Set<AtmosphereResource> subset) {
        Objects.requireNonNull(subset, "AtmosphereResource set must not be null");

        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "broadcast(T msg, Set<AtmosphereResource> subset)");
            return futureDone(msg);
        }

        start();
        Object newMsg = filterForResources(msg);
        if (newMsg == null) return futureDone(msg);

        var f = new BroadcasterFuture<>(null, newMsg, subset.size());
        dispatchMessages(new Deliver(newMsg, subset, f, msg));
        return f;
    }

    /**
     * Broadcast to every resource of this Broadcaster but {@code excluded}, such as
     * a room message that skips its sender. The audience is everyone, so every
     * {@link BroadcastFilter} runs, {@link ClusterBroadcastFilter}s included, and
     * the other nodes deliver the message to their subscribers, none of which is
     * {@code excluded}. The cluster filters run even when {@code excluded} is the
     * only resource on this node. A message meant only for chosen resources goes
     * through {@link #broadcast(Object, Set)}, which keeps it off the cluster.
     *
     * @param msg      the message
     * @param excluded the resource that must not receive it
     * @return a {@link Future} that can be used to synchronize with the delivery
     */
    public Future<Object> broadcastToAllExcept(Object msg, AtmosphereResource excluded) {
        Objects.requireNonNull(excluded, "AtmosphereResource must not be null");

        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "broadcastToAllExcept(T msg, AtmosphereResource excluded)");
            return futureDone(msg);
        }

        start();
        Object newMsg = filter(msg);
        if (newMsg == null) return futureDone(msg);

        var subset = new HashSet<>(resources);
        subset.remove(excluded);
        if (subset.isEmpty()) return futureDone(msg);

        var f = new BroadcasterFuture<>(null, newMsg, subset.size());
        dispatchMessages(new Deliver(newMsg, subset, f, msg));
        return f;
    }

    @Override
    public Broadcaster addAtmosphereResource(AtmosphereResource r) {
        Objects.requireNonNull(r, "AtmosphereResource must not be null");
        // An injected @Inject AtmosphereResource field is a per-thread proxy.
        r = CallbackScope.unwrap(r);
        try {
            if (destroyed.get()) {
                logger.debug(DESTROYED, getID(), "addAtmosphereResource(AtmosphereResource r");
                return this;
            }

            start();
            if (scope == SCOPE.REQUEST && requestScoped.getAndSet(true)) {
                throw new IllegalStateException("Broadcaster " + this
                        + " cannot be used as its scope is set to REQUEST");
            }

            // To avoid excessive synchronization, we allow resources.size() to get larger that maxSuspendResource
            if (maxSuspendResource.get() > 0 && membership.size() >= maxSuspendResource.get()) {
                // Resume the first in.
                if (policy == POLICY.FIFO) {
                    AtmosphereResource resource = membership.poll();
                    if (resource != null) {
                        try {
                            logger.warn("Too many resource. Forcing resume of {} ", resource.uuid());
                            resource.resume();
                        } catch (Exception t) {
                            logger.warn("failed to resume resource {} ", resource, t);
                        }
                    }
                } else if (policy == POLICY.REJECT) {
                    throw new RejectedExecutionException(String.format("Maximum suspended AtmosphereResources %s", maxSuspendResource));
                }
            }

            if (!r.isSuspended()) {
                logger.warn("AtmosphereResource {} is not suspended. If cached messages exists, this may cause unexpected situation. Suspend first", r.uuid());
            }

            if (!backwardCompatible && membership.contains(r)) {
                boolean duplicate = r.transport() != AtmosphereResource.TRANSPORT.WEBSOCKET
                        || ((AtmosphereResourceImpl) r).getRequest(false).getAttribute(INJECTED_ATMOSPHERE_RESOURCE) != null;

                if (duplicate) {
                    AtmosphereResourceImpl dup = (AtmosphereResourceImpl) config.resourcesFactory().findResource(r.uuid()).orElse(null);
                    if (dup != null && dup != r ) {
                        if ( ! dup.isPendingClose() ) {
                            logger.debug("Duplicate resource {}. Could be caused by a dead connection not detected by your server. " +
                                    "Replacing the old one with the fresh one {}", r.uuid(), r.transport());
                        } else {
                            logger.debug("Not yet closed resource still active {}", r.uuid());
                        }
                        dup.dirtyClose();
                    } else {
                        logger.debug("Duplicate resource {}", r.uuid());
                        return this;
                    }
                } else {
                    logger.debug("Duplicate resource {}", r.uuid());
                    return this;
                }
            }

            // Only synchronize if we have a valid BroadcasterCache
            if (!bc.getBroadcasterCache().getClass().equals(BroadcasterCache.DEFAULT.getClass())) {
                // In case we are adding messages to the cache, we need to make sure the operation is done before.
                resourcesLock.lock();
                try {
                    cacheAndSuspend(r);
                } finally {
                    resourcesLock.unlock();
                }
            } else {
                cacheAndSuspend(r);
            }
        } finally {
            // OK reset
            if (!resources.isEmpty()) {
                awaitLock.lock();
                try {
                    awaitCondition.signalAll();
                } finally {
                    awaitLock.unlock();
                }
            }
        }
        return this;
    }

    /**
     * Look in the cache to see if there are messages available, and take the appropriate actions.
     *
     * @param r AtmosphereResource
     */
    protected void cacheAndSuspend(AtmosphereResource r) {
        // In case the connection is closed, for whatever reason
        if (!isAtmosphereResourceValid(r)) {
            logger.debug("Unable to add AtmosphereResource {}", r.uuid());
            return;
        }

        boolean wasResumed = replayCached((AtmosphereResourceImpl) r);
        if (!wasResumed && isAtmosphereResourceValid(r)) {
            logger.trace("Associating AtmosphereResource {} with Broadcaster {}", r.uuid(), getID());

            String parentUUID = r.transport().equals(AtmosphereResource.TRANSPORT.WEBSOCKET) ?
                    (String) ((AtmosphereResourceImpl) r).getRequest(false).getAttribute(SUSPENDED_ATMOSPHERE_RESOURCE_UUID) :
                    null;
            if (!backwardCompatible && parentUUID != null) {
                AtmosphereResource p = config.resourcesFactory().findResource(parentUUID).orElse(null);
                if (p != null) {
                    // The one registered under the uuid may be another connection's.
                    p = Utils.websocketResource(r);
                }
                if (p != null && !membership.contains(p)) {
                    notifyAndAdd(p);
                } else if (p == null) {
                    notifyAndAdd(r);
                } else {
                    logger.trace("AtmosphereResource {} was already mapped to {}", r.uuid(), parentUUID);
                }
            } else {
                notifyAndAdd(r);
            }
        } else if (!wasResumed) {
            logger.debug("Unable to add AtmosphereResource {} to {}", r.uuid(), name);
        }
    }

    protected void notifyAndAdd(AtmosphereResource r) {
        membership.add(r);
        r.addBroadcaster(this);
        notifyOnAddAtmosphereResourceListener(r);
        // A broadcast may have answered and ended it before it knew this broadcaster, so it
        // did not leave. Nothing else would remove it, and the client's next polls, equal to
        // it, would be taken for duplicates: never written to, and their cache never read.
        if (r.isResumed() || r.isCancelled()) {
            removeWrittenResource(r);
        }
    }

    private boolean isAtmosphereResourceValid(AtmosphereResource r) {
        return !r.isResumed()
                && !r.isCancelled()
                && ((AtmosphereResourceImpl) r).isInScope()
                && !isClosing(r);
    }

    /**
     * A resource whose event is already cancelled or closed by the client is
     * in its closing phase: still subscribed and in scope until
     * {@code completeLifecycle} cancels it, but its handler has (or is about
     * to) run the disconnect. Delivering a broadcast there hands the handler
     * a cancelled event again, which annotated handlers take for a second
     * {@code @Disconnect} (Invariant #2: disconnect fires once).
     */
    private static boolean isClosing(AtmosphereResource r) {
        var event = r.getAtmosphereResourceEvent();
        return event != null && (event.isCancelled() || event.isClosedByClient());
    }

    /**
     * Drop the pending writes of a write queue, completing each one's share of
     * its broadcast future (Invariant #2): the message stays in the
     * {@link BroadcasterCache}, which is only cleared by a successful write.
     *
     * @return the number of dropped writes
     */
    private int drain(WriteQueue writeQueue) {
        var drained = new ArrayList<AsyncWriteToken>();
        writeQueue.queue.drainTo(drained);
        for (AsyncWriteToken token : drained) {
            writeDropped(token.future, token.count);
            token.destroy();
        }
        return drained.size();
    }

    /**
     * Complete the share of a broadcast future held by a write that will never
     * run, exactly as {@link #executeAsyncWrite} does for a write that ran.
     */
    private void writeDropped(BroadcasterFuture<?> future, AtomicInteger count) {
        if (count != null && count.decrementAndGet() == 0) {
            notifyBroadcastListener();
        }
        if (future != null) {
            future.done();
        }
    }

    /**
     * Empty a queue of messages that will never be delivered, cancelling each
     * one's future so whoever waits on it is released (Invariant #2).
     */
    private static void cancelPending(Queue<Deliver> pending) {
        Deliver deliver;
        while ((deliver = pending.poll()) != null) {
            if (deliver.future != null) {
                deliver.future.cancel(true);
            }
        }
    }

    /**
     * Empty a queue of on-resume messages no resource is left to receive,
     * completing each one's future: the resources it was counted for are gone.
     */
    private static void completePending(Queue<Deliver> pending) {
        Deliver deliver;
        while ((deliver = pending.poll()) != null) {
            if (deliver.future != null) {
                deliver.future.reached(0);
            }
        }
    }

    /** Cancel the scheduled task of a delayed broadcast, so it neither runs nor holds this broadcaster. */
    private void cancelDelayedTask(Deliver delayed) {
        var task = delayedTasks.remove(delayed);
        if (task != null) {
            task.cancel(false);
        }
    }

    /**
     * End a delivery that reaches none of its resources. A delivery to one
     * resource holds one share of its future; a delivery to all resources or
     * to a set was counted for every resource it targeted, so release them all
     * (Invariant #2): no write will ever complete them.
     */
    private void undelivered(Deliver deliver) {
        if (deliver.type == Deliver.TYPE.RESOURCE) {
            entryDone(deliver.future);
            return;
        }
        notifyBroadcastListener();
        if (deliver.future != null) {
            deliver.future.reached(0);
        }
    }

    protected void entryDone(final BroadcasterFuture<?> f) {
        notifyBroadcastListener();
        if (f != null) f.done();
    }

    private void forEachListener(Consumer<BroadcasterListener> action) {
        for (BroadcasterListener b : broadcasterListeners) {
            try {
                action.accept(b);
            } catch (Exception ex) {
                logger.warn("", ex);
            }
        }
    }

    protected void notifyBroadcastListener() {
        forEachListener(b -> b.onComplete(this));
    }

    protected void notifyOnAddAtmosphereResourceListener(AtmosphereResource r) {
        forEachListener(b -> b.onAddAtmosphereResource(this, r));
    }

    protected void notifyOnRemoveAtmosphereResourceListener(AtmosphereResource r) {
        forEachListener(b -> b.onRemoveAtmosphereResource(this, r));
    }

    protected void notifyOnMessage(Deliver deliver) {
        forEachListener(b -> b.onMessage(this, deliver));
    }

    protected void notifyOnDelivered(AtmosphereResource r, Object message) {
        forEachListener(b -> b.onDelivered(this, r, message));
    }

    @Override
    public Broadcaster removeAtmosphereResource(AtmosphereResource r) {
        Objects.requireNonNull(r, "AtmosphereResource must not be null");
        return removeAtmosphereResource(CallbackScope.unwrap(r), true);
    }

    protected Broadcaster removeAtmosphereResource(AtmosphereResource r, boolean executeDone) {
        return removeAtmosphereResource(r, executeDone, false);
    }

    /**
     * Remove the resource a write was addressed to, after that write found it
     * resumed, cancelled or closing. By identity: equality is by uuid, and every
     * poll of a long-polling client (like a WebSocket that reconnected under its
     * id) is a resource of its own under the client's one uuid. A write left over
     * for a poll that already returned must neither remove the client's next
     * poll, already suspended here, nor drop the writes queued for it, nor take
     * the client off the cache's list of clients to keep messages for.
     * {@link #onException(Throwable, AtmosphereResource, boolean)}, for a write
     * that failed on the resource, removes it the same way.
     */
    private void removeWrittenResource(AtmosphereResource r) {
        removeAtmosphereResource(r, false, true);
    }

    private Broadcaster removeAtmosphereResource(AtmosphereResource r, boolean executeDone, boolean byIdentity) {
        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "removeAtmosphereResource(AtmosphereResource r)");
            return this;
        }

        boolean removed = byIdentity ? membership.removeIdentity(r) : membership.remove(r);
        // After an identity removal, a resource still a member under the uuid is the
        // client's next poll: the uuid's cache entry, write queue and write lock stay its own.
        boolean uuidStillMember = removed && byIdentity && membership.contains(r);
        if (removed) {
            // One about to end is not excluded: its client comes back with another poll.
            if (r.isSuspended() && !((AtmosphereResourceImpl) r).ending() && !uuidStillMember) {
                logger.trace("Excluded from {} : {}", getID(), r.uuid());
                bc.getBroadcasterCache().excludeFromCache(getID(), r);
            } else if (!uuidStillMember) {
                // The connection is gone (closed by the client, lost, or evicted as idle):
                // keep caching for the uuid from now on. The cache only stamps a client when
                // it connects, so one that stayed connected longer than the cache's client
                // idle time was already forgotten and would miss what is broadcast before it
                // reconnects.
                bc.getBroadcasterCache().cacheCandidate(getID(), r.uuid());
            }
            notifyOnRemoveAtmosphereResourceListener(r);
        } else {
            logger.trace("Unable to remove {} from {}", r.uuid(), getID());
        }
        r.removeBroadcaster(this);

        if (!removed) return this;

        logger.trace("Removing AtmosphereResource {} for Broadcaster {}", r.uuid(), name);

        if (resources.isEmpty()) {
            // No resource is left to resume: the on-resume broadcasts are complete.
            completePending(broadcastOnResume);
        }

        if (!uuidStillMember) {
            // Drain any pending tokens before removing the queue to prevent orphaned message accumulation
            WriteQueue removedQueue = writeQueues.remove(r.uuid());
            if (removedQueue != null) {
                var drained = drain(removedQueue);
                if (drained > 0) {
                    logger.trace("Drained {} pending write tokens for removed AtmosphereResource {}", drained, r.uuid());
                }
            }
            resourceLocks.remove(r);
        }

        // Here we need to make sure we aren't in the process of broadcasting and unlock the Future.
        if (executeDone) {
            AtmosphereResourceImpl aImpl = (AtmosphereResourceImpl) r;
            BroadcasterFuture<?> f = (BroadcasterFuture<?>) aImpl.getRequest(false).getAttribute(getID());
            if (f != null && !f.isDone() && !f.isCancelled()) {
                aImpl.getRequest(false).removeAttribute(getID());
                entryDone(f);
            }
        }

        return this;
    }

    @Override
    public void setBroadcasterConfig(BroadcasterConfig bc) {
        this.bc = bc;
    }

    @Override
    public BroadcasterConfig getBroadcasterConfig() {
        return bc;
    }

    @Override
    public Future<Object> delayBroadcast(Object o) {
        return delayBroadcast(o, 0, null);
    }

    @Override
    public Future<Object> delayBroadcast(final Object o, long delay, TimeUnit t) {

        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "delayBroadcast(final T o, long delay, TimeUnit t)");
            return null;
        }

        start();
        final Object msg = filter(o);
        if (msg == null) return null;

        final var future = new BroadcasterFuture<>(msg);
        final var e = new Deliver(msg, future, o);
        if (delay > 0) {
            var task = bc.getScheduledExecutorService().schedule(() -> {
                try {
                    delayedBroadcast.remove(e);
                    if (o instanceof Callable<?> c) {
                        try {
                            Object r = c.call();
                            final Object msg1 = filter(r);
                            if (msg1 != null) {
                                var deliver = new Deliver(msg1, future, r);
                                push(deliver);
                            }
                            return msg1;
                        } catch (Exception e1) {
                            logger.error("delayBroadcast", e);
                        }
                    }

                    final Object msg1 = filter(o);
                    final var e12 = new Deliver(msg1, future, o);
                    push(e12);
                    return msg1;
                } finally {
                    delayedTasks.remove(e);
                }
            }, delay, t);
            // Tracked so destroy() can cancel it; a task that already ran untracks itself.
            delayedTasks.put(e, task);
            if (task.isDone()) {
                delayedTasks.remove(e);
            }
        }
        if (!delayedBroadcast.offer(e)) {
            logger.warn("delayedBroadcast queue full for Broadcaster {}", getID());
            future.cancel(true);
            cancelDelayedTask(e);
        }
        return future;
    }

    @Override
    public Future<Object> scheduleFixedBroadcast(final Object o, long period, TimeUnit t) {
        return scheduleFixedBroadcast(o, 0, period, t);
    }

    @Override
    public Future<Object> scheduleFixedBroadcast(final Object o, long waitFor, long period, TimeUnit t) {

        if (destroyed.get()) {
            logger.debug(DESTROYED, getID(), "scheduleFixedBroadcast(final Object o, long waitFor, long period, TimeUnit t)");
            return null;
        }

        start();
        if (period == 0 || t == null) {
            return null;
        }

        final Object msg = filter(o);
        if (msg == null) return null;

        final var f = new BroadcasterFuture<Object>(msg);

        @SuppressWarnings("unchecked")
        Future<Object> result = (Future<Object>) bc.getScheduledExecutorService().scheduleWithFixedDelay(() -> {
            if (o instanceof Callable<?> c) {
                try {
                    Object r = c.call();
                    final Object msg1 = filter(r);
                    if (msg1 != null) {
                        var deliver = new Deliver(msg1, f, r);
                        push(deliver);
                    }
                    return;
                } catch (Exception e) {
                    logger.error("", e);
                }
            }
            final Object msg1 = filter(o);
            final var e = new Deliver(msg1, f, o);
            push(e);
        }, waitFor, period, t);
        return result;
    }

    @Override
    public String toString() {
        return "\n\tName: " + name +
                "\n\tAtmosphereResource: " + resources.size() +
                "\n\tBroadcasterCache " + bc.getBroadcasterCache();
    }

    protected final static class AsyncWriteToken {

        AtmosphereResource resource;
        Object msg;
        BroadcasterFuture<?> future;
        Object originalMessage;
        CacheMessage cache;
        AtomicInteger count;

        public AsyncWriteToken(AtmosphereResource resource, Object msg, BroadcasterFuture<?> future, Object originalMessage, AtomicInteger count) {
            this.resource = resource;
            this.msg = msg;
            this.future = future;
            this.originalMessage = originalMessage;
            this.count = count;
        }

        public AsyncWriteToken(AtmosphereResource resource, Object msg, BroadcasterFuture<?> future, Object originalMessage, CacheMessage cache, AtomicInteger count) {
            this.resource = resource;
            this.msg = msg;
            this.future = future;
            this.originalMessage = originalMessage;
            this.cache = cache;
            this.count = count;
        }

        public void destroy() {
            this.resource = null;
            this.msg = null;
            this.future = null;
            this.originalMessage = null;
        }

        public boolean lastBroadcasted() {
            return count.decrementAndGet() == 0;
        }

        @Override
        public String toString() {
            return "AsyncWriteToken{" +
                    "resource=" + resource +
                    ", msg=" + msg +
                    ", future=" + future +
                    '}';
        }
    }

    private long translateTimeUnit(long period, TimeUnit tu) {
        if (period == -1) return period;
        return tu.toMillis(period);
    }

    boolean notifyOnPreDestroy() {
        for (BroadcasterListener b : broadcasterListeners) {
            try {
                b.onPreDestroy(this);
            } catch (RuntimeException ex) {
                if (ex instanceof BroadcasterListener.BroadcastListenerException ble) {
                    logger.trace("onPreDestroy", ble);
                    return true;
                }
                logger.warn("onPreDestroy", ex);
            }
        }
        return false;
    }

    public Collection<BroadcasterListener> broadcasterListeners() {
        return broadcasterListeners;
    }

    public BroadcasterLifeCyclePolicy lifeCyclePolicy() {
        return lifecycle.policy();
    }

    public ConcurrentLinkedQueue<BroadcasterLifeCyclePolicyListener> lifeCycleListeners() {
        return lifecycle.lifeCycleListeners();
    }

    public BlockingQueue<Deliver> messages() {
        return messages;
    }

    public ConcurrentHashMap<String, WriteQueue> writeQueues() {
        return writeQueues;
    }

    public POLICY policy() {
        return policy;
    }

    public boolean outOfOrderBroadcastSupported() {
        return outOfOrderBroadcastSupported.get();
    }

    public AtomicBoolean recentActivity() {
        return lifecycle.recentActivity();
    }

    public LifecycleHandler lifecycleHandler() {
        return lifecycle.lifecycleHandler();
    }

    public DefaultBroadcaster lifecycleHandler(LifecycleHandler lifecycleHandler) {
        lifecycle.lifecycleHandler(lifecycleHandler);
        return this;
    }

    public Future<?> currentLifecycleTask() {
        return lifecycle.currentLifecycleTask();
    }

    public DefaultBroadcaster currentLifecycleTask(Future<?> currentLifecycleTask) {
        lifecycle.currentLifecycleTask(currentLifecycleTask);
        return this;
    }

    /**
     * Return the {@link BroadcasterMembership} managing resource subscriptions.
     *
     * @return the membership instance
     */
    public BroadcasterMembership membership() {
        return membership;
    }

    /**
     * Return the {@link BroadcasterLifecycle} managing lifecycle policy.
     *
     * @return the lifecycle instance
     */
    public BroadcasterLifecycle lifecycle() {
        return lifecycle;
    }
}
