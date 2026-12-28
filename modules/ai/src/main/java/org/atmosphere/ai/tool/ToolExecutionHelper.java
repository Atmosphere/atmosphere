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
package org.atmosphere.ai.tool;

import org.atmosphere.ai.AiEvent;
import org.atmosphere.ai.StreamIdleWatchdog;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.approval.ApprovalRegistry;
import org.atmosphere.ai.approval.ApprovalResolution;
import org.atmosphere.ai.approval.ApprovalStrategy;
import org.atmosphere.ai.approval.PendingApproval;
import org.atmosphere.ai.approval.ToolApprovalPolicy;
import org.atmosphere.ai.resume.DurableRunContext;
import org.atmosphere.ai.resume.EffectJournal;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.resume.EffectKind;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Shared helper for executing Atmosphere tools and formatting results.
 * Extracted from the duplicated try/catch/log/format pattern found in
 * {@code SpringAiToolBridge}, {@code LangChain4jToolBridge}, and
 * {@code AdkToolBridge}.
 *
 * <p>Each adapter's tool bridge still handles the framework-specific
 * wrapping (Spring AI {@code ToolCallback}, LangChain4j
 * {@code ToolExecutionResultMessage}, ADK {@code Single<Map>}), but
 * this helper provides the common execution and formatting logic.</p>
 */
public final class ToolExecutionHelper {

    private static final Logger logger = LoggerFactory.getLogger(ToolExecutionHelper.class);

    /** What a tool call answers when its turn was cancelled before it was dispatched. */
    public static final String TURN_CANCELLED_RESULT =
            "{\"error\":\"The run was cancelled; the tool was not executed.\"}";

    /**
     * The result a tool gets when its turn already ended (an error, an approval
     * that ran out with the turn) before it was dispatched.
     */
    public static final String TURN_ENDED_RESULT =
            "{\"error\":\"The turn already ended; the tool was not executed.\"}";

    /** What a tool call answers when its turn was cancelled while it ran. */
    static final String TURN_CANCELLED_TOOL_RESULT =
            "{\"error\":\"The run was cancelled; the tool did not finish.\"}";

    /** The {@code tool-error} text of a tool call whose turn was cancelled before it was dispatched. */
    static final String TURN_CANCELLED_ERROR = "The run was cancelled; the tool was not executed.";

    /**
     * The key of the effect-journal envelope that records a failed tool call
     * (see {@link #recordedPayload}). A successful call is recorded as the bare
     * string the model received, as it always was.
     */
    static final String RECORDED_ERROR_KEY = "atmosphere.toolError";

    /**
     * What one tool call produced: the string the model receives, and, when the
     * tool did not produce a result of its own (it threw, overran its deadline,
     * was interrupted, got invalid arguments, or its turn was cancelled before it
     * was dispatched), the error the {@code tool-error} frame reports. A refusal
     * (an approval denied or expired, a policy, permission or authorization
     * denial) is not an error: its {@code {"status":…,"message":…}} answer is
     * the call's result, reported as a {@code tool-result} that clients render
     * as denied or timed out.
     *
     * @param text      the string returned to the model
     * @param error     why the tool failed, or {@code null} when it did not
     * @param unrecorded whether the call ended without an outcome a durable
     *                   run may record: its turn was cancelled (it threw a
     *                   {@link org.atmosphere.ai.RunCancelledException}), or it
     *                   threw a {@link ToolFailedException#notRecorded} failure.
     *                   The run marks the call failed, so a resume runs it again
     * @param timedOut  whether the tool was stopped at its execution time
     *                   limit. Read by a caller that must tell such a call
     *                   from one that ran to its end, whatever the text says
     */
    record Outcome(String text, String error, boolean unrecorded, boolean timedOut) {
        Outcome(String text, String error) {
            this(text, error, false, false);
        }

        Outcome(String text, String error, boolean unrecorded) {
            this(text, error, unrecorded, false);
        }

        static Outcome result(String text) {
            return new Outcome(text, null);
        }

        static Outcome failure(String text, String error) {
            return new Outcome(text, error != null && !error.isBlank() ? error : "The tool failed.");
        }

        static Outcome unrecorded(String text, String error) {
            return new Outcome(text, error, true);
        }

        static Outcome timedOut(String text, String error) {
            return new Outcome(text, error, false, true);
        }

        boolean failed() {
            return error != null;
        }
    }

    /** Serializes reviewer-supplied structured approval responses to JSON. */
    private static final ObjectMapper RESPONSE_JSON = JsonMapper.builder().build();

    /**
     * Default tool-output offload threshold, in characters. A tool result
     * longer than this is written in full to the agent workspace and only a
     * truncated preview is returned to the model, keeping large outputs out of
     * the context window (deepagents-style disk offload). Overridable via
     * {@link #TOOL_OUTPUT_OFFLOAD_THRESHOLD_PROPERTY} /
     * {@link #TOOL_OUTPUT_OFFLOAD_THRESHOLD_ENV}; a resolved value {@code <= 0}
     * disables offload entirely.
     */
    public static final int DEFAULT_TOOL_OUTPUT_OFFLOAD_THRESHOLD = 8000;

    /**
     * System property overriding {@link #DEFAULT_TOOL_OUTPUT_OFFLOAD_THRESHOLD}.
     * Resolved sysprop-first, then {@link #TOOL_OUTPUT_OFFLOAD_THRESHOLD_ENV},
     * mirroring {@code AiConfig}'s dual-resolution knobs.
     */
    public static final String TOOL_OUTPUT_OFFLOAD_THRESHOLD_PROPERTY =
            "org.atmosphere.ai.toolOutputOffloadThreshold";

    /**
     * Environment variable overriding {@link #DEFAULT_TOOL_OUTPUT_OFFLOAD_THRESHOLD}.
     * See {@link #TOOL_OUTPUT_OFFLOAD_THRESHOLD_PROPERTY}.
     */
    public static final String TOOL_OUTPUT_OFFLOAD_THRESHOLD_ENV =
            "LLM_TOOL_OUTPUT_OFFLOAD_THRESHOLD";

    /**
     * Default per-tool execution bound, in seconds. A tool call is external
     * input — the model chooses it — so an unbounded blocking executor hangs
     * the agent turn forever (Correctness Invariant #3). The default matches
     * the coordinator's {@code AgentLimits.DEFAULT} 120s so a tool bound and
     * an agent-dispatch bound are the same order of magnitude. Override per
     * tool via {@link ToolDefinition.Builder#executionTimeout(long)} or
     * {@link org.atmosphere.ai.annotation.AiTool#timeoutSeconds()}, globally
     * via {@link #TOOL_EXECUTION_TIMEOUT_PROPERTY} /
     * {@link #TOOL_EXECUTION_TIMEOUT_ENV}; a resolved value {@code <= 0}
     * disables the bound and skips the watchdog entirely.
     *
     * <p>The bound never moves the tool body off the calling thread — see
     * {@link #executeWithDeadline} for why that is load-bearing.</p>
     */
    public static final long DEFAULT_TOOL_EXECUTION_TIMEOUT_SECONDS = 120L;

    /**
     * System property overriding {@link #DEFAULT_TOOL_EXECUTION_TIMEOUT_SECONDS}.
     * Resolved sysprop-first, then {@link #TOOL_EXECUTION_TIMEOUT_ENV},
     * mirroring the offload-threshold knobs.
     */
    public static final String TOOL_EXECUTION_TIMEOUT_PROPERTY =
            "org.atmosphere.ai.toolExecutionTimeout";

    /**
     * Environment variable overriding {@link #DEFAULT_TOOL_EXECUTION_TIMEOUT_SECONDS}.
     * See {@link #TOOL_EXECUTION_TIMEOUT_PROPERTY}.
     */
    public static final String TOOL_EXECUTION_TIMEOUT_ENV = "LLM_TOOL_EXECUTION_TIMEOUT";

    /** Characters of the full result kept in the preview returned to the model when offloading. */
    private static final int OFFLOAD_PREVIEW_CHARS = 1500;

    /** Characters not permitted in an offload file name (replaced with {@code _}). */
    private static final java.util.regex.Pattern UNSAFE_OFFLOAD_NAME_CHARS =
            java.util.regex.Pattern.compile("[^A-Za-z0-9_.-]");

    private ToolExecutionHelper() {
    }

    /**
     * Execute a tool and return the result as a string, without argument
     * validation. Prefer {@link #executeAndFormat(ToolDefinition, Map)} for
     * new callers so {@link ToolArgumentValidator} runs at the boundary.
     *
     * <p>On success, returns the result's {@code toString()} representation
     * (or {@code "null"} if the result is null). On failure, returns a JSON
     * error object with the exception message, or, for a
     * {@link ToolFailedException}, its message as written.</p>
     *
     * @param toolName the tool name (for logging)
     * @param executor the tool executor
     * @param args     the arguments to pass to the executor
     * @return the result string, or a JSON error object on failure
     */
    public static String executeAndFormat(String toolName, ToolExecutor executor,
                                          Map<String, Object> args) {
        return executeAndFormat(toolName, executor, args, Map.of());
    }

    /**
     * Injectables-aware variant of {@link #executeAndFormat(String, ToolExecutor, Map)}.
     * Passes framework-scoped instances ({@code StreamingSession},
     * {@code AgentFleet}, {@code AtmosphereResource}, ...) to the executor so
     * {@code @AiTool} methods can declare them as parameters and receive the
     * live instances without a {@link ThreadLocal} shim. Existing executors
     * unaware of injectables fall through to the legacy 1-arg
     * {@link ToolExecutor#execute(Map)} via the default method.
     */
    public static String executeAndFormat(String toolName, ToolExecutor executor,
                                          Map<String, Object> args,
                                          Map<Class<?>, Object> injectables) {
        return executeAndFormat(toolName, executor, args, injectables, 0L);
    }

