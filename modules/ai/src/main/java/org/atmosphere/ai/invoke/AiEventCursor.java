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
package org.atmosphere.ai.invoke;

import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.AiException;
import org.atmosphere.ai.AiPipeline;
import org.atmosphere.ai.ExecutionHandle;
import org.atmosphere.ai.RequestDeniedException;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.StructuredOutputParser;
import org.atmosphere.ai.TokenUsage;
import org.atmosphere.ai.approval.ApprovalRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Pulls the events of one in-process turn as it runs.
 *
 * <p>The turn runs on its own virtual thread and writes to a bounded queue
 * that never blocks it: runtimes that deliver on threads which must not park
 * (Reactor, coroutines, Netty callbacks) keep running whatever the reader
 * does. When the queue is full, a text delta is merged into the text delta
 * before it, so the total text is the same in coarser pieces; any other event
 * that does not fit fails the turn with an {@code Error} whose code is
 * {@value #OVERFLOW_CODE} and cancels it, instead of growing without bound.
 * The terminal event ({@link AiEvent.Complete} or {@link AiEvent.Error}) is
 * held apart from the queue, so it is never dropped, and is read once, last.</p>
 *
 * <p>The turn ends within its bound: past it the turn is cancelled and ends
 * {@link TurnStatus#TIMED_OUT}. {@link #close()} cancels a turn still running;
 * cancelling interrupts the turn's thread, which the pipeline turns into a
 * cancel of the runtime's own handle. The cursor never closes the pipeline,
 * runtime or memory it runs on.</p>
 *
 * <p>Reading the events is optional: {@link #outcome()} waits for the
 * terminal and drops the events nobody reads.</p>
 *
 * @param <T> the type the turn produces; {@link String} for an untyped turn
 */
public final class AiEventCursor<T> implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(AiEventCursor.class);

    /** The events the queue holds before text is merged or the turn fails. */
    public static final int DEFAULT_CAPACITY = 1024;

    /** The characters of text the queue holds before the turn fails. */
    public static final int DEFAULT_MAX_CHARS = 262_144;

    /** The characters of text one turn may produce in all. */
    public static final int MAX_TURN_TEXT_CHARS = 4 * 1024 * 1024;

    /** The {@link AiEvent.Error#code()} of a turn failed because its reader fell too far behind. */
    public static final String OVERFLOW_CODE = "cursor_overflow";

    /** How long a cancelled turn gets to send its own terminal before the cursor ends it. */
    private static final Duration CANCEL_GRACE = Duration.ofSeconds(5);

    private final String agentName;
    private final AiPipeline pipeline;
    private final Class<T> type;
    private final Duration bound;
    private final int capacity;
    private final int maxQueuedChars;
    private final String sessionId;
    private final Session session;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final ArrayDeque<AiEvent> queue = new ArrayDeque<>();
    private int queuedChars;
    private boolean discarding;

    private final StringBuilder text = new StringBuilder();
    private TokenUsage usage;
    private Object entity;
    private String parseFailure;
    private AiEvent terminal;
    private Throwable failure;
    private boolean terminalRead;
    private boolean timedOut;
    private boolean overflowed;
    private Duration duration;

    private final AtomicBoolean cancelRequested = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ExecutionHandle.Settable handle;
    private final long startNanos = System.nanoTime();
    private final long deadlineNanos;
    private volatile Thread dispatcher;

    AiEventCursor(String agentName, AiPipeline pipeline, Class<T> type, Duration bound,
                  int capacity, int maxQueuedChars) {
        this.agentName = agentName;
        this.pipeline = pipeline;
        this.type = type;
        this.bound = bound;
        this.capacity = capacity;
        this.maxQueuedChars = maxQueuedChars;
        this.sessionId = "in-process-" + java.util.UUID.randomUUID();
        this.session = new Session();
        this.deadlineNanos = startNanos + bound.toNanos();
        this.handle = new ExecutionHandle.Settable(this::interruptDispatcher);
    }

    /**
     * Run {@code dispatch} on the turn's virtual thread, with {@code environment}
     * bound for user code and third-party runtimes on that thread.
     */
    void start(AiEnvironment environment, Consumer<StreamingSession> dispatch) {
        Thread thread;
        try {
            thread = Thread.ofVirtual().name("atmosphere-in-process-" + agentName).unstarted(() -> {
                var binding = AiEnvironment.bind(environment);
                try {
                    dispatch.accept(session);
                } catch (RuntimeException e) {
                    logger.debug("In-process turn on {} threw", agentName, e);
                    session.error(e);
                } finally {
                    binding.close();
                    endIfOpen();
                }
            });
            dispatcher = thread;
            thread.start();
        } catch (RuntimeException e) {
            logger.warn("In-process turn on {} could not start", agentName, e);
            session.error(e);
        }
    }

    /** The id the turn's session carries. */
    public String sessionId() {
        return sessionId;
    }

    /**
     * The next event, waiting at most {@code wait}.
     *
     * @return the event, or empty when none arrived in time or the turn is over
     *         and its terminal was already read
     * @throws InterruptedException when the reading thread is interrupted
     */
    public Optional<AiEvent> poll(Duration wait) throws InterruptedException {
        var waitUntil = System.nanoTime() + wait.toNanos();
        lock.lock();
        try {
            while (true) {
                var next = take();
                if (next != null || terminalRead) {
                    return Optional.ofNullable(next);
                }
                var now = System.nanoTime();
                if (now - deadlineNanos >= 0) {
                    lock.unlock();
                    try {
                        expire();
                    } finally {
                        lock.lock();
                    }
                    continue;
                }
                var remaining = Math.min(waitUntil, deadlineNanos) - now;
                if (waitUntil - now <= 0) {
                    return Optional.empty();
                }
                changed.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * The next event, waiting for it. The terminal event is the last one.
     *
     * @throws NoSuchElementException when the terminal was already read
     * @throws InterruptedException   when the reading thread is interrupted
     */
    public AiEvent next() throws InterruptedException {
        while (true) {
            var next = poll(Duration.ofNanos(Math.max(1, deadlineNanos - System.nanoTime())
                    + CANCEL_GRACE.toNanos()));
            if (next.isPresent()) {
                return next.get();
            }
            if (finished()) {
                throw new NoSuchElementException("the turn's terminal event was already read");
            }
        }
    }

    /** Whether the terminal event was read: no event follows. */
    public boolean finished() {
        lock.lock();
        try {
            return terminalRead;
        } finally {
            lock.unlock();
        }
    }

    /**
     * The events in order, ending with the terminal. Closing the stream closes
     * the cursor. An interrupt while waiting cancels the turn, restores the
     * interrupt status and ends the stream with a {@link CancellationException}.
     */
    public Stream<AiEvent> stream() {
        var spliterator = new Spliterators.AbstractSpliterator<AiEvent>(Long.MAX_VALUE,
                Spliterator.ORDERED | Spliterator.NONNULL) {
            @Override
            public boolean tryAdvance(Consumer<? super AiEvent> action) {
                if (finished()) {
                    return false;
                }
                try {
                    action.accept(next());
                    return true;
                } catch (NoSuchElementException e) {
                    return false;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    close();
                    var cancelled = new CancellationException("interrupted while reading the turn");
                    cancelled.initCause(e);
                    throw cancelled;
                }
            }
        };
        return StreamSupport.stream(spliterator, false).onClose(this::close);
    }

    /**
     * The handle of the turn: {@link ExecutionHandle#cancel()} cancels it and
     * {@link ExecutionHandle#whenDone()} completes when it ended.
     */
    public ExecutionHandle handle() {
        return handle;
    }

    /**
     * Approve a tool call the turn is waiting on ({@link AiEvent.ApprovalRequired}).
     *
     * @return {@code true} when the approval was pending on this turn's pipeline
     */
    public boolean approve(String approvalId) {
        return answer(approvalId, "approve");
    }

    /**
     * Deny a tool call the turn is waiting on ({@link AiEvent.ApprovalRequired}).
     *
     * @return {@code true} when the approval was pending on this turn's pipeline
     */
    public boolean deny(String approvalId) {
        return answer(approvalId, "deny");
    }

    /**
     * Wait for the turn to end, within its bound, and classify how it ended.
     * Events nobody read are dropped from then on.
     *
     * @throws InterruptedException when the waiting thread is interrupted; the turn keeps running
     */
    public TurnOutcome<T> outcome() throws InterruptedException {
        lock.lock();
        try {
            discarding = true;
            queue.clear();
            queuedChars = 0;
            while (terminal == null) {
                var remaining = deadlineNanos - System.nanoTime();
                if (remaining <= 0) {
                    lock.unlock();
                    try {
                        expire();
                    } finally {
                        lock.lock();
                    }
                    continue;
                }
                changed.awaitNanos(remaining);
            }
            return classify();
        } finally {
            lock.unlock();
        }
    }

    /** Cancel the turn if it is still running. Idempotent. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        lock.lock();
        boolean running;
        try {
            running = terminal == null;
        } finally {
            lock.unlock();
        }
        if (running) {
            cancel();
        }
    }

    /** The outcome as it stands, for a caller that stopped waiting. */
    TurnOutcome<T> abandoned(TurnStatus status, Throwable cause) {
        lock.lock();
        try {
            if (terminal != null) {
                return classify();
            }
            return new TurnOutcome<>(status, Optional.empty(), text.toString(), Optional.ofNullable(usage),
                    Duration.ofNanos(System.nanoTime() - startNanos), Optional.of(cause), sessionId);
        } finally {
            lock.unlock();
        }
    }

    // ---- producer side, called from whatever thread the runtime delivers on ----

    private void offer(AiEvent event) {
        boolean overflow = false;
        lock.lock();
        try {
            if (terminal != null) {
                return;
            }
            if (event instanceof AiEvent.TextDelta delta) {
                var chunk = delta.text() == null ? "" : delta.text();
                if (text.length() + chunk.length() > MAX_TURN_TEXT_CHARS) {
                    overflow = true;
                } else {
                    text.append(chunk);
                    overflow = !discarding && !enqueueText(chunk);
                }
            } else if (!discarding) {
                if (queue.size() < capacity) {
                    queue.add(event);
                } else {
                    overflow = true;
                }
            }
            if (!overflow) {
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
        if (overflow) {
            overflow();
        }
    }

    /** Queue a text chunk, merging it into a trailing delta when the queue is full. */
    private boolean enqueueText(String chunk) {
        if (queuedChars + chunk.length() > maxQueuedChars) {
            return false;
        }
        if (queue.size() < capacity) {
            queue.add(new AiEvent.TextDelta(chunk));
        } else if (queue.peekLast() instanceof AiEvent.TextDelta last) {
            queue.pollLast();
            queue.add(new AiEvent.TextDelta(last.text() + chunk));
        } else {
            return false;
        }
        queuedChars += chunk.length();
        return true;
    }

    private void overflow() {
        logger.warn("In-process turn on {} failed: its reader fell behind past {} events / {} characters",
                agentName, capacity, maxQueuedChars);
        if (end(new AiEvent.Error("The reader of the in-process turn fell too far behind", OVERFLOW_CODE, false),
                new AiException("in-process turn overflowed its cursor"), () -> overflowed = true)) {
            cancel();
        }
    }

    /** End the turn once; {@code mark} runs under the lock when this call is the one that ends it. */
    private boolean end(AiEvent terminalEvent, Throwable cause, Runnable mark) {
        lock.lock();
        try {
            if (terminal != null) {
                return false;
            }
            mark.run();
            terminal = terminalEvent;
            failure = cause;
            duration = Duration.ofNanos(System.nanoTime() - startNanos);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
        if (cause == null) {
            handle.complete();
        } else {
            handle.completeExceptionally(cause);
        }
        return true;
    }

    /** The dispatch returned: a turn that sent no terminal ends now. */
    private void endIfOpen() {
        if (cancelRequested.get()) {
            end(errorEvent(new RunCancelledException(RunCancelledException.Reason.CALLER)),
                    new RunCancelledException(RunCancelledException.Reason.CALLER), () -> { });
        } else {
            end(completeEvent(null), null, () -> { });
        }
    }

    // ---- cancellation and the bound ----

    private void cancel() {
        if (cancelRequested.compareAndSet(false, true)) {
            handle.cancel();
            // A turn already ended here (overflow) left the handle done, so its
            // cancel no longer reaches the dispatcher: interrupt it directly.
            interruptDispatcher();
        }
    }

    private void interruptDispatcher() {
        var thread = dispatcher;
        if (thread != null) {
            thread.interrupt();
        }
    }

    /** The bound passed: cancel the turn, give it a grace to end, then end it here. */
    private void expire() throws InterruptedException {
        lock.lock();
        try {
            if (terminal != null || timedOut) {
                return;
            }
            timedOut = true;
        } finally {
            lock.unlock();
        }
        logger.debug("In-process turn on {} exceeded its bound of {}", agentName, bound);
        cancel();
        var graceUntil = System.nanoTime() + CANCEL_GRACE.toNanos();
        lock.lock();
        try {
            while (terminal == null) {
                var remaining = graceUntil - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                changed.awaitNanos(remaining);
            }
        } finally {
            lock.unlock();
        }
        var cause = new RunCancelledException(RunCancelledException.Reason.TIMEOUT);
        end(new AiEvent.Error("The in-process turn exceeded its bound of " + bound, "timeout", false),
                cause, () -> { });
    }

    // ---- consumer helpers, under the lock ----

    private AiEvent take() {
        var next = queue.poll();
        if (next != null) {
            if (next instanceof AiEvent.TextDelta delta && delta.text() != null) {
                queuedChars -= delta.text().length();
            }
            return next;
        }
        if (terminal != null && !terminalRead) {
            terminalRead = true;
            return terminal;
        }
        return null;
    }

    private TurnOutcome<T> classify() {
        var usageValue = Optional.ofNullable(usage);
        var textValue = text.toString();
        if (overflowed) {
            return outcome(TurnStatus.FAILED, null, textValue, usageValue);
        }
        if (timedOut) {
            return outcome(TurnStatus.TIMED_OUT, null, textValue, usageValue);
        }
        if (failure != null) {
            var status = switch (failure) {
                case RequestDeniedException ignored -> TurnStatus.DENIED;
                case RunCancelledException ignored -> TurnStatus.CANCELLED;
                default -> cancelRequested.get() ? TurnStatus.CANCELLED : TurnStatus.FAILED;
            };
            return outcome(status, null, textValue, usageValue);
        }
        if (type == String.class) {
            return outcome(TurnStatus.COMPLETED, type.cast(textValue), textValue, usageValue);
        }
        if (type.isInstance(entity)) {
            return outcome(TurnStatus.COMPLETED, type.cast(entity), textValue, usageValue);
        }
        var reason = parseFailure != null ? parseFailure
                : "the answer carried no " + type.getSimpleName();
        return new TurnOutcome<>(TurnStatus.UNPARSED, Optional.empty(), textValue, usageValue, duration,
                Optional.of(new StructuredOutputParser.StructuredOutputException(reason)), sessionId);
    }

    private TurnOutcome<T> outcome(TurnStatus status, T value, String textValue, Optional<TokenUsage> usageValue) {
        return new TurnOutcome<>(status, Optional.ofNullable(value), textValue, usageValue, duration,
                Optional.ofNullable(failure), sessionId);
    }

    private boolean answer(String approvalId, String action) {
        if (approvalId == null || approvalId.isBlank()
                || approvalId.chars().anyMatch(c -> c == '/' || Character.isWhitespace(c))) {
            throw new IllegalArgumentException("not an approval id: " + approvalId);
        }
        return pipeline.tryResolveApproval(ApprovalRegistry.APPROVAL_PREFIX + approvalId + "/" + action);
    }

    private AiEvent.Complete completeEvent(String summary) {
        lock.lock();
        try {
            var counts = new LinkedHashMap<String, Object>();
            if (usage != null) {
                counts.put("input", usage.input());
                counts.put("output", usage.output());
                counts.put("total", usage.total());
            }
            return new AiEvent.Complete(summary, Map.copyOf(counts));
        } finally {
            lock.unlock();
        }
    }

    private static AiEvent.Error errorEvent(Throwable t) {
        var code = switch (t) {
            case RequestDeniedException ignored -> "denied";
            case RunCancelledException ignored -> "cancelled";
            default -> "failed";
        };
        return new AiEvent.Error(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(),
                code, false);
    }

    /** The sink the pipeline writes the turn to. */
    private final class Session implements StreamingSession {

        @Override
        public String sessionId() {
            return sessionId;
        }

        @Override
        public void send(String chunk) {
            offer(new AiEvent.TextDelta(chunk));
        }

        @Override
        public void sendMetadata(String key, Object value) {
            if (StructuredOutputParser.PARSE_FAILED_METADATA_KEY.equals(key)) {
                lock.lock();
                try {
                    parseFailure = String.valueOf(value);
                } finally {
                    lock.unlock();
                }
            }
        }

        @Override
        public void usage(TokenUsage reported) {
            if (reported == null) {
                return;
            }
            lock.lock();
            try {
                usage = reported;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void progress(String message) {
            offer(new AiEvent.Progress(message, null));
        }

        @Override
        public void emit(AiEvent event) {
            switch (event) {
                case AiEvent.TextDelta delta -> send(delta.text());
                case AiEvent.Error err -> error(new AiException(err.message()));
                case AiEvent.Complete c -> complete(c.summary());
                case AiEvent.EntityComplete complete -> {
                    lock.lock();
                    try {
                        entity = complete.entity();
                    } finally {
                        lock.unlock();
                    }
                    offer(event);
                }
                default -> offer(event);
            }
        }

        @Override
        public void complete() {
            end(completeEvent(null), null, () -> { });
        }

        @Override
        public void complete(String summary) {
            end(completeEvent(summary), null, () -> { });
        }

        @Override
        public void error(Throwable t) {
            var cause = t != null ? t : new AiException("the turn failed");
            end(errorEvent(cause), cause, () -> { });
        }

        @Override
        public boolean isClosed() {
            lock.lock();
            try {
                return terminal != null;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public boolean hasErrored() {
            lock.lock();
            try {
                return terminal != null && failure != null;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public Optional<Instant> turnDeadline() {
            return Optional.of(Instant.now().plusNanos(Math.max(0, deadlineNanos - System.nanoTime())));
        }

        @Override
        public boolean isTurnCancelled() {
            return cancelRequested.get();
        }
    }
}
