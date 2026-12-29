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
package org.atmosphere.ai.human;

import org.atmosphere.ai.ApplicationProperties;
import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.approval.ApprovalRegistry;
import org.atmosphere.ai.resume.RunReattachSupport;
import org.atmosphere.cpr.AtmosphereConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The questions of one application that wait for a human's answer, by request
 * id. Each application has its own ({@link #of(AtmosphereConfig)}): one
 * application's answers never reach another's questions, and its shutdown
 * withdraws what is still pending (Correctness Invariant #1).
 *
 * <h2>The wire</h2>
 * A question's request id is {@code hin_} followed by 24 hex characters
 * (tool approvals use {@code apr_}). Its answer travels on the approval wire:
 * <pre>
 * /__approval/hin_…/respond &lt;json&gt;     the answer, read as the question's type
 * /__approval/hin_…/deny [reason]       the human declines
 * </pre>
 * Any other action, an empty {@code respond}, a payload over
 * {@value #MAX_ANSWER_BYTES} bytes or one that does not read as the answer
 * type leaves the question pending; the answerer is told
 * ({@link AnswerOutcome}). A deny reason is trimmed and capped at
 * {@value #MAX_REASON_CHARS} characters. The first accepted answer wins.
 *
 * <h2>Who may answer</h2>
 * Checked before anything is resolved, failing closed. A question asked on a
 * pipeline path (A2A, AG-UI, in-process) is answered through a pipeline, never
 * through an endpoint connection, and one asked on an endpoint connection
 * through an endpoint connection, never through a pipeline, whatever the
 * principal or roles of the answerer. Then:
 * <ul>
 *   <li>a holder of one of the question's reviewer roles, when it names any;</li>
 *   <li>the run's principal. A run whose principal could not be resolved
 *       ({@link RunReattachSupport#UNRESOLVED}) is answered by reviewers only.
 *       An {@code anonymous} run is answered by an anonymous answerer on the
 *       connection the asking turn is registered on (the connection that
 *       asked, or the one a reloaded client reattached the run to): the same
 *       posture as a tool approval, where holding the connection is the
 *       authority. An authenticated run is answered from any connection of
 *       its principal (or, on a pipeline path, by a caller of that user).</li>
 * </ul>
 * A refused answer is logged at WARN without its content, and the question
 * stays pending.
 *
 * <h2>Bounds</h2>
 * At most {@link #capacity()} questions are pending ({@value #DEFAULT_CAPACITY}
 * by default); a question past that is refused with a
 * {@link RejectedExecutionException} rather than dropped. Every way a
 * question ends removes it.
 *
 * <h2>Parked questions</h2>
 * A question a durable run parked on ({@link HumanDesk}: it outlives its turn)
 * is pending here with no thread waiting for it. Who may answer it is checked
 * as for any question, and its answer is read as its type, but the answer is
 * accepted only once the application's {@link ParkedSettler} recorded it: with
 * none installed, or past the question's deadline, the answer is
 * {@link AnswerOutcome#UNKNOWN} and nothing is acknowledged. The application's
 * shutdown drops a parked question without ending it: the run's journal and
 * its timer keep it.
 *
 * @since 4.0
 */
public final class HumanInputs {

    private static final Logger logger = LoggerFactory.getLogger(HumanInputs.class);

    /** What a human-input request id starts with. */
    public static final String ID_PREFIX = "hin_";

    /** How many questions an application holds pending by default. */
    public static final int DEFAULT_CAPACITY = 10_000;

    /** The largest answer payload, in UTF-8 bytes. */
    public static final int MAX_ANSWER_BYTES = 64 * 1024;

    /** The longest deny reason kept, in characters. */
    public static final int MAX_REASON_CHARS = 1024;

    /** The principal of a run nobody authenticated. */
    public static final String ANONYMOUS = "anonymous";

    /** The configuration property that holds an application's registry. */
    static final String PROPERTY = HumanInputs.class.getName();

    private static final String MESSAGE_PREFIX = ApprovalRegistry.APPROVAL_PREFIX + ID_PREFIX;
    private static final Pattern REQUEST_ID = Pattern.compile("hin_[0-9a-f]{24}");

    /** How an answer sent on the wire was taken. */
    public enum AnswerOutcome {
        /** Not a human-input answer: not {@code /__approval/hin_…}. */
        NOT_HUMAN_INPUT,
        /** No question by that id is pending here (never asked, answered or ended). */
        UNKNOWN,
        /** The answer was accepted and ends the question. */
        ACCEPTED,
        /** The answerer may not answer this question; it stays pending. */
        REFUSED,
        /** The answer does not read as the question's type, or its action is unknown; it stays pending. */
        MALFORMED,
        /** The answer is over {@link #MAX_ANSWER_BYTES}; it stays pending. */
        TOO_LARGE,
        /**
         * The question a durable run parked on ended already while it was
         * still pending here: its journal recorded another ending first (its
         * expiry, or an answer recorded elsewhere), or its run is being driven
         * on already; this one is not recorded. Once the question ended here it
         * is no longer pending, and a later answer is {@link #UNKNOWN}.
         */
        ALREADY_ANSWERED,
        /**
         * The answer to a question a durable run parked on could not be
         * recorded now: its run's journal or lease refused or failed, or
         * another answer, its expiry or a cancel is being recorded and may
         * still fail. Nothing was acknowledged: send it again.
         */
        BUSY
    }

    /**
     * Who sends an answer.
     *
     * @param principal    the answerer's principal ({@link #ANONYMOUS} when
     *                     nobody authenticated them); {@code null} or
     *                     {@link RunReattachSupport#UNRESOLVED} matches no run
     * @param connectionId the endpoint connection the answer arrived on, or
     *                     {@code null} for an answer through a pipeline
     * @param roles        the answerer's roles ({@code ai.userRoles})
     */
    public record Answerer(String principal, String connectionId, Set<String> roles) {
        public Answerer {
            roles = roles == null ? Set.of() : Set.copyOf(roles);
        }

        /**
         * An answer through a pipeline (A2A, AG-UI, in-process) for {@code user},
         * as the code that dispatched it asserts it, with no roles.
         *
         * @param user the asserted user, or {@code null} when unknown
         */
        public static Answerer pipeline(String user) {
            return new Answerer(user == null || user.isBlank() ? ANONYMOUS : user, null, Set.of());
        }

        /**
         * Whether this answerer is the principal a run belongs to: the rule
         * by which an answer to one of the run's questions, and an answer to
         * one of its tool approvals another node relayed
         * ({@code ClusterApprovalRelay}), is taken as the run owner's.
         *
         * <p>Fails closed: a run with no known principal, and one whose
         * principal could not be resolved ({@link RunReattachSupport#UNRESOLVED}),
         * match nobody, and neither does such an answerer. A run nobody
         * authenticated ({@link #ANONYMOUS}, or a blank principal) is never
         * matched by that name alone, which every such caller shares: only
         * from a connection its turn is registered on.</p>
         *
         * @param runPrincipal     the run's principal, or {@code null} when unknown
         * @param servesConnection whether an endpoint connection id is one the
         *                         run's turn is registered on; {@code null} for
         *                         a run on a pipeline path, answered through a
         *                         pipeline only
         */
        public boolean ownsRun(String runPrincipal, Predicate<String> servesConnection) {
            if ((servesConnection == null) != (connectionId == null)) {
                return false;
            }
            if (runPrincipal == null || principal == null
                    || RunReattachSupport.UNRESOLVED.equals(runPrincipal)
                    || RunReattachSupport.UNRESOLVED.equals(principal)
                    || !runPrincipal.equals(principal)) {
                return false;
            }
            if (!ANONYMOUS.equals(runPrincipal) && !runPrincipal.isBlank()) {
                return true;
            }
            return servesConnection == null || servesConnection.test(connectionId);
        }
    }

    /**
     * Who asked: the run's principal and where the asking turn is reached.
     *
     * @param principal  the run's principal
     * @param connection whether an endpoint connection id is one the asking turn
     *                   is registered on; {@code null} for a turn on a pipeline path
     */
    record Asker(String principal, Predicate<String> connection) {
    }

    /**
     * A question a durable run parked on.
     *
     * @param requestId the question's request id
     * @param runId     the parked run
     * @param stepKey   the key of the question's {@code HUMAN_INPUT} step in the run's journal
     * @param deadline  when the question expires
     */
    public record ParkedQuestion(String requestId, String runId, String stepKey, Instant deadline) {
        public ParkedQuestion {
            Objects.requireNonNull(requestId, "requestId");
            Objects.requireNonNull(runId, "runId");
            Objects.requireNonNull(stepKey, "stepKey");
            Objects.requireNonNull(deadline, "deadline");
        }
    }

    /**
     * Records the answer to a parked question in its run's journal, so the run
     * wakes with it. Called on the answering thread, after the answerer was
     * authorized and the answer read as the question's type.
     */
    @FunctionalInterface
    public interface ParkedSettler {

        /**
         * Record {@code answer} to {@code question}.
         *
         * @return {@link AnswerOutcome#ACCEPTED} only once the answer is
         *         recorded; the question then ends
         *         ({@link HumanInputs#endParked}). Anything else leaves it
         *         pending, and nothing was acknowledged
         */
        AnswerOutcome settle(ParkedQuestion question, HumanAnswer<?> answer);
    }

    private final ConcurrentHashMap<String, Pending<?>> pending = new ConcurrentHashMap<>();
    private final ReentrantLock registration = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final int capacity;
    private volatile ParkedSettler parkedSettler;

    private HumanInputs(int capacity, boolean closed) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive: " + capacity);
        }
        this.capacity = capacity;
        this.closed.set(closed);
    }

    /**
     * The registry of the application {@code config} belongs to, created on first
     * use. The application's shutdown withdraws its pending questions and
     * closes it.
     *
     * @param config the application's configuration
     * @return the application's registry; a closed one, whose questions are
     *         withdrawn at once, once the application was destroyed
     */
    public static HumanInputs of(AtmosphereConfig config) {
        Objects.requireNonNull(config, "config");
        return ApplicationProperties.<HumanInputs>computeIfAbsent(config, PROPERTY, () -> {
            var created = new HumanInputs(DEFAULT_CAPACITY, false);
            config.shutdownHook(created::close);
            return created;
        }, HumanInputs::close).orElseGet(() -> new HumanInputs(DEFAULT_CAPACITY, true));
    }

    /**
     * The registry {@code desk}'s turns ask through, when it is a desk of
     * {@link HumanDesk#of(AtmosphereConfig)} or {@link HumanDesk#of(HumanInputs)}.
     *
     * @param desk a desk, or its view for a turn
     * @return its registry, or empty for a desk of another kind
     */
    public static java.util.Optional<HumanInputs> forDesk(HumanDesk desk) {
        return switch (desk) {
            case DefaultHumanDesk application -> java.util.Optional.of(application.inputs());
            case DefaultHumanDesk.TurnDesk turn -> java.util.Optional.of(turn.inputs());
            case null, default -> java.util.Optional.empty();
        };
    }

    /**
     * A registry of its own, for code with no application (tests, plain library
     * use); its creator closes it.
     *
     * @param capacity how many questions it holds pending
     * @return the registry
     */
    public static HumanInputs create(int capacity) {
        return new HumanInputs(capacity, false);
    }

    /**
     * Whether {@code message} is a human-input answer
     * ({@code /__approval/hin_…}), whatever becomes of it: such a message is
     * never a prompt.
     */
    public static boolean isHumanInputMessage(String message) {
        return message != null && message.startsWith(MESSAGE_PREFIX);
    }

    /**
     * The request id a human-input answer names, when it is a well-formed one.
     *
     * @param message what arrived on the wire
     * @return the {@code hin_…} id, or empty
     */
    public static java.util.Optional<String> requestIdOf(String message) {
        if (!isHumanInputMessage(message)) {
            return java.util.Optional.empty();
        }
        var rest = message.substring(ApprovalRegistry.APPROVAL_PREFIX.length());
        var slash = rest.indexOf('/');
        var requestId = slash < 0 ? rest.strip() : rest.substring(0, slash);
        return REQUEST_ID.matcher(requestId).matches()
                ? java.util.Optional.of(requestId) : java.util.Optional.empty();
    }

    /** How many questions this registry holds pending at most. */
    public int capacity() {
        return capacity;
    }

    /** How many questions are pending now. */
    public int pendingCount() {
        return pending.size();
    }

    /** Whether the question {@code requestId} waits for its answer here. */
    public boolean isPending(String requestId) {
        return requestId != null && pending.containsKey(requestId);
    }

    /** Whether this registry was closed: a question asked through it is withdrawn at once. */
    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Close this registry: what is pending is withdrawn
     * ({@link RunCancelledException.Reason#OPERATOR}, the host shutting the
     * application down), and nothing more is asked through it. Idempotent.
     */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        var withdrawn = 0;
        var dropped = 0;
        for (var entry : List.copyOf(pending.values())) {
            if (entry.parked != null) {
                // Its run is parked: the journal and the timer keep the question,
                // which a later start of the application asks again. Not ended.
                if (pending.remove(entry.requestId, entry)) {
                    dropped++;
                }
            } else if (entry.withdraw(RunCancelledException.Reason.OPERATOR)) {
                withdrawn++;
            }
        }
        if (withdrawn > 0) {
            logger.info("Withdrew {} pending human input question(s) on shutdown", withdrawn);
        }
        if (dropped > 0) {
            logger.info("Dropped {} parked human input question(s) on shutdown; their runs stay parked", dropped);
        }
    }

    /**
     * Install what records the answers to this registry's parked questions,
     * replacing the one installed before; {@code null} removes it, after which
     * an answer to a parked question is {@link AnswerOutcome#UNKNOWN}.
     */
    public void parkedSettler(ParkedSettler settler) {
        this.parkedSettler = settler;
    }

    /** The run parked on the question {@code requestId}, when it is pending here for a parked run. */
    public java.util.Optional<String> parkedRunOf(String requestId) {
        var entry = requestId != null ? pending.get(requestId) : null;
        return entry != null && entry.parked != null ? java.util.Optional.of(entry.parked.runId())
                : java.util.Optional.empty();
    }

    /**
     * What a durable run's journal records for {@code answer}, the ending of
     * one of its questions: the payload its {@code HUMAN_INPUT} step is
     * committed with, which the run's body reads back on its next drive.
     *
     * @throws IllegalArgumentException for a {@link HumanAnswer.Withdrawn},
     *         which is never recorded as an answer
     */
    public static String recordedAnswer(HumanAnswer<?> answer) {
        return AnswerCodec.encode(Objects.requireNonNull(answer, "answer"));
    }

    /** Whether the question {@code requestId} is pending here for a parked run. */
    public boolean isParked(String requestId) {
        var entry = requestId != null ? pending.get(requestId) : null;
        return entry != null && entry.parked != null;
    }

    /**
     * Take {@code message} as an answer from {@code answerer}.
     *
     * @param message  what arrived on the wire
     * @param answerer who sent it
     * @return how it was taken; only {@link AnswerOutcome#ACCEPTED} ends a question
     */
    public AnswerOutcome answer(String message, Answerer answerer) {
        return answer(message, answerer, false, false);
    }

    /**
     * {@link #answer} for a caller that relays an answer no question here
     * takes ({@link ClusterHumanInputRelay}, {@code relays} true): such an
     * answer is logged at DEBUG, the caller saying what became of it; with
     * {@code relays} false this is {@link #answer}, which logs it at WARN.
     *
     * @param message  what arrived on the wire
     * @param answerer who sent it
     * @param relays   whether the caller relays it when no question here takes it
     * @return how it was taken; only {@link AnswerOutcome#ACCEPTED} ends a question
     */
    public AnswerOutcome answer(String message, Answerer answerer, boolean relays) {
        return answer(message, answerer, relays, false);
    }

    /**
     * {@link #answer} for an answer another node relayed
     * ({@link ClusterHumanInputRelay}): every node of the cluster is offered
     * it, and all but the one holding the question find it unknown, which is
     * logged at DEBUG rather than WARN.
     */
    AnswerOutcome answerRelayed(String message, Answerer answerer) {
        return answer(message, answerer, false, true);
    }

    private AnswerOutcome answer(String message, Answerer answerer, boolean relays, boolean relayed) {
        Objects.requireNonNull(answerer, "answerer");
        if (!isHumanInputMessage(message)) {
            return AnswerOutcome.NOT_HUMAN_INPUT;
        }
        var rest = message.substring(ApprovalRegistry.APPROVAL_PREFIX.length());
        var slash = rest.indexOf('/');
        var requestId = slash < 0 ? rest.strip() : rest.substring(0, slash);
        if (!REQUEST_ID.matcher(requestId).matches()) {
            logger.warn("Human input answer with a malformed request id; ignored");
            return AnswerOutcome.UNKNOWN;
        }
        var entry = pending.get(requestId);
        if (entry == null) {
            if (relayed) {
                logger.debug("Relayed human input answer for {}, which is not pending here; ignored", requestId);
            } else if (relays) {
                logger.debug("Human input answer for {}, which is not pending here; to be relayed", requestId);
            } else {
                logger.warn("Human input answer for {}, which is not pending here; ignored", requestId);
            }
            return AnswerOutcome.UNKNOWN;
        }
        if (entry.parked != null && !Instant.now().isBefore(entry.parked.deadline())) {
            // Its deadline passed: the run's timer ends it, not this answer.
            logger.warn("Human input answer for {}, whose deadline passed; ignored", requestId);
            return AnswerOutcome.UNKNOWN;
        }
        if (!authorized(entry, answerer)) {
            logger.warn("Human input answer for {} refused: {} may not answer it", requestId,
                    answerer.principal());
            return AnswerOutcome.REFUSED;
        }
        if (slash < 0) {
            return AnswerOutcome.MALFORMED;
        }
        var command = rest.substring(slash + 1);
        var space = indexOfWhitespace(command);
        var action = (space < 0 ? command : command.substring(0, space)).toLowerCase(Locale.ROOT);
        var payload = space < 0 ? "" : command.substring(space + 1).strip();
        if (payload.length() > MAX_ANSWER_BYTES
                || payload.getBytes(StandardCharsets.UTF_8).length > MAX_ANSWER_BYTES) {
            logger.warn("Human input answer for {} refused: over {} bytes", requestId, MAX_ANSWER_BYTES);
            return AnswerOutcome.TOO_LARGE;
        }
        var by = answerer.principal();
        return switch (action) {
            case "respond" -> respond(entry, payload, by);
            case "deny" -> {
                var reason = payload.isEmpty() ? null
                        : payload.length() > MAX_REASON_CHARS ? payload.substring(0, MAX_REASON_CHARS).strip()
                        : payload;
                yield end(entry, new HumanAnswer.Declined<>(by, reason));
            }
            default -> {
                logger.warn("Human input answer for {} with unknown action '{}'; the question stays pending",
                        requestId, action.length() > 16 ? action.substring(0, 16) : action);
                yield AnswerOutcome.MALFORMED;
            }
        };
    }

    private <T> AnswerOutcome respond(Pending<T> entry, String payload, String by) {
        T value;
        try {
            value = AnswerCodec.read(payload, entry.question.answerType());
        } catch (IllegalArgumentException e) {
            logger.warn("Human input answer for {} is not a {}; the question stays pending", entry.requestId,
                    entry.question.answerType().getSimpleName());
            return AnswerOutcome.MALFORMED;
        }
        return end(entry, new HumanAnswer.Given<>(value, by));
    }

    /**
     * End {@code entry} with {@code ending}: a live question at once; a parked
     * one only once the application's {@link ParkedSettler} recorded it.
     */
    private <T> AnswerOutcome end(Pending<T> entry, HumanAnswer<T> ending) {
        if (entry.parked == null) {
            return entry.complete(ending) ? AnswerOutcome.ACCEPTED : AnswerOutcome.UNKNOWN;
        }
        var settler = parkedSettler;
        if (settler == null) {
            // Nothing here can record the answer: nothing is acknowledged.
            logger.warn("Human input answer for {}, whose run is parked: nothing records it here; ignored",
                    entry.requestId);
            return AnswerOutcome.UNKNOWN;
        }
        return settler.settle(entry.parked, ending);
    }

    /**
     * End the parked question {@code requestId} with {@code ending}, which its
     * run's journal recorded, and remove it.
     *
     * @return whether it was pending here, parked, and not ended before
     */
    public boolean endParked(String requestId, HumanAnswer<?> ending) {
        var entry = requestId != null ? pending.get(requestId) : null;
        if (entry == null || entry.parked == null) {
            return false;
        }
        var ended = entry.completeAny(ending);
        pending.remove(requestId, entry);
        return ended;
    }

    /**
     * Remove the parked question {@code requestId} without ending it: its run
     * parks no more (it ended, or asks the question live).
     *
     * @return whether it was pending here, parked
     */
    public boolean dropParked(String requestId) {
        var entry = requestId != null ? pending.get(requestId) : null;
        return entry != null && entry.parked != null && pending.remove(requestId, entry);
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    /** Whether {@code answerer} may answer {@code entry}; see the class Javadoc. */
    static boolean authorized(Pending<?> entry, Answerer answerer) {
        // A question asked on a pipeline path is answered through a pipeline, one
        // asked on an endpoint connection through an endpoint connection, whoever
        // answers: a pipeline caller's identity is only what its dispatching code
        // asserts, never an endpoint's authenticated principal, and the reverse.
        if ((entry.asker.connection() == null) != (answerer.connectionId() == null)) {
            return false;
        }
        var roles = entry.question.reviewerRoles();
        if (!roles.isEmpty()) {
            for (var role : answerer.roles()) {
                if (roles.contains(role)) {
                    return true;
                }
            }
        }
        return answerer.ownsRun(entry.asker.principal(), entry.asker.connection());
    }

    /** A random request id, for a question off the durable path. */
    static String randomRequestId() {
        var hex = UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
        return ID_PREFIX + hex.substring(0, 24);
    }

    /**
     * Register {@code question} pending under {@code requestId}. A stale question
     * still pending under that id (a drive of the same run that lost its lease
     * and still waits) is withdrawn first.
     *
     * @throws RejectedExecutionException when {@link #capacity()} questions are pending
     * @throws IllegalStateException      when this registry is closed
     */
    <T> Pending<T> register(String requestId, HumanQuestion<T> question, Asker asker, Instant deadline) {
        return register(new Pending<>(requestId, question, asker, deadline, null));
    }

    /**
     * Register {@code question}, which the run {@code parked} names parked on,
     * pending under its request id with no thread waiting for it: its answer
     * is recorded by the application's {@link ParkedSettler}. It counts toward
     * {@link #capacity()}.
     *
     * @throws RejectedExecutionException when {@link #capacity()} questions are pending
     * @throws IllegalStateException      when this registry is closed
     */
    <T> Pending<T> registerParked(HumanQuestion<T> question, Asker asker, ParkedQuestion parked) {
        Objects.requireNonNull(parked, "parked");
        return register(new Pending<>(parked.requestId(), question, asker, parked.deadline(), parked));
    }

    private <T> Pending<T> register(Pending<T> entry) {
        var requestId = entry.requestId;
        registration.lock();
        try {
            if (closed.get()) {
                throw new IllegalStateException("The application's human input registry is closed");
            }
            var stale = pending.get(requestId);
            if (stale == null && pending.size() >= capacity) {
                throw new RejectedExecutionException("The application already holds " + capacity
                        + " pending human input questions");
            }
            pending.put(requestId, entry);
            if (stale != null && stale.parked != null) {
                // The run that parked on it asks it again: nothing waits on the
                // parked entry, which is replaced, not ended.
                logger.debug("Human input {} parked earlier is asked again", requestId);
            } else if (stale != null) {
                logger.warn("Human input {} was asked again while still pending; the earlier wait is withdrawn",
                        requestId);
                stale.withdraw(RunCancelledException.Reason.OPERATOR);
            }
        } finally {
            registration.unlock();
        }
        // Closed while registering: the shutdown may have walked the map before the put.
        if (closed.get()) {
            if (entry.parked != null) {
                pending.remove(requestId, entry);
                throw new IllegalStateException("The application's human input registry is closed");
            }
            entry.withdraw(RunCancelledException.Reason.OPERATOR);
        }
        return entry;
    }

    /** Remove {@code entry}, not one registered under its id since. */
    void remove(Pending<?> entry) {
        pending.remove(entry.requestId, entry);
    }

    /** A question waiting for its answer. */
    static final class Pending<T> {

        final String requestId;
        final HumanQuestion<T> question;
        final Asker asker;
        final Instant deadline;
        /** The run that parked on it, or {@code null} for a question a thread waits for. */
        final ParkedQuestion parked;
        final CompletableFuture<HumanAnswer<T>> answer = new CompletableFuture<>();

        Pending(String requestId, HumanQuestion<T> question, Asker asker, Instant deadline, ParkedQuestion parked) {
            this.requestId = requestId;
            this.question = question;
            this.asker = asker;
            this.deadline = deadline;
            this.parked = parked;
        }

        /** End the question with {@code ending}, unless it ended already. */
        boolean complete(HumanAnswer<T> ending) {
            return answer.complete(ending);
        }

        /**
         * {@link #complete} with an ending its run's journal recorded, read as
         * this question's answer type.
         *
         * @throws ClassCastException when a given answer is not of that type
         */
        boolean completeAny(HumanAnswer<?> ending) {
            HumanAnswer<T> typed = switch (ending) {
                case HumanAnswer.Given<?> given ->
                        new HumanAnswer.Given<>(question.answerType().cast(given.answer()), given.answeredBy());
                case HumanAnswer.Declined<?> declined ->
                        new HumanAnswer.Declined<>(declined.answeredBy(), declined.reason());
                case HumanAnswer.Expired<?> expired -> new HumanAnswer.Expired<>(expired.deadline());
                case HumanAnswer.Withdrawn<?> withdrawn -> new HumanAnswer.Withdrawn<>(withdrawn.reason());
            };
            return answer.complete(typed);
        }

        boolean withdraw(RunCancelledException.Reason reason) {
            return complete(new HumanAnswer.Withdrawn<>(reason));
        }
    }
}
