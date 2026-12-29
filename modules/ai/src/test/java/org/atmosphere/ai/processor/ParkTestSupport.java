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
package org.atmosphere.ai.processor;

import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.human.HumanDesk;
import org.atmosphere.ai.human.HumanQuestion;
import org.atmosphere.ai.resume.DurableRuns;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKind;
import org.atmosphere.ai.resume.EffectRecord;
import org.atmosphere.ai.resume.EffectStatus;
import org.atmosphere.ai.resume.InMemoryEffectJournal;
import org.atmosphere.ai.resume.ParkTimers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** The doubles the parked-run tests drive a durable endpoint with. */
final class ParkTestSupport {

    private ParkTestSupport() {
    }

    /** The parameters of {@link ParkingEndpoint#onPrompt}. */
    static final Class<?>[] PARAMETERS = {String.class, StreamingSession.class, HumanDesk.class};

    private static final Pattern REQUEST_ID = Pattern.compile("hin_[0-9a-f]{24}");

    /** Deploy {@link ParkingEndpoint} on {@code node}, its turns timing out after {@code timeoutMillis}. */
    static AiEndpointHandler deployParking(DurableEndpointHarness node, long timeoutMillis) throws Exception {
        return node.deploy(ParkingEndpoint.class, PARAMETERS, new DurableEndpointHarness.StubRuntime(), null,
                java.util.Map.of(HumanDesk.class, HumanDesk.of(node.config())), timeoutMillis);
    }

    /** Install {@code timers} as the park timers of {@code node}'s application. */
    static ManualParkTimers installTimers(DurableEndpointHarness node) {
        var timers = new ManualParkTimers();
        DurableRuns.of(node.config()).installParkTimers(timers);
        return timers;
    }

    /** The request id of the question {@code r} was shown. */
    static String questionShownTo(DurableEndpointHarness node, org.atmosphere.cpr.AtmosphereResource r)
            throws InterruptedException {
        var found = new String[1];
        DurableEndpointHarness.awaitThat(() -> {
            for (var frame : node.written(r)) {
                if (frame.contains("\"human-input-required\"")) {
                    var matcher = REQUEST_ID.matcher(frame);
                    if (matcher.find()) {
                        found[0] = matcher.group();
                        return true;
                    }
                }
            }
            return false;
        }, "the connection must have been shown the question");
        return found[0];
    }

    /** The key of the first {@code HUMAN_INPUT} step of {@code runId}: its first question's. */
    static String stepKey(EffectJournal journal, String runId) {
        return journal.fold(runId).stream()
                .filter(e -> e.kind() == EffectKind.HUMAN_INPUT)
                .findFirst().orElseThrow().idempotencyKey();
    }

    /** The run id {@code r} was told. */
    static String runIdShownTo(DurableEndpointHarness node, org.atmosphere.cpr.AtmosphereResource r)
            throws InterruptedException {
        var found = new String[1];
        var runIdFrame = Pattern.compile("X-Atmosphere-Run-Id\",\"value\":\"([^\"]+)\"");
        DurableEndpointHarness.awaitThat(() -> {
            for (var frame : node.written(r)) {
                var matcher = runIdFrame.matcher(frame);
                if (matcher.find()) {
                    found[0] = matcher.group(1);
                    return true;
                }
            }
            return false;
        }, "the connection must have been told its run id");
        return found[0];
    }

    /**
     * Asks whether to ship, after sending {@code "before "}; what follows
     * depends on {@link #mode}. Records what each question ended with, or
     * threw.
     */
    public static class ParkingEndpoint {

