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

import org.atmosphere.ai.RunCancelledException;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.resume.EffectKeys;
import org.atmosphere.ai.tool.ToolCallSite;
import org.atmosphere.ai.tool.ToolDefinition;
import org.atmosphere.ai.tool.ToolExecutor;
import org.atmosphere.ai.tool.ToolFailedException;
import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.ai.tool.ToolScopes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

/**
 * The built-in {@code ask_human} tool, offered to the model when an
 * {@code @AiEndpoint}, {@code @Agent} or {@code @Coordinator} declares
 * {@code humanInput = true}: the model asks the person a question in its own
 * words and receives the answer as text.
 *
 * <p>The question is asked through the {@link HumanDesk} of the turn that
 * called the tool, so it travels as a {@code human-input-required} frame and is
 * answered over the same wire as a question a {@code @Prompt} body asks
 * ({@code /__approval/<requestId>/respond <answer>} or
 * {@code /__approval/<requestId>/deny [reason]}), by the same people. It
 * waits live, bounded by the question's timeout and the turn's deadline; it
 * never parks the run.</p>
 *
 * <p>What the model receives: the answer as written; {@code The person
 * declined: <reason>}; or {@code No answer before <deadline>}. A question
 * withdrawn because its turn was cancelled ends the call as a cancelled
 * turn's tool call does, with no answer invented; a question the turn had no
 * time left to show ends the call as failed. Under a durable run neither is
 * recorded, so a resume asks again. A call that ended with an answer, a
 * decline or an expiry of a question that was shown is recorded as the run's
 * tool call like any other, and a resume replays it without asking.</p>
 *
 * <p>Each call asks under a question key of its own: the optional {@code key}
 * argument followed by a digest of the call's durable tool-call key (off a
 * durable run, of the question's text). The tool-call key counts the run's
 * identical calls on every drive, replayed or not, so a resumed run that
 * replays one recorded call never hands its answer to another call, even one
 * asking the same question, and a call left waiting asks again under its
 * original request id.</p>
 */
public final class AskHumanTool {

    private static final Logger logger = LoggerFactory.getLogger(AskHumanTool.class);

    /** The tool name surfaced to the model. */
    public static final String TOOL_NAME = "ask_human";

    /** The question key a call asks under when the model names none. */
    public static final String DEFAULT_KEY = TOOL_NAME;

    private static final String DESCRIPTION =
            "Ask the person you are working for a question and wait for their answer. "
            + "Use it when you need a fact, a choice or a confirmation only they can give. "
            + "Returns their answer as text, or says that they declined or did not answer in time.";

    /** The longest key a call may name: the rest of the 64-character question key is its text's digest. */
    private static final Pattern NAMED_KEY = Pattern.compile("[A-Za-z0-9_.-]{1,40}");

    /** What a turn's tool scope carries for the tool: the turn's own desk (see {@link #bindTurn}). */
    private record TurnBinding(HumanDesk desk) {
    }

    private AskHumanTool() {
    }

    /** The {@link ToolDefinition} of {@code ask_human}. */
    public static ToolDefinition definition() {
        return ToolDefinition.builder(TOOL_NAME, DESCRIPTION)
                .parameter("question", "The question to ask, in plain words", "string", true)
                .parameter("key", "A short label for the question (letters, digits, '_', '.', '-')",
                        "string", false)
                .returnType("string")
                // The desk bounds the wait (the question's timeout, the turn's
                // deadline); the generic tool bound would interrupt a person
                // still typing and withdraw the question.
                .executionTimeout(-1)
                .executor(new Executor())
                .build();
    }

    /**
     * Whether {@code tool} is this built-in tool (not a tool of the same name an
     * application registered): a surface with no turn to ask in (an MCP
     * server) leaves it out.
     *
     * @param tool a tool definition
     * @return whether it is the built-in {@code ask_human}
     */
    public static boolean isBuiltIn(ToolDefinition tool) {
        return tool != null && tool.executor() instanceof Executor;
    }

    /** Asks through the turn's desk; with no injectables there is no turn, and it says so. */
    private static final class Executor implements ToolExecutor {
        @Override
        public boolean needsTurn() {
            return true;
        }

        @Override
        public Object execute(Map<String, Object> arguments) {
            return execute(arguments, Map.of());
        }

        @Override
        public Object execute(Map<String, Object> arguments, Map<Class<?>, Object> injectables) {
            return ask(arguments, injectables);
        }
    }

    /**
     * Register {@code ask_human} in {@code registry}, unless a tool of that name
     * is registered already (the existing tool is kept, and a warning names the
     * owner).
     *
     * @param registry the tool registry of an endpoint, agent or coordinator
     * @param owner    who the registry belongs to, for the log
     * @return whether the tool was registered
     */
    public static boolean register(ToolRegistry registry, String owner) {
        Objects.requireNonNull(registry, "registry");
        if (registry.getTool(TOOL_NAME).isPresent()) {
            logger.warn("{} declares humanInput but already has a tool named '{}'; the built-in tool is not "
                    + "registered", owner, TOOL_NAME);
            return false;
        }
        registry.register(definition());
        return true;
    }

