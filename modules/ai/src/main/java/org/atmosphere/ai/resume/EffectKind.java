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
package org.atmosphere.ai.resume;

/**
 * The kind of side effect recorded in an {@link EffectJournal}. Each kind
 * carries a different {@code resultPayload} shape (see {@link EffectRecord})
 * and a different idempotency-key derivation (see {@link EffectKeys}).
 *
 * @since 4.0
 */
public enum EffectKind {

    /**
     * The run's input seed, recorded once at the runtime dispatch boundary so a
     * crash-resume can re-drive the runtime directly without the original HTTP
     * request in memory. Payload is a {@link EffectRecord.RunSeed}.
     */
    RUN_INPUT,

    /**
     * The {@code @Prompt} input of a run, recorded once by the endpoint before
     * its body dispatches, whichever runtime drives it, so a crash-resume can
     * invoke the body again with the same message and conversation memory.
     * Payload is a {@link EffectRecord.PromptSeed}.
     */
    PROMPT_INPUT,

    /**
     * One LLM round in the BuiltIn tool loop — the assistant text, the tool
     * calls it emitted, and the token usage. Payload is a
     * {@link EffectRecord.RecordedRound}. Lets BuiltIn replay a completed round
     * with no provider HTTP call.
     */
    LLM_ROUND,

    /**
     * One tool execution at the cross-runtime {@code executeWithApproval} choke
     * point. Payload is the exact result string the executor returned (already
     * encoding approved/denied/timed-out/governance-deny). Memoized so a replay
     * skips the executor and its approval gates.
     */
    TOOL_CALL,

    /**
     * A human-in-the-loop approval outcome bound to the originating user.
     * Payload is the approval decision string. Replay does not re-prompt.
     */
    APPROVAL,

    /**
     * One call a {@code @Coordinator}'s fleet delegated to an agent during a
     * durable turn: {@code call}, {@code callAsync}, {@code callWithHandle} and
     * each branch of a fan-out. Payload is the agent's successful result.
     * Memoized so a resumed turn takes a committed call's result from the
     * journal instead of calling the agent again.
     */
    AGENT_CALL,

    /**
     * One model turn of a run as its runtime streamed it, recorded at the
     * runtime dispatch of {@code AiStreamingSession} and {@code AiPipeline},
     * whichever runtime drives it: the frames the runtime wrote, before any
     * guardrail or output decorator saw them, and how far the turn moved the
     * run's step cursors. Payload is the {@code ModelTurnFrames} encoding.
     * Memoized so a resumed run replays a committed turn through the same
     * decorators instead of calling the model again.
     */
    MODEL_TURN,

    /**
     * One part of a model turn's exchange, its user message or its assistant
     * answer, written to the conversation memory, keyed by the turn's ordinal
     * ({@link EffectKeys#memoryWrite}). Payload is the part's name. Memoized so
     * a resumed run that drives the turn again, replayed from the journal or
     * live, does not write the part to the memory a second time.
     */
    MEMORY_WRITE,

    /**
     * The answer to a question a {@code @Prompt} body asked a human through its
     * {@code HumanDesk}, keyed by the question's key, the run's principal and
     * the question's occurrence in the run ({@link EffectKeys#humanInput}).
     * Payload is the JSON object
     * {@code {"outcome":"GIVEN"|"DECLINED"|"EXPIRED","answer":<json>,
     * "answeredBy":..,"reason":..,"deadline":..}}. The request digest folds in
     * the question's key, its answer type and the run's principal; with the
     * principal in the key too, another principal's drive neither replays the
     * step nor records its own answer in it. Replay returns the recorded answer
     * without asking again: no {@code human-input-required} event, nothing
     * pending. A question withdrawn (its turn cancelled) is marked failed and
     * asked again on resume.
     */
    HUMAN_INPUT,

    /**
     * One attempt at one step of a plan a {@code @Coordinator}'s fleet ran
     * ({@code AgentFleet.execute}), keyed by the step's label path, its
     * occurrence in the run and the attempt: the first attempt keys on the
     * step alone, and a step an earlier drive settled failed is tried again
     * under a fresh key. Appended pending only after the attempt's
     * {@code StepEntered} is in the coordination journal, so a pending marker
     * means its {@code StepEntered} was journaled (a crash between the two
     * leaves no marker, and the next drive enters the step again); committed
     * once its {@code StepSettled} is (payload: the step's outcome), failed
     * when the step stopped the plan. A marker, not a memo: a run driven
     * again runs the step again (its calls replay as {@link #AGENT_CALL}
     * steps, its question as a {@link #HUMAN_INPUT} step) and journals only
     * the events of the attempt it did not journal already: the
     * {@code StepSettled} of a pending attempt, both events of a new one.
     */
    PLAN_STEP
}