        enum Mode {
            /** Sends how the question ended and completes. */
            PLAIN,
            /** Catches whatever the question throws, then sends, streams, asks again and completes. */
            SWALLOW,
            /** Catches whatever the question throws, then keeps its thread busy until {@link #stopLoop}. */
            LOOP,
            /** Asks from a thread of its own. */
            OTHER_THREAD,
            /** The first invocation blocks until {@link #crashHold} (a crash); the next one asks. */
            CRASH_FIRST,
            /** Asks, sends, asks a second question, sends both endings and completes. */
            TWO_QUESTIONS,
            /** Asks, then streams the prompt and the answer to the model, which completes the turn. */
            ASK_THEN_STREAM,
            /** Asks, then fails. */
            FAIL_AFTER,
            /** Streams the prompt to the model first (a runtime that leaves the turn open), then asks. */
            STREAM_THEN_ASK,
            /**
             * Moves its turn's deadline into the past, as a turn the watchdog
             * is about to end, then asks, sends how it ended and completes.
             */
            PAST_DEADLINE_ASK,
            /**
             * Ends its turn ({@code complete()}), then asks from a thread of its
             * own the turn left behind, records how it ended and how long it took.
             */
            ASK_AFTER_END,
            /**
             * Asks, sends {@code "part A "}, waits for {@link #wakeHold}, then
             * sends {@code "part B "} and {@code "part C"} and completes.
             */
            WAKE_IN_PARTS,
            /** Asks nothing: waits for {@link #wakeHold}, then streams the prompt to the model. */
            HOLD_THEN_STREAM
        }

        static volatile Mode mode = Mode.PLAIN;
        static volatile Duration timeout = Duration.ofMinutes(10);
        /** The roles that may answer besides the run's owner; none by default. */
        static volatile String[] reviewers = new String[0];
        static final AtomicInteger PROMPTS = new AtomicInteger();
        static final List<Object> OUTCOMES = new CopyOnWriteArrayList<>();
        static volatile Thread promptThread;
        static volatile CountDownLatch stopLoop = new CountDownLatch(1);
        static volatile CountDownLatch crashHold = new CountDownLatch(1);
        static volatile CountDownLatch crashed = new CountDownLatch(1);
        /** Counted down once {@link Mode#WAKE_IN_PARTS} sent its first part, or {@link Mode#HOLD_THEN_STREAM} waits. */
        static volatile CountDownLatch firstPartSent = new CountDownLatch(1);
        /** What {@link Mode#WAKE_IN_PARTS} waits for before its other parts, and {@link Mode#HOLD_THEN_STREAM}. */
        static volatile CountDownLatch wakeHold = new CountDownLatch(1);
        /** How long the question {@link Mode#ASK_AFTER_END} asked took to end, in milliseconds. */
        static final AtomicReference<Long> ASK_MILLIS = new AtomicReference<>();

        static void reset() {
            stopLoop.countDown();
            crashHold.countDown();
            wakeHold.countDown();
            mode = Mode.PLAIN;
            timeout = Duration.ofMinutes(10);
            reviewers = new String[0];
            PROMPTS.set(0);
            OUTCOMES.clear();
            promptThread = null;
            stopLoop = new CountDownLatch(1);
            crashHold = new CountDownLatch(1);
            crashed = new CountDownLatch(1);
            firstPartSent = new CountDownLatch(1);
            wakeHold = new CountDownLatch(1);
            ASK_MILLIS.set(null);
        }