    /**
     * Execution-bounded variant. {@code toolExecutionTimeout} is the tool's own
     * {@link ToolDefinition#executionTimeout()} (0 = framework default,
     * negative = unbounded); the effective bound is resolved by
     * {@link #resolveExecutionTimeout(long)}.
     */
    static String executeAndFormat(String toolName, ToolExecutor executor,
                                   Map<String, Object> args,
                                   Map<Class<?>, Object> injectables,
                                   long toolExecutionTimeout) {
        return execute(toolName, executor, args, injectables, toolExecutionTimeout).text();
    }

    /**
     * Run the executor and say how it went: its result, or the JSON error the
     * model receives together with the error a {@code tool-error} frame reports.
     */
    private static Outcome execute(String toolName, ToolExecutor executor,
                                   Map<String, Object> args,
                                   Map<Class<?>, Object> injectables,
                                   long toolExecutionTimeout) {
        var scope = injectables != null ? injectables : Map.<Class<?>, Object>of();
        var timeoutSeconds = resolveExecutionTimeout(toolExecutionTimeout);
        try {
            var result = timeoutSeconds > 0
                    ? executeWithDeadline(toolName, executor, args, scope, timeoutSeconds)
                    // Bound disabled: byte-identical inline call on the caller
                    // thread, exactly as before the bound existed.
                    : executor.execute(args, scope);
            logger.debug("Tool {} executed: {}", toolName, result);
            return Outcome.result(result != null ? result.toString() : "null");
        } catch (ToolTimeoutException e) {
            // Terminal path: the tool was interrupted, the turn continues. The
            // model sees a structured error it can react to (retry, pick a
            // different tool, tell the user) rather than the turn hanging.
            logger.warn("Tool {} exceeded its {}s execution bound and was abandoned. "
                    + "Raise it per tool via ToolDefinition.executionTimeout, globally "
                    + "via {}, or set a value <= 0 to disable the bound.",
                    toolName, timeoutSeconds, TOOL_EXECUTION_TIMEOUT_PROPERTY);
            var message = "Tool execution exceeded the " + timeoutSeconds
                    + "s deadline and was cancelled";
            return Outcome.timedOut("{\"error\":\"tool_timeout\",\"tool\":\""
                    + ToolBridgeUtils.escapeJson(toolName)
                    + "\",\"timeoutSeconds\":" + timeoutSeconds
                    + ",\"message\":\"" + message + "\"}", message);
        } catch (InterruptedException e) {
            // Not our deadline — the turn itself was cancelled from outside and
            // the throw cleared the flag. Re-assert it so the cancellation is
            // not stranded at this seam, and name it distinctly for the model.
            Thread.currentThread().interrupt();
            logger.debug("Tool {} was interrupted before completing", toolName);
            return Outcome.failure("{\"error\":\"tool_interrupted\",\"tool\":\""
                    + ToolBridgeUtils.escapeJson(toolName) + "\"}",
                    "The tool was interrupted before completing");
        } catch (Exception e) {
            // An @AiTool method is called reflectively: what it threw is the
            // cause, and the wrapper's own message is null.
            Throwable failure = e instanceof java.lang.reflect.InvocationTargetException wrapped
                    && wrapped.getCause() != null ? wrapped.getCause() : e;
            if (failure instanceof org.atmosphere.ai.RunCancelledException cancelled) {
                // The tool gave up because its turn was cancelled (a question
                // nobody is left to answer): it ends as a call of a cancelled
                // turn does, and is not an outcome a durable run records.
                logger.debug("Tool {} ended with its cancelled turn ({})", toolName, cancelled.reason().wire());
                return Outcome.unrecorded(TURN_CANCELLED_TOOL_RESULT, cancelled.getMessage());
            }
            if (failure instanceof ToolFailedException expected) {
                // A failure the tool reports to the model in its own words
                // (a file not found, a store not bound): the model reads the
                // text as written, the call still ends with a tool-error.
                var text = errorMessage(expected);
                logger.debug("Tool {} failed: {}", toolName, text);
                // A failure that is no outcome of the call (a question its turn
                // had no time left to show): a durable run does not record it.
                return expected.recorded() ? Outcome.failure(text, text) : Outcome.unrecorded(text, text);
            }
            logger.error("Tool {} execution failed", toolName, failure);
            var message = errorMessage(failure);
            return Outcome.failure("{\"error\":\"" + ToolBridgeUtils.escapeJson(message) + "\"}", message);
        }
    }

    /**
     * One-shot watchdog scheduler backing the tool execution deadline. Daemon
     * threads so it never holds JVM exit; {@code removeOnCancelPolicy} so the
     * near-universal "tool finished, cancel the watchdog" path evicts the task
     * from the delay queue immediately instead of leaving it to accumulate for
     * the length of the deadline (Correctness Invariant #3 — a bounded queue,
     * not one that grows with tool throughput).
     */
    private static final java.util.concurrent.ScheduledThreadPoolExecutor DEADLINE_WATCHDOG =
            createWatchdog();

