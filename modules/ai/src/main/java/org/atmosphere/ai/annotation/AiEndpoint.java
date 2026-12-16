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
package org.atmosphere.ai.annotation;

import org.atmosphere.ai.AiCapability;
import org.atmosphere.ai.AiInterceptor;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a class as an AI chat endpoint. Eliminates the boilerplate of
 * {@code @ManagedService} + {@code @Ready} + {@code @Disconnect} + {@code @Message}
 * for AI streaming use cases.
 *
 * <p>The annotated class must have exactly one method annotated with {@link Prompt}.
 * That method receives the user's message and a
 * {@link org.atmosphere.ai.StreamingSession} for streaming texts back.</p>
 *
 * <p>Example:</p>
 * <pre>{@code
 * @AiEndpoint(path = "/atmosphere/ai-chat",
 *             systemPrompt = "You are a helpful assistant.")
 * public class MyAiChat {
 *
 *     @Prompt
 *     public void onPrompt(String message, StreamingSession session) {
 *         var settings = AiConfig.get();
 *         var request = ChatCompletionRequest.builder(settings.model())
 *                 .system(systemPrompt)
 *                 .user(message)
 *                 .build();
 *         settings.client().streamChatCompletion(request, session);
 *     }
 * }
 * }</pre>
 *
 * <p>The framework automatically:</p>
 * <ul>
 *   <li>Configures broadcaster cache and inactive timeout</li>
 *   <li>Logs connect/disconnect events</li>
 *   <li>Creates a {@link org.atmosphere.ai.StreamingSession} per message</li>
 *   <li>Invokes the {@code @Prompt} method on a virtual thread</li>
 * </ul>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface AiEndpoint {

    /**
     * The URL path for this AI endpoint.
     */
    String path();

    /**
     * Maximum inactive timeout in milliseconds before the connection is closed.
     * Defaults to 120 seconds.
     */
    long timeout() default 120_000L;

    /**
     * Optional system prompt passed as context. When non-empty, the value is set
     * as a request attribute under the key
     * {@link org.atmosphere.ai.processor.AiEndpointHandler#SYSTEM_PROMPT_ATTRIBUTE}
     * so the {@code @Prompt} method can retrieve it via
     * {@code resource.getRequest().getAttribute(AiEndpointHandler.SYSTEM_PROMPT_ATTRIBUTE)}.
     *
     * <p>If {@link #systemPromptResource()} is also set, the resource file takes precedence.</p>
     */
    String systemPrompt() default "";

    /**
     * Classpath resource path to a file (typically {@code .md}) containing the system prompt.
     * When non-empty, the file is loaded once at startup via
     * {@link org.atmosphere.ai.PromptLoader#load(String)} and takes precedence
     * over {@link #systemPrompt()}.
     *
     * <p>Example: {@code systemPromptResource = "prompts/system-prompt.md"}</p>
     */
    String systemPromptResource() default "";

    /**
     * {@link AiInterceptor} classes to apply to every prompt handled by this endpoint.
     * Interceptors are executed in declaration order for {@code preProcess} (FIFO)
     * and in reverse order for {@code postProcess} (LIFO).
     *
     * <p>Example:</p>
     * <pre>{@code
     * @AiEndpoint(path = "/ai-chat",
     *             interceptors = {RagInterceptor.class, LoggingInterceptor.class})
     * }</pre>
     */
    Class<? extends AiInterceptor>[] interceptors() default {};

    /**
     * Whether to enable automatic conversation memory for this endpoint.
     * When {@code true}, the framework accumulates user/assistant turns per
     * {@link org.atmosphere.cpr.AtmosphereResource} and injects the history
     * into every {@link org.atmosphere.ai.AiRequest} so all adapters get
     * multi-turn context for free.
     *
     * <p>Memory is cleared automatically when the client disconnects.</p>
     */
    boolean conversationMemory() default false;

    /**
     * Maximum number of messages to retain in conversation memory per client.
     * Only relevant when {@link #conversationMemory()} is {@code true}.
     * Defaults to 20 messages (10 turns).
     */
    int maxHistoryMessages() default 20;

    /**
     * Tool provider classes to expose at this endpoint. Each class should
     * contain methods annotated with {@link AiTool}. Tools from these classes
     * are registered globally and made available to the AI model at this endpoint.
     *
     * <p>Default: empty (all globally registered tools are available).</p>
     *
     * <p>Example:</p>
     * <pre>{@code
     * @AiEndpoint(path = "/chat", tools = {WeatherTools.class, CalendarTools.class})
     * }</pre>
     */
    Class<?>[] tools() default {};

    /**
     * Tool provider classes to exclude from this endpoint. Only relevant when
     * {@link #tools()} is empty (i.e., all tools are available by default).
     *
     * <p>Example:</p>
     * <pre>{@code
     * @AiEndpoint(path = "/public-chat", excludeTools = {AdminTools.class})
     * }</pre>
     */
    Class<?>[] excludeTools() default {};

    /**
     * Fallback strategy for model routing. When set to anything other than
     * {@link org.atmosphere.ai.ModelRouter.FallbackStrategy#NONE}, the framework
     * will try alternative AI backends if the primary one fails.
     */
    String fallbackStrategy() default "NONE";

    /**
     * {@link AiGuardrail} classes to apply to this endpoint. Guardrails run
     * before the LLM call (inspecting the request) and after (inspecting
     * the response).
     *
     * <p>Execution order: guardrails → rate limit → RAG → [LLM] → guardrails → metrics</p>
     */
    Class<? extends org.atmosphere.ai.AiGuardrail>[] guardrails() default {};

    /**
     * {@link ContextProvider} classes to use for RAG context augmentation
     * at this endpoint.
     */
    Class<? extends org.atmosphere.ai.ContextProvider>[] contextProviders() default {};

    /**
     * Whether to auto-discover {@link org.atmosphere.ai.ContextProvider} implementations
     * via {@link java.util.ServiceLoader}. When {@code true}, discovered providers are
     * merged with those declared in {@link #contextProviders()}, avoiding duplicates.
     *
     * <p>Defaults to {@code false} so that endpoints without RAG are not accidentally
     * augmented just because {@code atmosphere-rag} is on the classpath.</p>
     */
    boolean autoDiscoverContextProviders() default false;

    /**
     * Override the model name for this specific endpoint. When non-empty,
     * this value is used instead of the global {@code AiConfig.get().model()}.
     *
     * <p>Example: {@code @AiEndpoint(path = "/premium", model = "gpt-4o")}</p>
     */
    String model() default "";

    /**
     * Capabilities that the selected {@link org.atmosphere.ai.AiSupport} backend
     * must satisfy for this endpoint. The framework validates at startup and
     * fails fast with a clear error if the backend cannot provide all required
     * capabilities.
     *
     * <p>Example:</p>
     * <pre>{@code
     * @AiEndpoint(path = "/tools-chat",
     *             requires = {AiCapability.TOOL_CALLING, AiCapability.CONVERSATION_MEMORY})
     * }</pre>
     *
     * <p>Default: empty (no capability requirements enforced).</p>
     */
    AiCapability[] requires() default {};

    /**
     * {@link org.atmosphere.cpr.BroadcastFilter} classes to auto-register on the
     * broadcaster for this endpoint. Filters are instantiated via the framework's
     * {@link org.atmosphere.cpr.AtmosphereFramework#newClassInstance} for DI support.
     *
     * <p>Example:</p>
     * <pre>{@code
     * @AiEndpoint(path = "/chat",
     *             filters = {CostMeteringFilter.class, PiiRedactionFilter.class})
     * }</pre>
     */
    Class<? extends org.atmosphere.cpr.BroadcastFilter>[] filters() default {};

    /**
     * Target Java type for structured output. When set to anything other than
     * {@code Void.class}, the framework instructs the LLM to produce JSON
     * conforming to this type's schema and parses the output into a typed entity.
     *
     * <p>The framework will:</p>
     * <ol>
     *   <li>Append JSON schema instructions to the system prompt via
     *       {@link org.atmosphere.ai.StructuredOutputParser#schemaInstructions}</li>
     *   <li>Emit {@link org.atmosphere.ai.AiEvent.EntityStart} when streaming begins</li>
     *   <li>Emit {@link org.atmosphere.ai.AiEvent.StructuredField} events as fields are parsed</li>
     *   <li>Emit {@link org.atmosphere.ai.AiEvent.EntityComplete} with the fully-parsed entity</li>
     * </ol>
     *
     * <p>Example: {@code @AiEndpoint(path = "/extract", responseAs = MovieReview.class)}</p>
     */
    Class<?> responseAs() default Void.class;

    /**
     * Prompt caching policy for this endpoint. When set to anything other
     * than {@link org.atmosphere.ai.llm.CacheHint.CachePolicy#NONE}, the
     * pipeline seeds every request's {@link org.atmosphere.ai.llm.CacheHint}
     * with this policy before dispatching to the runtime. Runtimes that
     * support provider-side caching (Spring AI / LC4j / Built-in OpenAI
     * path) emit {@code prompt_cache_key}; the pipeline-level response
     * cache also honors the hint regardless of runtime.
     *
     * <p>Example: {@code @AiEndpoint(path = "/chat", promptCache = CachePolicy.CONSERVATIVE)}</p>
     */
    org.atmosphere.ai.llm.CacheHint.CachePolicy promptCache()
            default org.atmosphere.ai.llm.CacheHint.CachePolicy.NONE;

    /**
     * The harness features attached to this endpoint — bare by default.
     * Opt in per endpoint, e.g. {@code harness = {Harness.MEMORY}} for
     * conversation + long-term memory, or {@code harness = {Harness.ALL}}
     * for the full deep-agent primitive set (memory, prompt-cache default
     * seeding, delegation, planning, the file workspace).
     *
     * <p>The app-wide {@code org.atmosphere.ai.harness.enabled} init-param
     * refines this: {@code true} gives every bare endpoint the full harness,
     * and {@code false} is the kill switch that beats every annotation. See
     * {@code HarnessPreset.featuresFor} for the exact precedence.</p>
     */
    org.atmosphere.ai.preset.Harness[] harness() default {};

    /**
     * Per-request retry policy override. When set to anything other than
     * the {@link Retry} default ({@code maxRetries = -1} sentinel), the
     * pipeline threads a fresh {@link org.atmosphere.ai.RetryPolicy} into
     * every request's context, overriding the client-level default. Useful
     * for endpoints that need tighter or looser retry semantics than the
     * global default.
     *
     * <p>Example: {@code @AiEndpoint(path = "/strict", retry = @Retry(maxRetries = 0))}</p>
     */
    Retry retry() default @Retry;

    /**
     * Per-endpoint {@link org.atmosphere.cpr.BroadcasterCache} class. Streaming
     * AI responses cached here are replayed to a reconnecting client whose
     * UUID matches the original session — closing the "mobile drop loses
     * mid-stream output" gap without requiring the application to track
     * partial responses.
     *
     * <p>Defaults to {@link org.atmosphere.cache.DefaultBroadcasterCache}
     * (no-op). Set to {@link org.atmosphere.cache.UUIDBroadcasterCache} to
     * enable per-client replay on reconnect:</p>
     *
     * <pre>{@code
     * @AiEndpoint(path = "/atmosphere/chat",
     *             streamCache = UUIDBroadcasterCache.class)
     * }</pre>
     *
     * <p><b>Global-state caveat.</b> The cache class is set framework-wide
     * via {@code AtmosphereFramework.setBroadcasterCacheClassName} before the
     * endpoint's broadcaster is created (mirroring {@code @ManagedService}
     * semantics). Mixing endpoints that declare different
     * {@code streamCache} values is supported as long as each endpoint is
     * processed before any of its requests land — once a broadcaster has
     * been created with one cache class, that cache instance is bound to
     * the broadcaster.</p>
     *
     * <p>The {@link org.atmosphere.ai.processor.AiEndpointHandler} also
     * registers a {@link org.atmosphere.cache.BroadcasterCacheInspector}
     * that filters cached frames to streaming AI output only — user prompts
     * routed through the broadcaster are never replayed.</p>
     */
    Class<? extends org.atmosphere.cpr.BroadcasterCache> streamCache()
            default org.atmosphere.cache.DefaultBroadcasterCache.class;

    /**
     * Per-endpoint server-side heartbeat frequency, in seconds. When set to
     * a positive value, the framework's
     * {@link org.atmosphere.interceptor.HeartbeatInterceptor} attached to
     * this endpoint is reconfigured to emit a keep-alive padding frame
     * every N seconds, overriding the framework-wide default.
     *
     * <p>Use this for endpoints whose {@code @Prompt} flow can park a
     * virtual thread for a long time — typically when a tool is
     * {@link RequiresApproval}-gated and the human reviewer takes minutes
     * to respond. Without a heartbeat, intermediate proxies (CloudFront,
     * Cloudflare, NGINX) close the streaming connection at their own idle
     * threshold (often 60 s) and the parked approval future never receives
     * the response.</p>
     *
     * <p>Default: {@code 0} (inherit the framework-wide
     * {@code HEARTBEAT_INTERVAL_IN_SECONDS} init param, which defaults to
     * 60 s). Set to a positive value to override per endpoint; set
     * explicitly to {@code -1} to disable heartbeat for this endpoint.</p>
     *
     * <p>Example: {@code @AiEndpoint(path = "/long-tools", heartbeatSeconds = 30)}</p>
     */
    int heartbeatSeconds() default 0;

    /**
     * Number of additional self-healing reprompt attempts for typed
     * (structured-output) endpoints. When the model's response fails schema
     * validation, the runtime is re-invoked with the validation error appended
     * as feedback, up to this many extra attempts, then <strong>fails closed</strong>.
     *
     * <p>Distinct from {@link #retry()} (which is transport-error backoff): this
     * is a <em>semantic</em> reprompt for a well-formed response whose content
     * did not parse. Defaults to {@code 0} (single shot, no reprompt). Ignored on
     * endpoints without a declared response type.</p>
     */
    int structuredOutputRetries() default 0;

    /**
     * Whether a single AI reply fans out to every subscriber on this endpoint's
     * (per-path) broadcaster — the room — instead of only the client that sent
     * the prompt. Use this for shared rooms where one participant's prompt and
     * the assistant's reply should be visible to everyone in the room.
     *
     * <p>The prompt is still dispatched to exactly one {@code @Prompt} handler
     * (the originating client), so the model is invoked once per prompt — only
     * the reply delivery changes. This deliberately does <strong>not</strong>
     * fan the prompt out to every subscriber's {@code @Prompt} method, which
     * would drive N redundant LLM calls and leak streams into tabs that never
     * asked anything.</p>
     *
     * <p>Every member also sees the prompt, when the {@code @Prompt} method
     * passes it to {@code session.stream(...)} as typed (compared after
     * {@code strip()}) and that call's admission — guardrails, governance
     * policies, per-request scope — admits it: the room is then sent
     * {@code {"type":"prompt","text":<prompt>,"from":<sender's room member id>,"sessionId":..,"seq":n}}
     * before the model is called, so ahead of the model's reply (a frame the
     * method sends before calling {@code stream} can precede it), with the text as
     * admission left it (a redaction applied), through the room's broadcast
     * filters. Nothing is evaluated a second time for it, so stateful policies
     * (rate, concurrency limits) count each turn once. It fails closed: a prompt
     * the admission refuses, a {@code @Prompt} method that answers without
     * {@code stream} or streams another text, and an approval answer show the
     * room no prompt. {@code from} is {@link org.atmosphere.ai.RoomMemberIds#of}
     * of the sender's tracking id, never the tracking id. The frame is replayed
     * with the run to a client that reattaches.</p>
     *
     * <p>A long-polling member of the room receives the reply whole on its next
     * poll, as a client receives its own reply over long-polling, even when none
     * of its polls waited while the reply ran, within the bounds of a
     * long-polling reply, whether or not the framework shares broadcaster
     * listeners between broadcasters; see {@link org.atmosphere.ai.LongPollingRoomReplies}.</p>
     *
     * <p>Defaults to {@code false} (per-client: the reply streams back only to
     * the originating client). Most useful combined with a path template that
     * carries a room parameter, which gives each room its own broadcaster:</p>
     *
     * <pre>{@code
     * @AiEndpoint(path = "/atmosphere/room/{room}", broadcastReply = true)
     * }</pre>
     */
    boolean broadcastReply() default false;

    /**
     * Cap on the number of tools handed to the model per turn. When the endpoint
     * registers more tools than this, the set is dynamically pre-filtered to the
     * most relevant for the user's message (lexical token-overlap scoring) before
     * the LLM call — keeping the prompt focused for agents with large catalogs.
     *
     * <p>Defaults to {@code 0} (inject every registered tool, unchanged). Applied
     * identically on the websocket and channel-bridge paths.</p>
     */
    int maxToolsPerRequest() default 0;

    /**
     * Intent routing in front of the LLM: before dispatch, one
     * {@link org.atmosphere.ai.decision.Question.Choice} over the routes the
     * provider declares picks a deterministic handler, the normal LLM path, or
     * a person, gated by the routing's confidence tiers — see
     * {@link org.atmosphere.ai.intent.IntentRouting}. The class is instantiated
     * once at registration through the framework's object factory.
     *
     * <p>Defaults to the {@link org.atmosphere.ai.intent.IntentRoutingProvider}
     * interface itself: no routing. The same routing is installed on this
     * endpoint's OpenAI-compatible and batch surfaces when those are enabled.
     * The OpenAI-compatible surface signals the route as
     * {@code X-Atmosphere-Intent-*} response headers; a batch item result does
     * not carry it, so there the route is visible only to the routing's
     * {@code withHandler(...)} observer.</p>
     *
     * <p>Example: {@code @AiEndpoint(path = "/support", intentRouting = SupportIntents.class)}</p>
     */
    Class<? extends org.atmosphere.ai.intent.IntentRoutingProvider> intentRouting()
            default org.atmosphere.ai.intent.IntentRoutingProvider.class;

    /**
     * Offer the model the built-in {@code ask_human} tool
     * ({@link org.atmosphere.ai.human.AskHumanTool}): the model asks the person
     * a question in its own words and receives the answer as text. The
     * question waits live, bounded by its timeout and the turn's deadline; it
     * never parks the run. It is answered over the same wire as a question a
     * {@code @Prompt} body asks through {@link org.atmosphere.ai.human.HumanDesk}
     * ({@code /__approval/<requestId>/respond} or {@code .../deny}), by the run's
     * principal. The endpoint's OpenAI-compatible and batch surfaces carry no
     * answer, so there the tool answers at once that nobody can be asked.
     *
     * <p>Defaults to {@code false}: the tool is not offered.</p>
     */
    boolean humanInput() default false;

    /**
     * Inline retry-policy configuration for {@link AiEndpoint#retry()}.
     * Default values match {@link org.atmosphere.ai.RetryPolicy#DEFAULT}
     * except for the sentinel {@code maxRetries = -1} which signals "use
     * the client-level default" at the pipeline layer.
     */
    @Retention(RetentionPolicy.RUNTIME)
    @Target({})
    @interface Retry {
        /** Sentinel {@code -1} means "inherit client default". */
        int maxRetries() default -1;
        long initialDelayMs() default 1000;
        long maxDelayMs() default 30_000;
        double backoffMultiplier() default 2.0;
    }
}