        @Prompt
        public void onPrompt(String message, StreamingSession session, HumanDesk desk) {
            var invocation = PROMPTS.incrementAndGet();
            promptThread = Thread.currentThread();
            if (mode == Mode.CRASH_FIRST && invocation == 1) {
                crashed.countDown();
                try {
                    crashHold.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            session.send("before ");
            var asked0 = HumanQuestion.of("confirm", "Ship it?", String.class).timeout(timeout);
            final var question = reviewers.length > 0 ? asked0.reviewers(reviewers) : asked0;
            switch (mode) {
                case STREAM_THEN_ASK -> {
                    session.stream(message);
                    var answer = desk.ask(question);
                    OUTCOMES.add(answer);
                    session.send("ended " + answer);
                    session.complete();
                }
                case FAIL_AFTER -> {
                    OUTCOMES.add(desk.ask(question));
                    throw new IllegalStateException("the order service is down");
                }
                case ASK_THEN_STREAM -> {
                    var answer = desk.ask(question);
                    OUTCOMES.add(answer);
                    session.stream(message + " with " + answer);
                }
                case PLAIN, CRASH_FIRST -> {
                    var answer = desk.ask(question);
                    OUTCOMES.add(answer);
                    session.send("ended " + answer);
                    session.complete();
                }
                case SWALLOW -> {
                    try {
                        OUTCOMES.add(desk.ask(question));
                    } catch (Throwable t) {
                        OUTCOMES.add(t);
                    }
                    session.send("after");
                    try {
                        session.stream("more");
                    } catch (Throwable t) {
                        OUTCOMES.add(t);
                    }
                    try {
                        OUTCOMES.add(desk.ask(HumanQuestion.of("second", "And this?", String.class)
                                .timeout(timeout)));
                    } catch (Throwable t) {
                        OUTCOMES.add(t);
                    }
                    session.complete();
                }
                case LOOP -> {
                    try {
                        OUTCOMES.add(desk.ask(question));
                    } catch (Throwable t) {
                        OUTCOMES.add(t);
                    }
                    // A body that ignores the park and its interrupt, until the test lets it go.
                    while (stopLoop.getCount() > 0) {
                        try {
                            stopLoop.await();
                        } catch (InterruptedException e) {
                            OUTCOMES.add(e);
                        }
                    }
                }
                case OTHER_THREAD -> {
                    var asked = new AtomicReference<Object>();
                    var asker = Thread.startVirtualThread(() -> {
                        try {
                            asked.set(desk.ask(question));
                        } catch (Throwable t) {
                            asked.set(t);
                        }
                    });
                    try {
                        asker.join();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    OUTCOMES.add(asked.get());
                    session.send("ended " + asked.get());
                    session.complete();
                }
                case TWO_QUESTIONS -> {
                    var first = desk.ask(question);
                    OUTCOMES.add(first);
                    session.send("first " + first + " ");
                    var second = desk.ask(HumanQuestion.of("second", "And this?", String.class).timeout(timeout));
                    OUTCOMES.add(second);
                    session.send("second " + second);
                    session.complete();
                }
                case PAST_DEADLINE_ASK -> {
                    if (!(session instanceof org.atmosphere.ai.AiStreamingSession turn)) {
                        throw new IllegalStateException("not an AiStreamingSession: " + session.getClass());
                    }
                    turn.setTurnDeadline(java.time.Instant.now().minusSeconds(1));
                    var answer = desk.ask(question);
                    OUTCOMES.add(answer);
                    session.send("ended " + answer);
                    session.complete();
                }
                case ASK_AFTER_END -> {
                    session.send("done");
                    session.complete();
                    var late = Thread.startVirtualThread(() -> {
                        var started = System.nanoTime();
                        try {
                            OUTCOMES.add(desk.ask(question));
                        } catch (Throwable t) {
                            OUTCOMES.add(t);
                        }
                        ASK_MILLIS.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    });
                    try {
                        late.join(Duration.ofSeconds(30));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                case WAKE_IN_PARTS -> {
                    var answer = desk.ask(question);
                    OUTCOMES.add(answer);
                    session.send("part A ");
                    firstPartSent.countDown();
                    try {
                        wakeHold.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    session.send("part B ");
                    session.send("part C");
                    session.complete();
                }
                case HOLD_THEN_STREAM -> {
                    firstPartSent.countDown();
                    try {
                        wakeHold.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    session.stream(message);
                }
                default -> throw new IllegalStateException("unknown mode " + mode);
            }
        }
    }

    /**
     * An in-memory journal that reports itself crash-durable, as the bundled
     * SQLite journal does, so an application over it may park its runs. Every
     * call is forwarded, the default methods included.
     */
    static class ParkableJournal implements EffectJournal {
        final InMemoryEffectJournal delegate;

        ParkableJournal() {
            this(new InMemoryEffectJournal());
        }

        ParkableJournal(InMemoryEffectJournal delegate) {
            this.delegate = delegate;
        }

        @Override
        public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
            return delegate.appendPending(runId, kind, idempotencyKey, requestDigest);
        }

        @Override
        public void commit(String runId, String idempotencyKey, String resultPayload) {
            delegate.commit(runId, idempotencyKey, resultPayload);
        }

        @Override
        public boolean supportsCommitIfPending() {
            return delegate.supportsCommitIfPending();
        }

        @Override
        public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
            return delegate.commitIfPending(runId, idempotencyKey, resultPayload);
        }

        @Override
        public void markFailed(String runId, String idempotencyKey, String reason) {
            delegate.markFailed(runId, idempotencyKey, reason);
        }

        @Override
        public Optional<EffectRecord> lookupCommitted(String runId, String idempotencyKey) {
            return delegate.lookupCommitted(runId, idempotencyKey);
        }

        @Override
        public List<EffectRecord> fold(String runId) {
            return delegate.fold(runId);
        }

        @Override
        public boolean listsPendingSteps() {
            return delegate.listsPendingSteps();
        }

        @Override
        public PendingPage pendingSteps(EffectKind kind, int limit, PendingCursor after) {
            return delegate.pendingSteps(kind, limit, after);
        }

        @Override
        public boolean listsCommittedSteps() {
            return delegate.listsCommittedSteps();
        }

        @Override
        public PendingPage committedSteps(EffectKind kind, int limit, PendingCursor after) {
            return delegate.committedSteps(kind, limit, after);
        }

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            return delegate.claimLease(runId, owner, ttl);
        }

        @Override
        public boolean renewLease(String runId, String owner, Duration ttl) {
            return delegate.renewLease(runId, owner, ttl);
        }

        @Override
        public boolean renewsLeaseAtomically() {
            return delegate.renewsLeaseAtomically();
        }

        @Override
        public void releaseLease(String runId, String owner) {
            delegate.releaseLease(runId, owner);
        }

        @Override
        public boolean tracksNodes() {
            return delegate.tracksNodes();
        }

        @Override
        public void announceNode(String owner, Duration ttl) {
            delegate.announceNode(owner, ttl);
        }

        @Override
        public boolean isNodeAlive(String owner) {
            return delegate.isNodeAlive(owner);
        }

        @Override
        public void withdrawNode(String owner) {
            delegate.withdrawNode(owner);
        }

        @Override
        public void markTerminal(String runId, EffectStatus terminal) {
            delegate.markTerminal(runId, terminal);
        }

        @Override
        public void removeRun(String runId) {
            delegate.removeRun(runId);
        }

        @Override
        public boolean durable() {
            return true;
        }

        @Override
        public String name() {
            return "parkable-in-memory";
        }

        @Override
        public int maxEffectsPerRun() {
            return delegate.maxEffectsPerRun();
        }
    }

    /**
     * A {@link ParkableJournal} that logs every write and lease call, in order,
     * as {@code call:kind-or-key}, and can be told to fail appending a key.
     */
    static final class LoggingJournal extends ParkableJournal {
        final List<String> log = new CopyOnWriteArrayList<>();
        /** Appending a key this matches throws. */
        volatile java.util.function.Predicate<String> failAppend = key -> false;
        /** Run before a {@link #commitIfPending}, with its key. */
        volatile Consumer<String> beforeCommitIfPending = key -> { };
        /** Record a prompt's input as an earlier version did: without whose its conversation is. */
        volatile boolean dropMemoryOwner;

        @Override
        public long appendPending(String runId, EffectKind kind, String idempotencyKey, String requestDigest) {
            log.add("append:" + kind + ":" + idempotencyKey);
            if (failAppend.test(idempotencyKey)) {
                throw new IllegalStateException("journal unavailable");
            }
            return super.appendPending(runId, kind, idempotencyKey, requestDigest);
        }

        @Override
        public void commit(String runId, String idempotencyKey, String resultPayload) {
            log.add("commit:" + idempotencyKey);
            super.commit(runId, idempotencyKey, dropMemoryOwner && resultPayload != null
                    ? resultPayload.replaceAll(",?\"memoryOwner\":(\"[^\"]*\"|null)", "") : resultPayload);
        }

        @Override
        public boolean commitIfPending(String runId, String idempotencyKey, String resultPayload) {
            beforeCommitIfPending.accept(idempotencyKey);
            log.add("commitIfPending:" + idempotencyKey);
            return super.commitIfPending(runId, idempotencyKey, resultPayload);
        }

        @Override
        public void markFailed(String runId, String idempotencyKey, String reason) {
            log.add("markFailed:" + idempotencyKey);
            super.markFailed(runId, idempotencyKey, reason);
        }

        /** Run before a {@link #claimLease}, with the run id. */
        volatile Consumer<String> beforeClaimLease = runId -> { };

        @Override
        public boolean claimLease(String runId, String owner, Duration ttl) {
            beforeClaimLease.accept(runId);
            log.add("claimLease:" + owner);
            return super.claimLease(runId, owner, ttl);
        }

        @Override
        public void releaseLease(String runId, String owner) {
            log.add("releaseLease:" + owner);
            super.releaseLease(runId, owner);
        }

        @Override
        public void markTerminal(String runId, EffectStatus terminal) {
            log.add("markTerminal:" + terminal);
            super.markTerminal(runId, terminal);
        }

        @Override
        public void removeRun(String runId) {
            log.add("removeRun");
            super.removeRun(runId);
        }

        /** Applied to each record {@link #fold} returns. */
        volatile java.util.function.UnaryOperator<org.atmosphere.ai.resume.EffectRecord> onFold = r -> r;

        @Override
        public List<org.atmosphere.ai.resume.EffectRecord> fold(String runId) {
            var rewrite = onFold;
            return super.fold(runId).stream().map(rewrite).toList();
        }

        /** How many logged calls start with {@code prefix}. */
        long count(String prefix) {
            return log.stream().filter(e -> e.startsWith(prefix)).count();
        }
    }

    /**
     * Park timers on a clock the test moves: nothing fires by itself
     * ({@link #fire}). Records every call, in order, and can be told to fail
     * or to hold its next {@link #arm}.
     */
    static final class ManualParkTimers implements ParkTimers {
        final ConcurrentHashMap<String, Armed> armed = new ConcurrentHashMap<>();
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile Consumer<Armed> handler;
        volatile RuntimeException failArm;
        /** When set, {@link #arm} waits for it before it arms. */
        volatile CountDownLatch holdArm;
        /** Counted down when {@link #arm} is entered. */
        final CountDownLatch armEntered = new CountDownLatch(1);
        /** Run with the run id when {@link #arm} is entered, on the arming thread. */
        volatile Consumer<String> onArm;

        @Override
        public void arm(String runId, String endpointPath, Instant fireAt) {
            calls.add("arm:" + runId);
            armEntered.countDown();
            var hook = onArm;
            if (hook != null) {
                hook.accept(runId);
            }
            var hold = holdArm;
            if (hold != null) {
                try {
                    hold.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failArm != null) {
                throw failArm;
            }
            armed.put(runId, new Armed(runId, endpointPath, fireAt, 0));
        }

        @Override
        public void rearm(Armed fired, Instant fireAt) {
            calls.add("rearm:" + fired.runId());
            armed.put(fired.runId(), new Armed(fired.runId(), fired.endpointPath(), fireAt, fired.attempt() + 1));
        }

        /** Run with the run id when {@link #cancel} is entered, on the cancelling thread. */
        volatile Consumer<String> onCancel;

        @Override
        public boolean cancel(String runId) {
            calls.add("cancel:" + runId);
            var hook = onCancel;
            if (hook != null) {
                hook.accept(runId);
            }
            return armed.remove(runId) != null;
        }

        /** Whether {@link #running()} says these timers fire. */
        volatile boolean running = true;

        @Override
        public boolean running() {
            return running;
        }

        @Override
        public void onFire(Consumer<Armed> handler) {
            this.handler = handler;
        }

        /** Fire the timer of {@code runId} as the timer service does: removed, then handed over. */
        void fire(String runId) {
            var timer = armed.remove(runId);
            var routed = handler;
            if (timer != null && routed != null) {
                routed.accept(timer);
            }
        }
    }

    /** A conversation store that outlives a node, as a shared Redis or SQLite one does. */
    static final class ConversationStore implements org.atmosphere.ai.ConversationPersistence {
        final java.util.Map<String, String> values = new ConcurrentHashMap<>();
        /** Run once, before the next {@link #save}. */
        final AtomicReference<Runnable> beforeSave = new AtomicReference<>();

        @Override
        public Optional<String> load(String conversationId) {
            return Optional.ofNullable(values.get(conversationId));
        }

        @Override
        public void save(String conversationId, String data) {
            var hook = beforeSave.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            values.put(conversationId, data);
        }

        @Override
        public void remove(String conversationId) {
            values.remove(conversationId);
        }
    }
}