    private static java.util.concurrent.ScheduledThreadPoolExecutor createWatchdog() {
        var scheduler = new java.util.concurrent.ScheduledThreadPoolExecutor(1, runnable -> {
            var thread = new Thread(runnable, "atmosphere-tool-deadline");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    /** Outcome of the race between the tool body and its deadline watchdog. */
    private enum DeadlineOutcome { RUNNING, TIMED_OUT, COMPLETED }

    /**
     * Run the executor <strong>inline on the calling thread</strong>, bounded by
     * {@code timeoutSeconds} via a watchdog that interrupts this thread on
     * expiry.
     *
     * <p>Running inline is deliberate and load-bearing: handing the tool body to
     * another thread would silently drop every non-inheritable {@link ThreadLocal}
     * the caller established — Spring's {@code SecurityContextHolder} and
     * {@code RequestContextHolder} above all — so a tool doing its own
     * authorization check would see a null authentication. That is a silent
     * security regression, so the deadline is enforced without a thread hop.</p>
     *
     * <p>The watchdog and the tool body race through a single CAS, so exactly one
     * of them wins: either the body finishes first and the watchdog is cancelled
     * before it can interrupt, or the watchdog commits to interrupting and the
     * body's outcome is reported as a timeout. Any interrupt this watchdog
     * delivered is cleared before returning, so a late-firing watchdog can never
     * leak an interrupt into whatever the thread does next (Invariant #2).
     * An interrupt that did <em>not</em> come from our watchdog — a genuinely
     * cancelled turn — is left intact and propagates.</p>
     *
     * <p><strong>Residual limitation:</strong> interruption is cooperative. A
     * tool body that catches {@link InterruptedException} and keeps working, or
     * that blocks in a non-interruptible call (an un-timeboxed socket read, a
     * tight CPU loop), will still overrun its deadline in wall-clock terms; it
     * is reported as a timeout once it finally returns. Bounding such a tool
     * requires the tool itself to honour interrupts or carry its own I/O
     * timeout — no caller-side mechanism short of killing the thread can force
     * it, and thread-killing is unsafe.</p>
     */
    private static Object executeWithDeadline(String toolName, ToolExecutor executor,
                                              Map<String, Object> args,
                                              Map<Class<?>, Object> scope,
                                              long timeoutSeconds) throws Exception {
        var outcome = new java.util.concurrent.atomic.AtomicReference<>(DeadlineOutcome.RUNNING);
        // Latched by the watchdog *after* it has actually delivered the
        // interrupt, so the losing side knows the signal has landed and can
        // clear it rather than racing the delivery.
        var interruptDelivered = new java.util.concurrent.CountDownLatch(1);
        var caller = Thread.currentThread();

        var watchdog = DEADLINE_WATCHDOG.schedule(() -> {
            if (outcome.compareAndSet(DeadlineOutcome.RUNNING, DeadlineOutcome.TIMED_OUT)) {
                try {
                    caller.interrupt();
                } finally {
                    interruptDelivered.countDown();
                }
            }
        }, timeoutSeconds, TimeUnit.SECONDS);

        try {
            var result = executor.execute(args, scope);
            if (outcome.compareAndSet(DeadlineOutcome.RUNNING, DeadlineOutcome.COMPLETED)) {
                return result;
            }
            // The watchdog won the race: the deadline was genuinely exceeded,
            // even though the body returned a value (it ignored the interrupt).
            // Report the timeout so the deadline means what it says.
            awaitInterruptDelivery(interruptDelivered);
            throw new ToolTimeoutException(toolName, timeoutSeconds);
        } catch (Exception e) {
            if (outcome.compareAndSet(DeadlineOutcome.RUNNING, DeadlineOutcome.COMPLETED)) {
                // A genuine tool failure that beat the deadline — reported
                // exactly as it is on the no-deadline path (Invariant #7).
                throw e;
            }
            // The failure is our own interrupt surfacing through the tool body.
            awaitInterruptDelivery(interruptDelivered);
            var timeout = new ToolTimeoutException(toolName, timeoutSeconds);
            timeout.addSuppressed(e);
            throw timeout;
        } finally {
            watchdog.cancel(false);
            if (outcome.get() == DeadlineOutcome.TIMED_OUT) {
                // Clear ONLY the interrupt our watchdog raised. When the body
                // completed first the flag can only be externally set (a
                // cancelled turn), and swallowing that would strand the cancel.
                Thread.interrupted();
            }
        }
    }

    /**
     * Wait, without blocking, for the watchdog to finish delivering its
     * interrupt. The watchdog CASes and interrupts back to back, so the window
     * is nanoseconds; spinning avoids a blocking wait that would itself throw
     * on the interrupt we are waiting for.
     */
    private static void awaitInterruptDelivery(java.util.concurrent.CountDownLatch delivered) {
        for (int i = 0; i < 10_000 && delivered.getCount() != 0; i++) {
            Thread.onSpinWait();
        }
    }

    /** Raised internally when a tool call exceeds its execution deadline. */
    private static final class ToolTimeoutException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ToolTimeoutException(String toolName, long timeoutSeconds) {
            super("Tool '" + toolName + "' exceeded its " + timeoutSeconds + "s execution deadline");
        }
    }

    /**
     * Resolve the effective execution bound: the tool's own value when
     * positive, else the {@link #TOOL_EXECUTION_TIMEOUT_PROPERTY} system
     * property, else {@link #TOOL_EXECUTION_TIMEOUT_ENV}, else
     * {@link #DEFAULT_TOOL_EXECUTION_TIMEOUT_SECONDS}. A negative tool value
     * disables the bound for that tool; a resolved global value {@code <= 0}
     * disables it everywhere. Parsing is lenient — a malformed value falls back
     * to the default rather than throwing (Correctness Invariant #4).
     */
    private static long resolveExecutionTimeout(long toolExecutionTimeout) {
        if (toolExecutionTimeout != 0) {
            return toolExecutionTimeout;
        }
        var raw = System.getProperty(TOOL_EXECUTION_TIMEOUT_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(TOOL_EXECUTION_TIMEOUT_ENV);
        }
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TOOL_EXECUTION_TIMEOUT_SECONDS;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            logger.warn("Ignoring malformed tool execution timeout '{}' (expected seconds)", raw);
            return DEFAULT_TOOL_EXECUTION_TIMEOUT_SECONDS;
        }
    }

    /**
     * Return a non-null, useful error description for a thrown exception.
     * Falls back to the simple class name when {@link Throwable#getMessage()}
     * is null or blank — NPEs and other no-message throws would otherwise
     * surface to the model as {@code "error":"null"}, which is opaque on
     * the wire and hides the actual failure class from observers.
     */
    private static String errorMessage(Throwable t) {
        var msg = t.getMessage();
        if (msg != null && !msg.isBlank()) {
            return msg;
        }
        return t.getClass().getSimpleName();
    }

    /**
     * Execute a tool with schema validation against the declared
     * {@link ToolDefinition#parameters()}. On validation failure, returns a
     * structured JSON error so the LLM can retry with corrected arguments
     * rather than receiving a runtime exception.
     *
     * <p>This is the uniform entry point for Phase 10 (Boundary Safety /
     * Correctness Invariant #4). Runtime bridges should call this method
     * rather than {@link #executeAndFormat(String, ToolExecutor, Map)} so
     * malformed LLM-supplied arguments are caught once at the shared seam
     * instead of varying per framework.</p>
     *
     * @param tool the tool definition (schema source)
     * @param args the arguments to pass to the executor
     * @return the result string, a validation error JSON, or an execution error JSON
     */
    public static String executeAndFormat(ToolDefinition tool, Map<String, Object> args) {
        var errors = ToolArgumentValidator.validate(tool, args);
        if (!errors.isEmpty()) {
            logger.info("Tool {} argument validation failed: {}", tool.name(), errors);
            return buildValidationErrorJson(tool.name(), errors);
        }
        return executeAndFormat(tool.name(), tool.executor(), args, Map.of(),
                tool.executionTimeout());
    }

    /**
     * Execute a tool with approval gate support. If the tool definition has
     * {@link ToolDefinition#requiresApproval()}, the execution pauses (parks
     * the virtual thread) until the client approves or denies. Before the
     * approval gate (and before any executor invocation) arguments are
     * validated against the tool's declared parameter schema; a validation
     * failure returns a structured JSON error without waking the approver
     * or firing the executor.
     *
     * @param toolName the tool name
     * @param tool     the tool definition
     * @param args     the arguments
     * @param session  the streaming session (for emitting approval events)
     * @param strategy the approval strategy (may be null if no approval support)
     * @return the result string, or a cancellation/timeout/validation error JSON
     */
    public static String executeWithApproval(String toolName, ToolDefinition tool,
                                             Map<String, Object> args,
                                             StreamingSession session,
                                             ApprovalStrategy strategy) {
        return executeWithApproval(toolName, tool, args, session, strategy, null);
    }

    /**
     * Policy-aware variant of {@link #executeWithApproval(String, ToolDefinition, Map, StreamingSession, ApprovalStrategy)}.
     * Phase 6 of the unified {@code @Agent} API: consult the session-scoped
     * {@link ToolApprovalPolicy} before deciding whether to gate the invocation.
     * The policy replaces the hardcoded {@code tool.requiresApproval()} check,
     * so callers can force-allow trusted tools, force-deny every tool
     * (shadow/preview mode), or supply a runtime predicate without touching
     * the {@code @AiTool} annotations.
     *
     * <p>When {@code policy} is {@code null}, falls back to
     * {@link ToolApprovalPolicy#annotated()} — identical behavior to the
     * legacy 5-arg overload.</p>
     *
     * @param toolName the tool name
     * @param tool     the tool definition
     * @param args     the arguments
     * @param session  the streaming session (for emitting approval events)
     * @param strategy the approval strategy (may be null if no approval support)
     * @param policy   the approval policy (may be null to default to annotated)
     * @return the result string, or a cancellation/timeout/validation error JSON
     */
    public static String executeWithApproval(String toolName, ToolDefinition tool,
                                             Map<String, Object> args,
                                             StreamingSession session,
                                             ApprovalStrategy strategy,
                                             ToolApprovalPolicy policy) {
        // The session's own injectables ARE the tool scope on the runtime
        // bridge paths: every bridge funnels through this overload, and the
        // pipeline threads the harness stores (AgentPlanStore,
        // AgentFileSystemProvider, ...) into the session via
        // ToolInjectablesSession. Dropping them here left the builtin
        // plan/file tool floors dead on every non-builtin runtime while the
        // console reported ACTIVE(builtin) (Invariants #5/#7).
        return executeWithApproval(toolName, tool, args, session, strategy, policy,
                session != null ? session.injectables() : Map.of());
    }

    /**
     * Injectables-aware overload — same semantics as
     * {@link #executeWithApproval(String, ToolDefinition, Map, StreamingSession, ApprovalStrategy, ToolApprovalPolicy)}
     * but threads framework-scoped instances through to
     * {@link ToolExecutor#execute(Map, Map)}. The session is already in the
     * injectables map when the caller supplies one keyed by {@code
     * StreamingSession.class}; adding it to {@code injectables} explicitly
     * lets {@code @AiTool} methods declare the concrete type too.
     *
     * <p>This is the one cross-runtime tool choke point, so it is also the
     * durable-execution memo seam. When a {@link DurableRunContext} is installed
     * for the session's run (durable runs enabled), each tool call is recorded in
     * the run's {@link EffectJournal} keyed by a content-addressed idempotency key
     * ({@link EffectKeys#toolCall}). A replay that re-walks the same tool sequence
     * gets a {@code COMMITTED} hit, skips the executor and every gate, re-emits
     * the {@code ToolStart} frame and the frame that ended the live call
     * ({@code ToolResult}, or {@code ToolError} for a call that failed), and
     * returns the recorded outcome — so the side effect runs at most once across a crash and
     * the wire sees an identical round. When durable runs are off (no scope, or
     * the {@link EffectJournal#NOOP} journal) this takes the byte-identical live
     * path with no memoization overhead.</p>
     *
     * <p>Once the call may run (its turn is neither cancelled nor ended), the
     * turn's {@link StreamIdleWatchdog} clock is paused until it returns or
     * throws, whatever path it takes (governance, {@code @Authorize}, approval,
     * execution, replay).</p>
     */
    public static String executeWithApproval(String toolName, ToolDefinition tool,
                                             Map<String, Object> args,
                                             StreamingSession session,
                                             ApprovalStrategy strategy,
                                             ToolApprovalPolicy policy,
                                             Map<Class<?>, Object> injectables) {
        if (session != null && session.isTurnCancelled()) {
            // The turn was cancelled (an operator, the prompter gone, the
            // sweep): a tool the model asked for before the cancel landed is
            // not dispatched, and no approval is requested for it.
            logger.debug("Tool {} not dispatched: the turn of session {} was cancelled",
                    toolName, session.sessionId());
            if (!session.isClosed()) {
                // Reported while the turn is still open; once the session has
                // written its cancelled frame, nothing may follow it.
                emitNotRun(toolName, args, session, TURN_CANCELLED_ERROR);
            }
            return TURN_CANCELLED_RESULT;
        }
        if (session != null && session.isClosed()) {
            // The turn already ended (an error, or an earlier tool of the same
            // round whose approval ran out with the turn): a tool left in the
            // round is not dispatched, and asks for no approval no one sees.
            logger.debug("Tool {} not dispatched: session {} already ended",
                    toolName, session.sessionId());
            // No frame either: the session's terminal frame was written, and
            // nothing may follow it on the wire or in the run's replay.
            return TURN_ENDED_RESULT;
        }
        // From here the call is not the model's: a slow tool, a parked approval,
        // governance or a replay never count as idle time for the turn's stream
        // idle bound. The pause is keyed by the session, so tools running
        // concurrently on other threads are covered too.
        var idlePause = StreamIdleWatchdog.pauseFor(session);
        try {
            return executeAdmitted(toolName, tool, args, session, strategy, policy, injectables);
        } finally {
            idlePause.close();
        }
    }

    /**
     * Run a tool for a caller that is not a model's turn, such as an MCP
     * {@code tools/call}, and return what the tool returned.
     *
     * <p>The call passes the gates of
     * {@link #executeWithApproval(String, ToolDefinition, Map, StreamingSession, ApprovalStrategy, ToolApprovalPolicy, Map)}:
     * argument validation, {@code @Authorize}, the tool permission policy,
     * {@code @RequiresApproval} and the execution time limit. Such a caller has
     * no turn to ask an approver in, and this form carries no roles or
     * permissions, so a tool that needs an approval and a tool that requires a
     * role or a permission are refused (default deny). A caller whose roles
     * are known uses {@link #executeOutsideTurn(ToolDefinition, Map, Set, Set)}.</p>
     *
     * @param tool the tool
     * @param args the arguments
     * @return the tool's own return value
     * @throws ToolNotExecutedException when the tool did not run to its end:
     *                                  refused by a gate, invalid arguments, or
     *                                  the execution time limit
     * @throws Exception                what the tool itself threw
     */
    public static Object executeOutsideTurn(ToolDefinition tool, Map<String, Object> args)
            throws Exception {
        return executeOutsideTurn(tool, args, Set.of(), Set.of());
    }

    /**
     * Run a tool for a caller that is not a model's turn and whose roles and
     * permissions are known, such as an authenticated MCP {@code tools/call}.
     *
     * <p>As {@link #executeOutsideTurn(ToolDefinition, Map)}, with
     * {@code @Authorize} decided on the roles and permissions given: a tool
     * that requires a role or a permission runs for a caller that holds it and
     * is refused for any other. A tool that needs an approval is still refused:
     * a role does not stand in for an approver.</p>
     *
     * @param tool        the tool
     * @param args        the arguments
     * @param roles       the caller's roles; empty for a caller with none
     * @param permissions the caller's permissions; empty for a caller with none
     * @return the tool's own return value
     * @throws ToolNotExecutedException when the tool did not run to its end:
     *                                  refused by a gate, invalid arguments, or
     *                                  the execution time limit
     * @throws Exception                what the tool itself threw
     */
    public static Object executeOutsideTurn(ToolDefinition tool, Map<String, Object> args,
                                            Set<String> roles, Set<String> permissions)
            throws Exception {
        var caller = new CallerAuthorities(
                roles == null ? Set.of() : Set.copyOf(roles),
                permissions == null ? Set.of() : Set.copyOf(permissions));
        return runOutsideTurn(tool, args, null, Map.<Class<?>, Object>of(CallerAuthorities.class, caller));
    }

    /**
     * Run a tool for a caller that is not a model's turn and that asks for
     * approvals itself, such as a plan executor behind its own approval gate.
     *
     * <p>As {@link #executeOutsideTurn(ToolDefinition, Map)}, with two
     * differences. With {@code approved} set, the caller states that the
     * approval this call needs was given, and a tool annotated
     * {@code @RequiresApproval} runs; an approval a
     * {@code ToolPermissionPolicy} asks for is not covered, and neither is
     * {@code @Authorize}. With {@code policies} given, the call is admitted by
     * those governance policies first, as a tool call of a turn is.</p>
     *
     * @param tool     the tool
     * @param args     the arguments
     * @param approved whether the caller obtained the approval the tool's
     *                 annotation asks for
     * @param policies the governance policies that admit the call; empty or
     *                 {@code null} for none
     * @return the tool's own return value
     * @throws ToolNotExecutedException when the tool did not run to its end:
     *                                  refused by a gate, invalid arguments, or
     *                                  the execution time limit
     * @throws Exception                what the tool itself threw
     */
    public static Object executeOutsideTurn(ToolDefinition tool, Map<String, Object> args,
                                            boolean approved,
                                            List<org.atmosphere.ai.governance.GovernancePolicy> policies)
            throws Exception {
        var scope = new java.util.LinkedHashMap<Class<?>, Object>();
        scope.put(CallerAuthorities.class, new CallerAuthorities(Set.of(), Set.of()));
        if (policies != null && !policies.isEmpty()) {
            scope.put(org.atmosphere.ai.governance.GovernancePolicyChain.class,
                    new org.atmosphere.ai.governance.GovernancePolicyChain(policies));
        }
        return runOutsideTurn(tool, args, approved ? ToolApprovalPolicy.allowAll() : null, scope);
    }

    private static Object runOutsideTurn(ToolDefinition tool, Map<String, Object> args,
                                         ToolApprovalPolicy policy, Map<Class<?>, Object> scope)
            throws Exception {
        var call = new CapturingExecutor(tool.executor());
        var gated = new ToolDefinition(tool.name(), tool.description(), tool.parameters(),
                tool.returnType(), call, tool.approvalMessage(), tool.approvalTimeout(),
                tool.executionTimeout(), tool.kind(), tool.authorization());
        // The live path, as a call with no session reaches it: there is no turn
        // to be cancelled or ended, no idle bound to pause and no durable run.
        var answer = executeWithApprovalLive(tool.name(), gated, args, null, null, policy, scope);
        var outcome = call.outcome.get();
        // A tool that ran past its time limit is reported as timed out, even
        // when it ignored the interrupt and returned, or threw for it. The
        // call's outcome says so: a tool's own answer is never read for it.
        if (outcome == null || answer.timedOut()) {
            throw new ToolNotExecutedException(notExecutedReason(answer.text()));
        }
        if (outcome.thrown() != null) {
            throw outcome.thrown();
        }
        return outcome.value();
    }

    /**
     * The roles and permissions of a caller that has no connection to read
     * them from, carried in the scope of one call for the {@code @Authorize}
     * gate.
     */
    private record CallerAuthorities(Set<String> roles, Set<String> permissions) {
    }

    /** The reason in the JSON a gate answered with, or that answer itself. */
    private static String notExecutedReason(String answer) {
        try {
            var node = RESPONSE_JSON.readTree(answer);
            if (node.path("message").isString()) {
                return node.path("message").stringValue();
            }
            if (node.path("error").isString()) {
                var reason = new StringBuilder(node.path("error").stringValue());
                var separator = ": ";
                for (var detail : node.path("details")) {
                    reason.append(separator).append(detail.asString());
                    separator = "; ";
                }
                return reason.toString();
            }
        } catch (RuntimeException e) {
            logger.trace("A gate's answer is not JSON; reporting it as written", e);
        }
        return answer;
    }

    /**
     * Records what the executor it wraps did, so the caller of a gate can tell
     * a tool that ran from one that was refused, and read its return value.
     */
    private static final class CapturingExecutor implements ToolExecutor {

        private record Ran(Object value, Exception thrown) { }

        private final ToolExecutor delegate;
        private final java.util.concurrent.atomic.AtomicReference<Ran> outcome =
                new java.util.concurrent.atomic.AtomicReference<>();

        CapturingExecutor(ToolExecutor delegate) {
            this.delegate = delegate;
        }

        @Override
        public Object execute(Map<String, Object> arguments) throws Exception {
            return execute(arguments, Map.of());
        }

        @Override
        public Object execute(Map<String, Object> arguments, Map<Class<?>, Object> injectables)
                throws Exception {
            try {
                var value = delegate.execute(arguments, injectables);
                outcome.set(new Ran(value, null));
                return value;
            } catch (Exception e) {
                outcome.set(new Ran(null, e));
                throw e;
            }
        }
    }

    /**
     * The body of
     * {@link #executeWithApproval(String, ToolDefinition, Map, StreamingSession, ApprovalStrategy, ToolApprovalPolicy, Map)}
     * once the call may run: the durable-run memo around the live path.
     */
    private static String executeAdmitted(String toolName, ToolDefinition tool,
                                          Map<String, Object> args,
                                          StreamingSession session,
                                          ApprovalStrategy strategy,
                                          ToolApprovalPolicy policy,
                                          Map<Class<?>, Object> injectables) {
        var ctx = DurableRunContext.of(session);
        if (ctx == null || ctx.journal() == EffectJournal.NOOP) {
            // Durable runs off: byte-identical live path, no memoization.
            return executeWithApprovalLive(toolName, tool, args, session, strategy, policy,
                    withCallSite(injectables, session, null)).text();
        }
        var journal = ctx.journal();
        // Advance the per-(tool,args) occurrence cursor exactly once per call, on
        // BOTH first-drive and replay, so identical repeated calls get distinct,
        // reproducible keys (delete_row(7) twice -> ordinals 0, 1).
        var canonicalArgs = EffectKeys.canonicalJson(args);
        var occurrence = ctx.nextToolOccurrence(toolName, canonicalArgs);
        var key = EffectKeys.toolCall(ctx.runId(), toolName, args, occurrence);
        // The run principal is part of the request digest, so a re-drive under a
        // different principal sees a digest mismatch on every prior tool effect
        // and re-executes live (re-running any approval gate) instead of
        // inheriting this run's recorded — possibly human-approved — outcomes
        // (Correctness Invariant #6, default-deny on cross-principal replay).
        var digest = EffectKeys.sha256Hex(toolName, canonicalArgs, ctx.userId());

        var hit = journal.lookupCommitted(ctx.runId(), key);
        if (hit.isPresent() && digest.equals(hit.get().requestDigest())) {
            // Replay hit: re-emit the frames the live call emitted (a failed
            // call ends with its tool-error again) and return the recorded
            // outcome without touching the executor or any gate.
            var recorded = recordedOutcome(hit.get().resultPayload());
            if (session != null) {
                session.emit(new AiEvent.ToolStart(toolName, args));
                session.emit(terminalFrame(toolName, recorded));
            }
            return recorded.text();
        }
        if (hit.isPresent()) {
            // Same key, different inputs: a divergence tripwire. Never replay a
            // stale result — fall through to live execution.
            logger.warn("Tool {} effect digest mismatch on replay (key {}); "
                    + "executing live instead of replaying a stale result", toolName, key);
        }

        // First execution: record PENDING before the side effect, commit the
        // terminal outcome after. A crash in between leaves it PENDING, so a
        // resume re-runs it (at-least-once). A RejectedExecutionException from the
        // per-run effect cap propagates and fails the run (Invariant #3).
        journal.appendPending(ctx.runId(), EffectKind.TOOL_CALL, key, digest);
        Outcome result;
        try {
            result = executeWithApprovalLive(toolName, tool, args, session, strategy, policy,
                    withCallSite(injectables, session, key));
        } catch (RuntimeException e) {
            // Helper-level failure (a tool error is encoded as JSON by the live
            // path, not thrown): record FAILED so a resume re-runs rather than
            // replaying a non-result.
            journal.markFailed(ctx.runId(), key, errorMessage(e));
            throw e;
        }
        if (result.unrecorded()) {
            // The call ended with its cancelled turn (or with a failure that is
            // no outcome), not with an outcome: FAILED, so a resume runs it
            // again rather than replaying the cancellation.
            try {
                journal.markFailed(ctx.runId(), key, result.error());
            } catch (RuntimeException e) {
                logger.warn("Tool {} ended without an outcome; its effect could not be marked failed ({})",
                        toolName, e.toString());
            }
            return result.text();
        }
        try {
            journal.commit(ctx.runId(), key, recordedPayload(result));
        } catch (RuntimeException e) {
            // The tool ran and its end frame is out: a bookkeeping failure now
            // loses durability, never the call (as for an approval decision). The
            // effect stays PENDING, so a resume re-runs it, as after a crash here;
            // throwing would make the runtime bridge report a second end for it.
            logger.warn("Tool {} outcome could not be committed to the effect journal ({}); "
                    + "the call stands but a resume will run it again", toolName, e.toString());
        }
        return result.text();
    }

    /**
     * The effect-journal payload of a tool call: the string the model received
     * for a call that produced a result (or a refusal), byte-identical to what
     * was always recorded; for a failed call, an envelope
     * {@code {"atmosphere.toolError":<error>,"result":<string>}} so a replay can
     * end the call with the same {@code tool-error} frame and return the same
     * string.
     */
    static String recordedPayload(Outcome outcome) {
        if (!outcome.failed()) {
            return outcome.text();
        }
        var envelope = new java.util.LinkedHashMap<String, Object>();
        envelope.put(RECORDED_ERROR_KEY, outcome.error());
        envelope.put("result", outcome.text());
        return RESPONSE_JSON.writeValueAsString(envelope);
    }

    /**
     * Read back what {@link #recordedPayload} recorded. A payload that is not
     * the failure envelope (any result, and every call recorded before the
     * envelope existed) is a result.
     */
    static Outcome recordedOutcome(String payload) {
        if (payload != null && payload.startsWith("{\"" + RECORDED_ERROR_KEY + "\":")) {
            try {
                var node = RESPONSE_JSON.readTree(payload);
                var error = node.get(RECORDED_ERROR_KEY);
                var text = node.get("result");
                if (node.size() == 2 && error != null && error.isString()
                        && text != null && text.isString()) {
                    return Outcome.failure(text.stringValue(), error.stringValue());
                }
            } catch (RuntimeException e) {
                logger.debug("Recorded tool payload is not a failure envelope ({}); replaying it as a result",
                        e.toString());
            }
        }
        return Outcome.result(payload);
    }

    /** The frame that ends a tool call: its result, or its error. */
    private static AiEvent terminalFrame(String toolName, Outcome outcome) {
        return outcome.failed()
                ? new AiEvent.ToolError(toolName, outcome.error())
                : new AiEvent.ToolResult(toolName, outcome.text());
    }

    /**
     * The tool scope with this call's {@link ToolCallSite} (the session the
     * call writes to, and its durable effect key) under
     * {@code ToolCallSite.class}, replacing any site the scope carried (a tool
     * that dispatches another tool with the scope it received hands on its own
     * call's site, which is not the nested call's). The scope's other entries,
     * its {@code StreamingSession} included, are left as the caller passed them.
     */
    private static Map<Class<?>, Object> withCallSite(Map<Class<?>, Object> injectables,
                                                      StreamingSession session, String effectKey) {
        var scope = injectables != null ? injectables : Map.<Class<?>, Object>of();
        if (session == null && effectKey == null && !scope.containsKey(ToolCallSite.class)) {
            return scope;
        }
        var withSite = new java.util.LinkedHashMap<Class<?>, Object>(scope);
        withSite.put(ToolCallSite.class, new ToolCallSite(session, effectKey));
        return java.util.Collections.unmodifiableMap(withSite);
    }

    /**
     * Report a tool call that is answered without being dispatched because it
     * cannot run (its turn was cancelled, its arguments are invalid): a
     * {@code tool-start} for the call the model made and the {@code tool-error}
     * that ends it, as for a tool that failed while running.
     */
    private static void emitNotRun(String toolName, Map<String, Object> args,
                                   StreamingSession session, String error) {
        if (session != null) {
            session.emit(new AiEvent.ToolStart(toolName, args));
            session.emit(new AiEvent.ToolError(toolName, error));
        }
    }

    /**
     * The live (non-memoized) tool-execution path: argument validation,
     * governance admission, {@code @Authorize}, the {@code ToolStart} frame, the
     * permission/approval gates, and the terminal frame ({@code ToolResult}
     * or, for a failed call, {@code ToolError}) on every terminal path. Wrapped by
     * {@link #executeWithApproval(String, ToolDefinition, Map, StreamingSession, ApprovalStrategy, ToolApprovalPolicy, Map)}
     * for durable-run memoization; that wrapper is the only caller on the durable
     * path, but every non-durable call also routes here unchanged.
     */
    static Outcome executeWithApprovalLive(String toolName, ToolDefinition tool,
                                          Map<String, Object> args,
                                          StreamingSession session,
                                          ApprovalStrategy strategy,
                                          ToolApprovalPolicy policy,
                                          Map<Class<?>, Object> injectables) {
        var errors = ToolArgumentValidator.validate(tool, args);
        if (!errors.isEmpty()) {
            logger.info("Tool {} argument validation failed: {}", toolName, errors);
            var message = "Invalid arguments: " + String.join("; ", errors);
            emitNotRun(toolName, args, session, message);
            return Outcome.failure(buildValidationErrorJson(toolName, errors), message);
        }
        var effectivePolicy = policy != null ? policy : ToolApprovalPolicy.annotated();
        var scope = injectables != null ? injectables : Map.<Class<?>, Object>of();

        // Governance policy plane admission on the tool-call intent. MS-schema
        // rules that target tool_name (the canonical MS Agent Governance example
        // {field: tool_name, operator: eq, value: delete_database, action: deny})
        // fire here, before the tool executor runs. Covers OWASP Agentic
        // Top-10 #A02 (Tool Misuse). Safe when no policies are installed —
        // PolicyAdmissionGate admits implicitly on empty chains.
        //
        // Two resolution paths, mutually exclusive: the @AiEndpoint path carries
        // an AtmosphereResource and reads policies off the framework behind it;
        // the resource-free AiPipeline paths (channel bridges, A2A, AG-UI,
        // coordinator-local) instead thread the pipeline's effective policy chain
        // through the injectables as a GovernancePolicyChain. Before this, the
        // resource-free paths skipped tool-call admission entirely — a Mode
        // Parity (#7) and Security (#6) gap.
        var resource = (org.atmosphere.cpr.AtmosphereResource) scope.get(
                org.atmosphere.cpr.AtmosphereResource.class);
        org.atmosphere.ai.governance.PolicyAdmissionGate.Result gateResult = null;
        if (resource != null) {
            gateResult = org.atmosphere.ai.governance.PolicyAdmissionGate
                    .admitToolCall(resource, toolName, args);
        } else if (scope.get(org.atmosphere.ai.governance.GovernancePolicyChain.class)
                instanceof org.atmosphere.ai.governance.GovernancePolicyChain chain) {
            gateResult = org.atmosphere.ai.governance.PolicyAdmissionGate
                    .admitToolCall(chain.policies(), toolName, args);
        }
        if (gateResult instanceof org.atmosphere.ai.governance.PolicyAdmissionGate.Result.Denied denied) {
            logger.info("Tool {} denied by governance policy {}: {}",
                    toolName, denied.policyName(), denied.reason());
            return Outcome.result(buildGovernanceDenyJson(toolName,
                    denied.policyName(), denied.reason()));
        }

        // Tool-level @Authorize check (Correctness Invariant #6: default-deny
        // when caller's roles/permissions cannot satisfy the requirement).
        // Runs AFTER governance admission and BEFORE the ToolStart frame so a
        // denied call never shows up in the UI as started-but-never-finished
        // and never reaches the approval registry where a disconnect would
        // have to release it.
        // The tool's own requirement; one attached by name
        // (ToolAuthorizationRegistry) applies to a tool that carries none.
        var authorization = tool != null && !tool.authorization().isEmpty()
                ? tool.authorization() : ToolAuthorizationRegistry.get(toolName);
        if (!authorization.isEmpty()) {
            // A caller with a connection is read from its request; one without
            // (an MCP tools/call) brings what its own request carried.
            var carried = resource == null && scope.get(CallerAuthorities.class)
                    instanceof CallerAuthorities authorities ? authorities : null;
            var callerRoles = carried != null ? carried.roles()
                    : extractCallerSet(resource, "ai.userRoles");
            var callerPermissions = carried != null ? carried.permissions()
                    : extractCallerSet(resource, "ai.userPermissions");
            if (!authorization.isAuthorized(callerRoles, callerPermissions)) {
                logger.info("Tool {} denied by @Authorize: required roles={}, "
                                + "required permissions={}, caller roles={}, caller permissions={}",
                        toolName, authorization.requiredRoles(), authorization.requiredPermissions(),
                        callerRoles, callerPermissions);
                return finishAndEmit(toolName, session, scope,
                        "{\"status\":\"cancelled\",\"message\":\"Tool execution denied: insufficient authorization\"}");
            }
        }

        // Emit a single ToolStart frame at the shared execution seam so all
        // runtime bridges (LC4j, Spring AI, ADK, SK) surface tool activity to
        // the client uniformly. OpenAiCompatibleClient used to emit its own
        // ToolStart before delegating here — that duplicate was removed in
        // favor of this centralized frame (Correctness Invariant #7, Mode
        // Parity). The terminal frame (ToolResult, or ToolError for a failed
        // call) is emitted by {@link #finishAndEmit} on every terminal path. Emitted only after governance admission so denied
        // tool calls do not show up as started-but-never-finished in the UI.
        if (session != null) {
            session.emit(new AiEvent.ToolStart(toolName, args));
        }

        // Outer gate: the session's PermissionMode (from AgentIdentity, if
        // present in the injectables map) is the per-user authorization
        // override. The mode shadows per-tool @RequiresApproval — an explicit
        // DENY_ALL overrides any tool-local permissive setting per Correctness
        // Invariant #6 (default deny). When no identity is wired (tests,
        // ad-hoc pipelines), the behaviour is unchanged from the per-tool
        // gate below.
        var permissionMode = resolveMode(scope);
        boolean forceApproval = false;
        boolean acceptEdits = false;
        switch (permissionMode) {
            case DENY_ALL -> {
                logger.info("Tool {} blocked by AgentIdentity PermissionMode.DENY_ALL", toolName);
                return finishAndEmit(toolName, session, scope,
                        "{\"status\":\"cancelled\",\"message\":\"Tool execution denied by PermissionMode.DENY_ALL\"}");
            }
            case BYPASS -> {
                // Auto-approve every tool. Explicit opt-in only.
                return finishAndEmit(toolName, session, scope,
                        execute(toolName, tool.executor(), args, scope, tool.executionTimeout()));
            }
            case PLAN -> {
                // Force approval on every tool regardless of tool-local
                // @RequiresApproval — the mode IS the approval gate.
                forceApproval = true;
            }
            case ACCEPT_EDITS -> {
                // Auto-approve edit-shaped tools (kind == EDIT); every other
                // tool falls through to the per-tool @RequiresApproval gate,
                // identical to DEFAULT. The bypass is applied at the approval
                // gate below so it still honours an explicit ToolPermissionPolicy
                // DENY/CONFIRM and a DenyAll policy — ACCEPT_EDITS relaxes a
                // tool's own approval prompt, never an operator-configured deny.
                acceptEdits = true;
            }
            case DEFAULT -> {
                // Fall through to per-tool @RequiresApproval.
            }
        }

        // Config-driven per-tool permission gate. ToolPermissionPolicy.global()
        // resolves to ALLOW_ALL by default so existing deployments are
        // unaffected; opt-in via atmosphere.tools.permissions.<tool>=deny|confirm
        // once the application installs PropertiesToolPermissionPolicy
        // (or a ServiceLoader-registered ToolPermissionPolicy) lets operators
        // restrict trusted-by-default tools without re-annotating @AiTool
        // methods. DENY emits a JFR ToolInvocationEvent with outcome=DENIED so
        // observers can distinguish refusals from failed executions.
        var permissionDecision = org.atmosphere.ai.tool.ToolPermissionPolicy.global()
                .decide(toolName, args);
        switch (permissionDecision) {
            case DENY -> {
                logger.info("Tool {} denied by ToolPermissionPolicy", toolName);
                emitDeniedJfrEvent(toolName);
                return finishAndEmit(toolName, session, scope,
                        "{\"status\":\"cancelled\",\"message\":\"Tool execution denied by ToolPermissionPolicy\"}");
            }
            case CONFIRM -> forceApproval = true;
            case ALLOW -> {
                // No-op; per-tool @RequiresApproval / effectivePolicy still apply.
            }
        }

        // ACCEPT_EDITS auto-approves edit-shaped tools: it relaxes the tool's
        // own @RequiresApproval prompt, but never a DenyAll policy (which still
        // denies below) nor an explicit forceApproval from PLAN mode or a
        // CONFIRM policy decision.
        boolean acceptEditAutoApprove = acceptEdits
                && tool.kind() == ToolKind.EDIT
                && !(effectivePolicy instanceof ToolApprovalPolicy.DenyAll);

        // Fast-path: nothing requires approval (or it is auto-approved by
        // ACCEPT_EDITS) — execute directly.
        if (!forceApproval && (acceptEditAutoApprove || !effectivePolicy.requiresApproval(tool))) {
            if (acceptEditAutoApprove && effectivePolicy.requiresApproval(tool)) {
                logger.info("Tool {} auto-approved under PermissionMode.ACCEPT_EDITS (kind=EDIT)", toolName);
            }
            return finishAndEmit(toolName, session, scope,
                    execute(toolName, tool.executor(), args, scope, tool.executionTimeout()));
        }
        // DenyAll is evaluated BEFORE the strategy-null fall-through so that
        // a null strategy cannot bypass a deny-by-policy decision. Previously
        // {@code !requiresApproval || strategy == null} short-circuited here
        // and let DenyAll-flagged tools execute unguarded whenever no
        // ApprovalStrategy was wired — a Security Invariant #6 (default deny)
        // violation.
        if (effectivePolicy instanceof ToolApprovalPolicy.DenyAll) {
            logger.info("Tool {} blocked by DenyAll policy", toolName);
            return finishAndEmit(toolName, session, scope,
                    "{\"status\":\"cancelled\",\"message\":\"Tool execution denied by policy\"}");
        }
        // Fail-closed when a tool needs approval but no strategy is available.
        // The prior behaviour was fail-open (execute unguarded), which let
        // {@code @RequiresApproval} tools run on any code path that forgot to
        // wire an ApprovalStrategy (channel bridge, @Coordinator, ad-hoc
        // helper invocations). Fail-closed surfaces the misconfiguration at
        // the point of use and protects the gate even when the plumbing is
        // incomplete.
        if (strategy == null) {
            logger.warn("Tool {} requires approval but no ApprovalStrategy is wired — "
                    + "failing closed. Wire an ApprovalStrategy on the pipeline/session "
                    + "to honor @RequiresApproval tools.", toolName);
            return finishAndEmit(toolName, session, scope,
                    "{\"status\":\"cancelled\",\"message\":\"Tool requires approval but no "
                    + "ApprovalStrategy is configured on this execution path\"}");
        }

        var approvalId = ApprovalRegistry.generateId();
        var deadline = approvalExpiry(tool, session);
        var resolution = resolveApprovalDurably(approvalId, toolName, tool, args, session, strategy, deadline);
        if (resolution.outcome() == ApprovalStrategy.ApprovalOutcome.TIMED_OUT && deadline.boundByTurn()) {
            // The approval waited until the turn's own limit: say so, and end
            // the turn with it rather than with a generic prompt timeout.
            var message = "Approval for tool '" + toolName + "' was not given before the turn's time limit;"
                    + " the turn ended.";
            logger.info("Tool {} approval {} ran out with its turn", toolName, approvalId);
            var result = finishAndEmit(toolName, session, scope,
                    "{\"status\":\"timeout\",\"message\":\"" + message + "\"}");
            session.error(new org.atmosphere.ai.ApprovalTimedOutException(message, approvalId, toolName));
            return result;
        }
        return finishAndEmit(toolName, session, scope, switch (resolution.outcome()) {
            case APPROVED -> {
                if (resolution.hasResponsePayload()) {
                    // Reviewer answered on the tool's behalf — do NOT run the
                    // tool; hand their structured / free-form value back to the
                    // model as the tool result.
                    logger.info("Tool {} approved with a reviewer-supplied response (tool not run)",
                            toolName);
                    yield Outcome.result(formatResponsePayload(resolution.responsePayload()));
                }
                // Approve-with-edited-args: the reviewer's arguments replace the
                // model's proposal when supplied.
                var effectiveArgs = resolution.hasModifiedArguments()
                        ? resolution.modifiedArguments() : args;
                logger.info("Tool {} approved, executing{}", toolName,
                        resolution.hasModifiedArguments() ? " with reviewer-edited arguments" : "");
                yield execute(toolName, tool.executor(), effectiveArgs, scope, tool.executionTimeout());
            }
            case DENIED -> {
                logger.info("Tool {} denied by user", toolName);
                yield Outcome.result("{\"status\":\"cancelled\",\"message\":\"Action cancelled by user\"}");
            }
            case TIMED_OUT -> {
                logger.info("Tool {} approval timed out", toolName);
                yield Outcome.result("{\"status\":\"timeout\",\"message\":\"Approval timed out\"}");
            }
        });
    }

    /**
     * Format a reviewer-supplied response payload as a tool result string. A
     * plain {@link String} is returned verbatim (free-form answer); anything
     * else is serialized to JSON (structured answer), matching the
     * {@code ToolExecutor} "result serialized to JSON" contract.
     */
    private static String formatResponsePayload(Object payload) {
        if (payload == null) {
            return "null";
        }
        if (payload instanceof String s) {
            return s;
        }
        try {
            return RESPONSE_JSON.writeValueAsString(payload);
        } catch (RuntimeException e) {
            return payload.toString();
        }
    }

    /**
     * Durable JSON payload of one approval decision, committed to the
     * {@link EffectJournal} under {@link EffectKind#APPROVAL}. Package-private
     * so Jackson (and the regression test) can reach it.
     */
    record ApprovalEffectPayload(String outcome, Map<String, Object> modifiedArguments,
                                 Object responsePayload) {
    }

    /**
     * Await the HITL approval decision, durably when a {@link DurableRunContext}
     * is installed for the session's run. Before this seam existed, pending
     * approvals lived only in a per-instance in-memory registry: a node crash
     * after a human approved — but before the tool result committed — forced
     * the resumed run to re-prompt with a fresh approval id, and the original
     * decision was lost (the Tier-1 HITL durability P1).
     *
     * <p>With durable runs on, the decision is recorded as an
     * {@link EffectKind#APPROVAL} effect keyed by
     * {@link EffectKeys#approval} (its own occurrence cursor, its own
     * namespace — never colliding with the enclosing TOOL_CALL effect):</p>
     * <ul>
     *   <li><b>Replay hit</b> (digest match, Inv #6: the digest folds the run
     *       principal so another user's re-drive can never inherit a recorded
     *       decision): the recorded APPROVED / DENIED decision is returned
     *       without re-prompting the reviewer.</li>
     *   <li><b>Miss</b>: {@code appendPending} (idempotent — a crash while
     *       parked re-appends safely) → live await → the decision is committed
     *       <em>before</em> the tool executes, so the approval commit always
     *       precedes the enclosing TOOL_CALL commit (Inv #2) and a crash
     *       mid-tool re-drives without re-prompting.</li>
     *   <li><b>Timeout</b> is <em>not</em> committed as a decision — the
     *       effect is marked FAILED so a resumed run re-prompts: an expiry is
     *       the absence of a human decision, not a decision to replay.</li>
     * </ul>
     *
     * <p>With durable runs off (no scope or the NOOP journal), this is the
     * byte-identical live path. Journal bookkeeping failures degrade to the
     * live decision with a WARN — losing durability, never the decision.</p>
     */
    private static ApprovalResolution resolveApprovalDurably(String approvalId, String toolName,
                                                             ToolDefinition tool,
                                                             Map<String, Object> args,
                                                             StreamingSession session,
                                                             ApprovalStrategy strategy,
                                                             ApprovalDeadline deadline) {
        var ctx = DurableRunContext.of(session);
        if (ctx == null || ctx.journal() == EffectJournal.NOOP) {
            return awaitLiveApproval(approvalId, toolName, tool, args, session, strategy, deadline);
        }
        var journal = ctx.journal();
        var canonicalArgs = EffectKeys.canonicalJson(args);
        var occurrence = ctx.nextApprovalOccurrence(toolName, canonicalArgs);
        var key = EffectKeys.approval(ctx.runId(), toolName, args, occurrence);
        var digest = EffectKeys.sha256Hex("approval", toolName, canonicalArgs, ctx.userId());

        var hit = journal.lookupCommitted(ctx.runId(), key);
        if (hit.isPresent() && digest.equals(hit.get().requestDigest())) {
            var replayed = parseApprovalPayload(hit.get().resultPayload());
            if (replayed != null) {
                logger.info("Tool {} approval decision replayed from the effect journal "
                        + "(outcome={}) — reviewer not re-prompted", toolName, replayed.outcome());
                return replayed;
            }
            // Unparseable recorded decision: never guess — fall through to a
            // live prompt (at-least-once prompting is safe; a wrong replayed
            // decision is not).
            logger.warn("Tool {} recorded approval decision was unreadable — re-prompting live",
                    toolName);
        }
        try {
            journal.appendPending(ctx.runId(), EffectKind.APPROVAL, key, digest);
        } catch (RuntimeException e) {
            // Per-run effect cap or journal fault: degrade to a live,
            // non-durable decision rather than blocking the gate (the cap
            // failing the run happens at the TOOL_CALL seam, not here).
            logger.warn("Tool {} approval effect could not be recorded ({}); "
                    + "the decision will not survive a crash", toolName, e.toString());
            return awaitLiveApproval(approvalId, toolName, tool, args, session, strategy, deadline);
        }
        // Arm the wall-clock backstop BEFORE parking: if the process dies
        // while awaiting, the durable timer marks the stale PENDING effect
        // FAILED at its deadline (registre#26 — expiry no longer happens
        // only "when someone happens to look"). markFailed never demotes a
        // COMMITTED decision, so the timer-vs-decision race is safe.
        var expiry = ctx.approvalExpiry();
        if (expiry != null) {
            var timeout = tool.approvalTimeout() > 0 ? tool.approvalTimeout() : 300;
            try {
                expiry.arm(ctx.runId(), key, toolName, Instant.now().plusSeconds(timeout));
            } catch (RuntimeException e) {
                logger.warn("Tool {} approval expiry backstop could not be armed ({}); "
                        + "a crash while parked will leave the effect PENDING until resume",
                        toolName, e.toString());
            }
        }
        var resolution = awaitLiveApproval(approvalId, toolName, tool, args, session, strategy, deadline);
        try {
            if (resolution.outcome() == ApprovalStrategy.ApprovalOutcome.TIMED_OUT) {
                journal.markFailed(ctx.runId(), key, "approval timed out before a decision");
            } else {
                journal.commit(ctx.runId(), key, RESPONSE_JSON.writeValueAsString(
                        new ApprovalEffectPayload(resolution.outcome().name(),
                                resolution.modifiedArguments(), resolution.responsePayload())));
            }
        } catch (RuntimeException e) {
            logger.warn("Tool {} approval decision could not be committed to the effect "
                    + "journal ({}); the decision stands but will not survive a crash",
                    toolName, e.toString());
        }
        if (expiry != null) {
            try {
                expiry.cancel(ctx.runId(), key);
            } catch (RuntimeException e) {
                logger.debug("Tool {} approval expiry backstop cancel failed ({}); the fired "
                        + "timer is harmless — the decision is already terminal",
                        toolName, e.toString());
            }
        }
        return resolution;
    }

    /**
     * How long before its turn's deadline an approval gives up, so the turn
     * ends with the approval's own message rather than the turn's timeout.
     */
    static final java.time.Duration APPROVAL_TURN_MARGIN = java.time.Duration.ofSeconds(2);

    /**
     * When an approval expires, and whether its turn's deadline (rather than
     * the tool's own approval timeout) set that instant: an approval bound by
     * its turn that times out has run out with the turn. Decided once, when
     * the approval is asked for, so a wait that wakes a moment early (whole
     * milliseconds, another clock) cannot read as an ordinary timeout.
     */
    record ApprovalDeadline(Instant at, boolean boundByTurn) { }

    /**
     * When an approval asked for now expires: the tool's own approval timeout,
     * bounded by its turn's deadline (less {@link #APPROVAL_TURN_MARGIN}).
     */
    static ApprovalDeadline approvalExpiry(ToolDefinition tool, StreamingSession session) {
        var timeout = tool.approvalTimeout() > 0 ? tool.approvalTimeout() : 300;
        var expiry = Instant.now().plusSeconds(timeout);
        if (session != null) {
            var bound = session.turnDeadline().map(deadline -> deadline.minus(APPROVAL_TURN_MARGIN));
            if (bound.isPresent() && bound.get().isBefore(expiry)) {
                return new ApprovalDeadline(bound.get(), true);
            }
        }
        return new ApprovalDeadline(expiry, false);
    }

    /** The pre-durability live await, unchanged: park until approved / denied / expired. */
    private static ApprovalResolution awaitLiveApproval(String approvalId, String toolName, ToolDefinition tool,
                                                        Map<String, Object> args,
                                                        StreamingSession session,
                                                        ApprovalStrategy strategy,
                                                        ApprovalDeadline deadline) {
        var approval = new PendingApproval(
                approvalId,
                toolName,
                args,
                tool.approvalMessage(),
                session.sessionId(),
                deadline.at()
        );
        return strategy.awaitApprovalDetailed(approval, session);
    }

    /** Parse a recorded {@link ApprovalEffectPayload}; null when unreadable. */
    private static ApprovalResolution parseApprovalPayload(String payload) {
        if (payload == null || payload.isBlank()) {
            return null;
        }
        try {
            var recorded = RESPONSE_JSON.readValue(payload, ApprovalEffectPayload.class);
            var outcome = ApprovalStrategy.ApprovalOutcome.valueOf(recorded.outcome());
            return new ApprovalResolution(outcome, recorded.modifiedArguments(),
                    recorded.responsePayload());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@link #finishAndEmit(String, StreamingSession, Map, Outcome)} for a refusal's answer. */
    private static Outcome finishAndEmit(String toolName, StreamingSession session,
                                         Map<Class<?>, Object> scope, String result) {
        return finishAndEmit(toolName, session, scope, Outcome.result(result));
    }

    /**
     * Emit the frame that ends the tool call and return what the model
     * receives. Large results are first disk-offloaded (see
     * {@link #maybeOffload}).
     *
     * <p>A call that produced a result — or a refusal's
     * {@code {"status":…,"message":…}} answer — ends with an
     * {@link AiEvent.ToolResult} carrying the SAME value that is returned to
     * the model (the preview when offloaded), so the console shows exactly what
     * the model saw: the emit and the return never diverge. A call that failed
     * (see {@link Outcome}) ends with an {@link AiEvent.ToolError} carrying the
     * failure's message instead; the model still receives the same JSON error
     * string it always did, so only the frame's kind tells a client the tool
     * did not run to a result. Exactly one terminal frame is emitted either way.</p>
     */
    private static Outcome finishAndEmit(String toolName, StreamingSession session,
                                         Map<Class<?>, Object> scope, Outcome outcome) {
        // Screen the tool output for indirect prompt injection BEFORE offload so
        // the screened value is what both reaches disk and re-enters the model
        // (the emit==return invariant). Opt-in and off by default — see
        // ToolOutputSafetyScreen for the posture rationale.
        var screened = ToolOutputSafetyScreen.screen(toolName, outcome.text());
        var effective = new Outcome(maybeOffload(toolName, screened, scope), outcome.error(), outcome.unrecorded(),
                outcome.timedOut());
        if (session != null) {
            session.emit(terminalFrame(toolName, effective));
        }
        return effective;
    }

    /**
     * Disk-offload a large tool result (deepagents-style context management):
     * when the result exceeds the configured threshold AND an
     * {@link org.atmosphere.ai.fs.AgentFileSystem} is bound to the tool scope,
     * write the FULL result to a stable
     * {@code tool-output/{toolName}-{shortId}.txt} path in the agent workspace
     * and return a truncated preview that points the model at the saved file
     * (it can {@code read_file} the full output on demand). This keeps a
     * multi-kilobyte tool result out of the model's context window without
     * ever losing data.
     *
     * <p>Never throws and never loses data: a disabled threshold
     * ({@code <= 0}), a below-threshold result, no filesystem in scope, or a
     * rejected write (e.g. the workspace {@code AgentFileSystem.Limits} bounds
     * — Correctness Invariant #3) all return the original result unchanged.
     * The write failure is logged at debug, never surfaced to the model.</p>
     */
    private static String maybeOffload(String toolName, String result,
                                       Map<Class<?>, Object> scope) {
        if (result == null) {
            return null;
        }
        var threshold = resolveOffloadThreshold();
        if (threshold <= 0 || result.length() <= threshold) {
            return result;
        }
        var fs = org.atmosphere.ai.fs.FileSystemTools
                .resolveFileSystem(scope != null ? scope : Map.<Class<?>, Object>of())
                .orElse(null);
        if (fs == null) {
            logger.trace("Tool {} produced a {}-char result but no AgentFileSystem is in "
                    + "scope — returning it inline (no offload)", toolName, result.length());
            return result;
        }
        var path = offloadPath(toolName);
        try {
            fs.write(path, result);
        } catch (RuntimeException e) {
            // A bounds rejection (Invariant #3) or any other write failure must
            // never lose the result and never throw out of the offload path —
            // fall back to returning the full result inline.
            logger.debug("Tool {} output offload to {} failed ({}); returning the result inline",
                    toolName, path, e.toString());
            return result;
        }
        var previewLength = Math.min(OFFLOAD_PREVIEW_CHARS, result.length());
        var truncated = result.length() - previewLength;
        var preview = result.substring(0, previewLength)
                + "\n\n[... " + truncated + " chars truncated. Full output saved to "
                + path + " — use " + org.atmosphere.ai.fs.FileSystemTools.READ_FILE
                + " to read it.]";
        logger.debug("Tool {} output ({} chars) offloaded to {}; returning a {}-char preview",
                toolName, result.length(), path, preview.length());
        return preview;
    }

    /**
     * Build the workspace path a large tool output is offloaded to. The tool
     * name is sanitized to a single safe file-name segment (Correctness
     * Invariant #4, Boundary Safety) and disambiguated with a short random id
     * so repeated large results from the same tool never collide.
     */
    private static String offloadPath(String toolName) {
        var base = (toolName == null || toolName.isBlank()) ? "tool"
                : UNSAFE_OFFLOAD_NAME_CHARS.matcher(toolName).replaceAll("_");
        var shortId = java.util.UUID.randomUUID().toString().substring(0, 8);
        return "tool-output/" + base + "-" + shortId + ".txt";
    }

    /**
     * Resolve the tool-output offload threshold from the
     * {@code org.atmosphere.ai.toolOutputOffloadThreshold} system property,
     * falling back to the {@code LLM_TOOL_OUTPUT_OFFLOAD_THRESHOLD} environment
     * variable, then to {@link #DEFAULT_TOOL_OUTPUT_OFFLOAD_THRESHOLD}. The
     * sysprop wins over the env var, mirroring {@code AiConfig}'s dual
     * resolution. Parsing is lenient — a malformed value falls back to the
     * default rather than throwing (Correctness Invariant #4). A resolved value
     * {@code <= 0} disables offload.
     */
    private static int resolveOffloadThreshold() {
        var raw = System.getProperty(TOOL_OUTPUT_OFFLOAD_THRESHOLD_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(TOOL_OUTPUT_OFFLOAD_THRESHOLD_ENV);
        }
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TOOL_OUTPUT_OFFLOAD_THRESHOLD;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            logger.warn("Ignoring malformed tool-output offload threshold '{}' (expected an integer)",
                    raw);
            return DEFAULT_TOOL_OUTPUT_OFFLOAD_THRESHOLD;
        }
    }

    /**
     * Build a tool map from a list of definitions for quick lookup by name.
     *
     * @param tools the tool definitions
     * @return a map keyed by tool name
     */
    public static Map<String, ToolDefinition> toToolMap(List<ToolDefinition> tools) {
        var map = new HashMap<String, ToolDefinition>();
        for (var tool : tools) {
            map.put(tool.name(), tool);
        }
        return map;
    }

    /**
     * Pull the caller's {@link org.atmosphere.ai.identity.PermissionMode} from
     * the injectable scope, falling back to {@code DEFAULT} when no identity
     * is wired. Resolution order: (1) explicit {@code PermissionMode} entry,
     * (2) derived from an {@code AgentIdentity} plus a {@code userId} on an
     * {@link org.atmosphere.cpr.AtmosphereResource} request attribute,
     * (3) {@code DEFAULT}.
     */
    private static org.atmosphere.ai.identity.PermissionMode resolveMode(
            Map<Class<?>, Object> scope) {
        if (scope.isEmpty()) {
            return org.atmosphere.ai.identity.PermissionMode.DEFAULT;
        }
        if (scope.get(org.atmosphere.ai.identity.PermissionMode.class)
                instanceof org.atmosphere.ai.identity.PermissionMode explicit) {
            return explicit;
        }
        var identity = (org.atmosphere.ai.identity.AgentIdentity)
                scope.get(org.atmosphere.ai.identity.AgentIdentity.class);
        if (identity == null) {
            return org.atmosphere.ai.identity.PermissionMode.DEFAULT;
        }
        String userId = null;
        if (scope.get(org.atmosphere.cpr.AtmosphereResource.class)
                instanceof org.atmosphere.cpr.AtmosphereResource resource
                && resource.getRequest() != null
                && resource.getRequest().getAttribute("ai.userId") != null) {
            var attr = resource.getRequest().getAttribute("ai.userId").toString();
            if (!attr.isBlank()) {
                userId = attr;
            }
        }
        // No userId on the request → there's nothing to authorize against.
        // Fall back to DEFAULT rather than forcing AgentIdentity to accept a
        // blank userId (most implementations validate).
        if (userId == null) {
            return org.atmosphere.ai.identity.PermissionMode.DEFAULT;
        }
        var mode = identity.permissionMode(userId);
        return mode != null ? mode : org.atmosphere.ai.identity.PermissionMode.DEFAULT;
    }

    /**
     * Serialize validator errors as a structured JSON object the LLM can parse
     * and use to retry with corrected arguments. Keeping the shape uniform
     * across every runtime bridge closes Correctness Invariant #4 (Boundary
     * Safety) — no framework-specific error shapes leak to the model.
     */
    private static String buildValidationErrorJson(String toolName, List<String> errors) {
        var details = new StringBuilder();
        for (int i = 0; i < errors.size(); i++) {
            if (i > 0) {
                details.append(',');
            }
            details.append('"').append(ToolBridgeUtils.escapeJson(errors.get(i))).append('"');
        }
        return "{\"error\":\"invalid_arguments\",\"tool\":\""
                + ToolBridgeUtils.escapeJson(toolName)
                + "\",\"details\":[" + details + "]}";
    }

    /**
     * Extract a set of strings from an {@link org.atmosphere.cpr.AtmosphereResource}
     * request attribute. Used by the {@link org.atmosphere.ai.annotation.Authorize}
     * gate to read {@code ai.userRoles} and {@code ai.userPermissions}.
     *
     * <p>Accepts three concrete shapes: a {@link java.util.Set Set&lt;String&gt;},
     * any other {@link java.util.Collection} of strings, or a comma-separated
     * {@link String}. Anything else (including null) yields an empty set so
     * the authorization check is the single source of decision — every
     * pathological shape becomes an unauthenticated caller, which fails
     * closed against any non-empty {@link ToolAuthorization}.</p>
     *
     * <p>Public so the {@code @AiEndpoint} handler reads a human-input
     * answerer's roles ({@code ai.userRoles}) exactly as this gate does.</p>
     */
    @SuppressWarnings("unchecked")
    public static java.util.Set<String> extractCallerSet(
            org.atmosphere.cpr.AtmosphereResource resource, String attributeName) {
        if (resource == null || resource.getRequest() == null) {
            return java.util.Set.of();
        }
        var raw = resource.getRequest().getAttribute(attributeName);
        if (raw == null) {
            return java.util.Set.of();
        }
        if (raw instanceof java.util.Set<?> set) {
            return set.stream()
                    .filter(java.util.Objects::nonNull)
                    .map(Object::toString)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
        if (raw instanceof java.util.Collection<?> collection) {
            return collection.stream()
                    .filter(java.util.Objects::nonNull)
                    .map(Object::toString)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
        if (raw instanceof String csv) {
            if (csv.isBlank()) {
                return java.util.Set.of();
            }
            return java.util.Arrays.stream(csv.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
        return java.util.Set.of();
    }

    /**
     * Build the cancellation payload returned when a governance policy denies
     * a tool call. Every interpolated field passes through
     * {@link ToolBridgeUtils#escapeJson} so backslashes, newlines, tabs, and
     * embedded quotes in tool / policy names or reasons cannot produce
     * malformed JSON for the downstream parser. Package-private so the
     * regression test can pin the wire format directly.
     */
    static String buildGovernanceDenyJson(String toolName, String policyName, String reason) {
        String message = "Tool " + (toolName == null ? "" : toolName)
                + " denied by policy '" + (policyName == null ? "" : policyName)
                + "': " + (reason == null ? "" : reason);
        return "{\"status\":\"cancelled\",\"message\":\""
                + ToolBridgeUtils.escapeJson(message) + "\"}";
    }

    private static void emitDeniedJfrEvent(String toolName) {
        var event = new org.atmosphere.ai.jfr.ToolInvocationEvent();
        if (!event.shouldCommit()) {
            return;
        }
        event.tool = toolName != null ? toolName : "unknown";
        event.model = "unknown";
        event.outcome = org.atmosphere.ai.jfr.ToolInvocationEvent.OUTCOME_DENIED;
        event.durationNanos = 0L;
        event.commit();
    }
}
