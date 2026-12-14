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
        TOO_LARGE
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

    private final ConcurrentHashMap<String, Pending<?>> pending = new ConcurrentHashMap<>();
    private final ReentrantLock registration = new ReentrantLock();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final int capacity;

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
        for (var entry : List.copyOf(pending.values())) {
            if (entry.withdraw(RunCancelledException.Reason.OPERATOR)) {
                withdrawn++;
            }
        }
        if (withdrawn > 0) {
            logger.info("Withdrew {} pending human input question(s) on shutdown", withdrawn);
        }
    }

    /**
     * Take {@code message} as an answer from {@code answerer}.
     *
     * @param message  what arrived on the wire
     * @param answerer who sent it
     * @return how it was taken; only {@link AnswerOutcome#ACCEPTED} ends a question
     */
    public AnswerOutcome answer(String message, Answerer answerer) {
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
            logger.warn("Human input answer for {}, which is not pending here; ignored", requestId);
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
                yield entry.complete(new HumanAnswer.Declined<>(by, reason))
                        ? AnswerOutcome.ACCEPTED : AnswerOutcome.UNKNOWN;
            }
            default -> {
                logger.warn("Human input answer for {} with unknown action '{}'; the question stays pending",
                        requestId, action.length() > 16 ? action.substring(0, 16) : action);
                yield AnswerOutcome.MALFORMED;
            }
        };
    }

    private static <T> AnswerOutcome respond(Pending<T> entry, String payload, String by) {
        T value;
        try {
            value = AnswerCodec.read(payload, entry.question.answerType());
        } catch (IllegalArgumentException e) {
            logger.warn("Human input answer for {} is not a {}; the question stays pending", entry.requestId,
                    entry.question.answerType().getSimpleName());
            return AnswerOutcome.MALFORMED;
        }
        return entry.complete(new HumanAnswer.Given<>(value, by)) ? AnswerOutcome.ACCEPTED : AnswerOutcome.UNKNOWN;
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
        var runPrincipal = entry.asker.principal();
        var principal = answerer.principal();
        if (runPrincipal == null || principal == null
                || RunReattachSupport.UNRESOLVED.equals(runPrincipal)
                || RunReattachSupport.UNRESOLVED.equals(principal)
                || !runPrincipal.equals(principal)) {
            return false;
        }
        if (!ANONYMOUS.equals(runPrincipal)) {
            return true;
        }
        var connection = entry.asker.connection();
        return connection == null || connection.test(answerer.connectionId());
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
        var entry = new Pending<>(requestId, question, asker, deadline);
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
            if (stale != null) {
                logger.warn("Human input {} was asked again while still pending; the earlier wait is withdrawn",
                        requestId);
                stale.withdraw(RunCancelledException.Reason.OPERATOR);
            }
        } finally {
            registration.unlock();
        }
        // Closed while registering: the shutdown may have walked the map before the put.
        if (closed.get()) {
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
        final CompletableFuture<HumanAnswer<T>> answer = new CompletableFuture<>();

        Pending(String requestId, HumanQuestion<T> question, Asker asker, Instant deadline) {
            this.requestId = requestId;
            this.question = question;
            this.asker = asker;
            this.deadline = deadline;
        }

        /** End the question with {@code ending}, unless it ended already. */
        boolean complete(HumanAnswer<T> ending) {
            return answer.complete(ending);
        }

        boolean withdraw(RunCancelledException.Reason reason) {
            return complete(new HumanAnswer.Withdrawn<>(reason));
        }
    }
}