    /**
     * {@code injectables} without the application's {@link HumanDesk}: the tool
     * scope of a surface no answer to a question reaches (an OpenAI-compatible
     * or batch surface, a channel), where {@code ask_human} then answers at
     * once that nobody can be asked, rather than showing a question nobody can
     * answer and waiting out its timeout.
     *
     * @param injectables the tool injectables of an endpoint, agent or coordinator (may be {@code null})
     * @return the same entries but the desk; {@code injectables} itself when it holds no desk
     */
    public static Map<Class<?>, Object> withoutDesk(Map<Class<?>, Object> injectables) {
        if (injectables == null || !injectables.containsKey(HumanDesk.class)) {
            return injectables;
        }
        var served = new java.util.LinkedHashMap<>(injectables);
        served.remove(HumanDesk.class);
        return served;
    }

    /**
     * Put the desk of the turn {@code session} runs into {@code toolScope}, the
     * injectables its tool calls receive, when the scope carries the
     * application's {@link HumanDesk}: {@code ask_human} then asks with the
     * turn's cancellation, deadline and principal, whichever session the
     * runtime hands the tool call.
     *
     * @param toolScope the turn's tool injectables, modified in place
     * @param session   the turn's session
     */
    public static void bindTurn(Map<Class<?>, Object> toolScope, StreamingSession session) {
        Objects.requireNonNull(toolScope, "toolScope");
        if (session != null && toolScope.get(HumanDesk.class) instanceof HumanDesk desk) {
            toolScope.put(TurnBinding.class, new TurnBinding(desk.forTurn(session)));
        }
    }

    private static String ask(Map<String, Object> arguments, Map<Class<?>, Object> injectables) {
        var text = arguments != null && arguments.get("question") instanceof String q ? q.strip() : "";
        if (text.isEmpty()) {
            throw new ToolFailedException("ask_human needs a question.");
        }
        var named = arguments.get("key") instanceof String k ? k.strip() : null;
        var scope = injectables != null ? injectables : Map.<Class<?>, Object>of();
        var site = ToolCallSite.of(scope);
        HumanQuestion<String> question;
        try {
            question = HumanQuestion.of(questionKey(named, text, site != null ? site.effectKey() : null),
                    text, String.class);
        } catch (IllegalArgumentException e) {
            throw new ToolFailedException("ask_human cannot ask this question: " + e.getMessage());
        }
        HumanAnswer<String> answer;
        try {
            var desk = desk(scope, site);
            if (desk instanceof DefaultHumanDesk.TurnDesk turn) {
                var asked = turn.askTracked(question);
                if (!asked.recordable() && asked.answer() instanceof HumanAnswer.Expired<String> unshown) {
                    // The turn had no time left to show the question: nobody
                    // was asked, so a durable run does not record the call and
                    // a resume with time left asks.
                    throw ToolFailedException.notRecorded("No answer before " + unshown.deadline()
                            + ": the turn had no time left to ask the person.");
                }
                answer = asked.answer();
            } else {
                answer = desk.ask(question);
            }
        } catch (RejectedExecutionException e) {
            throw new ToolFailedException("Too many questions are waiting for an answer; nothing was asked.");
        }
        return switch (answer) {
            case HumanAnswer.Given<String> given -> given.answer();
            case HumanAnswer.Declined<String> declined -> declined.reason() == null || declined.reason().isBlank()
                    ? "The person declined to answer."
                    : "The person declined: " + declined.reason();
            case HumanAnswer.Expired<String> expired -> "No answer before " + expired.deadline();
            // Nobody is left to answer: the call ends as a cancelled turn's
            // does, and is not recorded as an answer.
            case HumanAnswer.Withdrawn<String> withdrawn -> throw new RunCancelledException(withdrawn.reason());
        };
    }

    /**
     * The key a call asks under: the model's label (or {@link #DEFAULT_KEY})
     * and a digest of the call's durable tool-call key, which counts the run's
     * identical calls the same way on every drive; off a durable run, of the
     * question's text. Two calls of a run never share a recorded answer.
     */
    static String questionKey(String named, String text, String effectKey) {
        var base = named != null && NAMED_KEY.matcher(named).matches() ? named : DEFAULT_KEY;
        var identity = effectKey != null ? EffectKeys.sha256Hex("tool-call", effectKey) : EffectKeys.sha256Hex(text);
        return base + "." + identity.substring(0, 16);
    }

    /**
     * The desk the call asks through: the turn's desk the tool scope carries,
     * emitting on the session the call writes to; else the application's desk
     * bound to that session.
     */
    private static HumanDesk desk(Map<Class<?>, Object> scope, ToolCallSite site) {
        var dispatch = site != null && site.session() != null ? site.session() : ToolScopes.session(scope);
        if (scope.get(TurnBinding.class) instanceof TurnBinding binding) {
            return binding.desk() instanceof DefaultHumanDesk.TurnDesk turn ? turn.via(dispatch) : binding.desk();
        }
        if (scope.get(HumanDesk.class) instanceof HumanDesk desk && dispatch != null) {
            return desk.forTurn(dispatch);
        }
        throw new ToolFailedException("Nobody can be asked here: this surface has no way to answer a question.");
    }
}
