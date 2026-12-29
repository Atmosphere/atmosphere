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
package org.atmosphere.ai;

import org.atmosphere.ai.llm.FakeLlmClient;
import org.atmosphere.ai.llm.LlmClient;
import org.atmosphere.ai.llm.OpenAiCompatibleClient;
import org.atmosphere.ai.llm.PromptCacheKeyMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.locks.ReentrantLock;

/**
 * Configuration for the Atmosphere AI module.
 *
 * <p>Properties can be set via Atmosphere init-params (web.xml, {@code @ManagedService(atmosphereConfig=...)}),
 * environment variables, or programmatically. Environment variables take precedence
 * when using {@link #fromEnvironment()}.</p>
 *
 * <p>Each application (each {@link org.atmosphere.cpr.AtmosphereFramework}) has its own
 * {@link AiEnvironment}: its knobs, LLM settings, per-agent settings and runtime
 * instances. The statics of this class read and write {@link AiEnvironment#current()}:
 * the application bound to the calling thread (a {@code @Prompt} method's thread is
 * bound to its own), else the only application running, else
 * {@link AiEnvironment#processDefault()}. Framework code holds its application's
 * environment instead. The static readers ({@link #get()}, {@link #knob(String)},
 * {@link #forAgent(String)}, {@link #agentScoped(String)} and the {@code resolve*}
 * knob readers) are deprecated, not for removal: an application's code reads
 * {@code AiEnvironment.of(config)}, code with no application
 * {@link AiEnvironment#current()}, which resolves as they do. The mutators
 * ({@link #configure}, {@link #installClient}, {@link #configureForAgent}) are not.</p>
 *
 * <p>The {@code atmosphere.ai.*} knobs ({@link #knobs()}: generation parameters,
 * prompt-cache-key, logprobs, native structured output, planning, filesystem,
 * embedding model, runtime) are read from the JVM system property, then the
 * {@code LLM_*} environment variable, then the application's own configuration
 * (the Spring {@code Environment} on the Spring Boot starters, {@code application.properties}
 * on the Quarkus extension, the framework's init-params on a plain servlet).</p>
 *
 * <h3>Atmosphere init-params</h3>
 * <p>On a plain servlet deployment, when no settings are configured, an
 * application's settings are built from these init-params (each after its
 * {@code LLM_*} environment variable), as the framework has them when its first
 * {@code @AiEndpoint}, {@code @Agent} or {@code @Coordinator} registers:</p>
 * <pre>
 * {@literal @}ManagedService(path = "/ai-chat", atmosphereConfig = {
 *     AiConfig.LLM_MODEL + "=gemini-2.5-flash",
 *     AiConfig.LLM_MODE + "=remote",
 *     AiConfig.LLM_API_KEY + "=AIza..."
 * })
 * </pre>
 *
 * <h3>Environment variables</h3>
 * <table>
 *   <tr><th>Variable</th><th>Description</th><th>Default</th></tr>
 *   <tr><td>{@code LLM_MODE}</td><td>{@code remote} (cloud API) or {@code local} (Ollama)</td><td>{@code remote}</td></tr>
 *   <tr><td>{@code LLM_MODEL}</td><td>Model name (e.g. {@code gemini-2.5-flash}, {@code gpt-4o}, {@code llama3.2})</td><td>{@code gemini-2.5-flash}</td></tr>
 *   <tr><td>{@code LLM_API_KEY}, {@code OPENAI_API_KEY}, or {@code GEMINI_API_KEY}</td><td>API key for the provider</td><td>(none)</td></tr>
 *   <tr><td>{@code LLM_BASE_URL}</td><td>Override the API endpoint (auto-detected if omitted)</td><td>(auto)</td></tr>
 *   <tr><td>{@code LLM_EMBEDDING_MODEL}</td><td>Embedding model of the Built-in embedding runtime (sysprop {@code atmosphere.ai.embedding-model}); required in {@code local} mode</td><td>{@code text-embedding-3-small} remote, none local</td></tr>
 * </table>
 */
public final class AiConfig {

    private static final Logger logger = LoggerFactory.getLogger(AiConfig.class);

    // -- Atmosphere init-param constants (org.atmosphere.ai.* namespace) --

    /**
     * LLM mode: {@code remote} (cloud API) or {@code local} (Ollama).
     * <p>Default: {@code remote}</p>
     * <p>Value: {@code org.atmosphere.ai.llmMode}</p>
     */
    public static final String LLM_MODE = "org.atmosphere.ai.llmMode";

    /**
     * LLM model name (e.g. {@code gemini-2.5-flash}, {@code gpt-4o}, {@code llama3.2}).
     * <p>Default: {@code gemini-2.5-flash}</p>
     * <p>Value: {@code org.atmosphere.ai.llmModel}</p>
     */
    public static final String LLM_MODEL = "org.atmosphere.ai.llmModel";

    /**
     * API key for the LLM provider.
     * <p>Default: (none)</p>
     * <p>Value: {@code org.atmosphere.ai.llmApiKey}</p>
     */
    public static final String LLM_API_KEY = "org.atmosphere.ai.llmApiKey";

    /**
     * Override the LLM API base URL. When set, disables auto-detection.
     * <p>Default: auto-detected from mode and model name</p>
     * <p>Value: {@code org.atmosphere.ai.llmBaseUrl}</p>
     */
    public static final String LLM_BASE_URL = "org.atmosphere.ai.llmBaseUrl";

    /**
     * Tri-state control of OpenAI {@code prompt_cache_key} emission:
     * {@code enabled} (force-emit), {@code disabled} (force-suppress), or
     * {@code auto} (legacy host heuristic). Parsed leniently — see
     * {@link PromptCacheKeyMode#parse(String)} — so malformed values fall back
     * to {@code auto} instead of throwing.
     * <p>Default: {@code auto}</p>
     * <p>Sysprop: {@code atmosphere.ai.prompt-cache-key}; env: {@code LLM_PROMPT_CACHE_KEY}</p>
     */
    public static final String PROMPT_CACHE_KEY_PROPERTY = "atmosphere.ai.prompt-cache-key";

    /**
     * Environment-variable name for the tri-state {@code prompt_cache_key}
     * control. See {@link #PROMPT_CACHE_KEY_PROPERTY}.
     */
    public static final String PROMPT_CACHE_KEY_ENV = "LLM_PROMPT_CACHE_KEY";

    /**
     * Tri-state control of OpenAI {@code logprobs} emission by the Built-in
     * client when a confidence elicitation is active: {@code enabled}
     * (force-request), {@code disabled} (force-suppress), or {@code auto}
     * (shared endpoint allow-list). Parsed leniently — see
     * {@link org.atmosphere.ai.llm.LogprobsMode#parse(String)} — so malformed
     * values fall back to {@code auto} instead of throwing. Read when the
     * client is built ({@link #configure}), like {@link #PROMPT_CACHE_KEY_PROPERTY}:
     * a client keeps the mode it was built with.
     * <p>Default: {@code auto}</p>
     * <p>Sysprop: {@code atmosphere.ai.logprobs}; env: {@code LLM_LOGPROBS}</p>
     */
    public static final String LOGPROBS_PROPERTY = "atmosphere.ai.logprobs";

    /**
     * Environment-variable name for the tri-state {@code logprobs} control.
     * See {@link #LOGPROBS_PROPERTY}.
     */
    public static final String LOGPROBS_ENV = "LLM_LOGPROBS";

    /**
     * Tri-state control of provider-native structured-output enforcement:
     * {@code enabled} (apply + fail-fast on rejection), {@code disabled}
     * (prompt-injection only), or {@code auto} (apply + graceful fall-back).
     * Parsed leniently — see {@link NativeStructuredOutputMode#parse(String)} — so
     * malformed values fall back to {@code auto} instead of throwing.
     * <p>Default: {@code auto}</p>
     * <p>Sysprop: {@code atmosphere.ai.native-structured-output}; env: {@code LLM_NATIVE_STRUCTURED_OUTPUT}</p>
     */
    public static final String NATIVE_STRUCTURED_OUTPUT_PROPERTY = "atmosphere.ai.native-structured-output";

    /**
     * Environment-variable name for the tri-state native structured-output
     * control. See {@link #NATIVE_STRUCTURED_OUTPUT_PROPERTY}.
     */
    public static final String NATIVE_STRUCTURED_OUTPUT_ENV = "LLM_NATIVE_STRUCTURED_OUTPUT";

    /**
     * Tri-state control of the harness PLANNING surface: {@code auto} (native
     * plan machinery when the resolved runtime advertises
     * {@link AiCapability#PLANNING}, built-in {@code write_todos} floor
     * otherwise), {@code builtin}, or {@code native}. Parsed leniently — see
     * {@link org.atmosphere.ai.plan.PlanningMode#parse(String)} — so malformed
     * values fall back to {@code auto} instead of throwing.
     * <p>Default: {@code auto}</p>
     * <p>Sysprop: {@code atmosphere.ai.planning}; env: {@code LLM_PLANNING}</p>
     */
    public static final String PLANNING_PROPERTY = "atmosphere.ai.planning";

    /**
     * Environment-variable name for the tri-state planning control. See
     * {@link #PLANNING_PROPERTY}.
     */
    public static final String PLANNING_ENV = "LLM_PLANNING";

    /**
     * Tri-state control of the harness FILESYSTEM surface: {@code auto}
     * (native file machinery when the resolved runtime advertises
     * {@link AiCapability#VIRTUAL_FILESYSTEM}, built-in
     * {@code ls}/{@code read_file}/... floor otherwise), {@code builtin}, or
     * {@code native}. Parsed leniently — see
     * {@link org.atmosphere.ai.fs.FilesystemMode#parse(String)} — so malformed
     * values fall back to {@code auto} instead of throwing.
     * <p>Default: {@code auto}</p>
     * <p>Sysprop: {@code atmosphere.ai.filesystem}; env: {@code LLM_FILESYSTEM}</p>
     */
    public static final String FILESYSTEM_PROPERTY = "atmosphere.ai.filesystem";

    /**
     * Environment-variable name for the tri-state filesystem control. See
     * {@link #FILESYSTEM_PROPERTY}.
     */
    public static final String FILESYSTEM_ENV = "LLM_FILESYSTEM";

    // -- Generation parameter knobs (sysprop / env) --
    //
    // All four are opt-in: when unset the resolved GenerationParams collapses to
    // GenerationParams.defaults() (all null) and the wire stays byte-identical
    // to the pre-feature behavior. Malformed numeric values are logged and
    // ignored (never throw — Correctness Invariant #4, fail at the boundary).
    // The sysprop wins over the env var, mirroring the prompt-cache-key precedence.

    /** Sysprop for the sampling temperature override. Env: {@link #TEMPERATURE_ENV}. */
    public static final String TEMPERATURE_PROPERTY = "atmosphere.ai.temperature";
    /** Env var for the sampling temperature override. See {@link #TEMPERATURE_PROPERTY}. */
    public static final String TEMPERATURE_ENV = "LLM_TEMPERATURE";

    /** Sysprop for the max-tokens override. Env: {@link #MAX_TOKENS_ENV}. */
    public static final String MAX_TOKENS_PROPERTY = "atmosphere.ai.max-tokens";
    /** Env var for the max-tokens override. See {@link #MAX_TOKENS_PROPERTY}. */
    public static final String MAX_TOKENS_ENV = "LLM_MAX_TOKENS";

    /** Sysprop for the top-p override. Env: {@link #TOP_P_ENV}. */
    public static final String TOP_P_PROPERTY = "atmosphere.ai.top-p";
    /** Env var for the top-p override. See {@link #TOP_P_PROPERTY}. */
    public static final String TOP_P_ENV = "LLM_TOP_P";

    /**
     * Sysprop naming the model {@code BuiltInEmbeddingRuntime} posts to
     * {@code /v1/embeddings} (e.g. {@code nomic-embed-text} on Ollama). Env:
     * {@link #EMBEDDING_MODEL_ENV}. Required in {@code llm.mode=local} unless
     * {@code LLM_MODEL} is itself an embedding model: a local server does not
     * serve the remote default {@code text-embedding-3-small}.
     */
    public static final String EMBEDDING_MODEL_PROPERTY = "atmosphere.ai.embedding-model";
    /** Env var naming the Built-in embedding model. See {@link #EMBEDDING_MODEL_PROPERTY}. */
    public static final String EMBEDDING_MODEL_ENV = "LLM_EMBEDDING_MODEL";

    /** Sysprop for the comma-separated stop sequences. Env: {@link #STOP_ENV}. */
    public static final String STOP_PROPERTY = "atmosphere.ai.stop";
    /** Env var for the comma-separated stop sequences. See {@link #STOP_PROPERTY}. */
    public static final String STOP_ENV = "LLM_STOP";

    /**
     * Names the {@link AgentRuntime} to run, matched against
     * {@link AgentRuntime#name()} ignoring case and surrounding blanks (for
     * example {@code built-in}, {@code spring-ai}, {@code langchain4j}). It
     * selects among the runtimes on the classpath: the runtime's module must
     * still be a dependency. When it names no available runtime,
     * {@link AgentRuntimeResolver} fails instead of running another one. Unset,
     * the highest-priority available runtime runs. Env: {@link #RUNTIME_ENV}.
     */
    public static final String RUNTIME_PROPERTY = "atmosphere.ai.runtime";
    /** Env var naming the {@link AgentRuntime} to run. See {@link #RUNTIME_PROPERTY}. */
    public static final String RUNTIME_ENV = "LLM_RUNTIME";

    /**
     * Sysprop for how long a run keeps going after the client that started it
     * loses its connection, waiting for that client to reattach with the run id
     * before the model call is cancelled. Env: {@link #REATTACH_GRACE_ENV}.
     * Accepts an ISO-8601 duration ({@code PT30S}), a number with a unit
     * ({@code 500ms}, {@code 30s}, {@code 2m}, {@code 1h}) or a bare number of
     * seconds; {@code 0} cancels on the disconnect, as a client that closes the
     * connection on purpose always is. Default {@link #DEFAULT_REATTACH_GRACE}.
     */
    public static final String REATTACH_GRACE_PROPERTY = "atmosphere.ai.reattach.grace";
    /** Env var for the reattach grace. See {@link #REATTACH_GRACE_PROPERTY}. */
    public static final String REATTACH_GRACE_ENV = "LLM_REATTACH_GRACE";
    /** Default reattach grace. See {@link #REATTACH_GRACE_PROPERTY}. */
    public static final java.time.Duration DEFAULT_REATTACH_GRACE = java.time.Duration.ofSeconds(30);

    /**
     * Sysprop for how long a tracking id an authenticated client connected
     * under stays that client's with no connection of the client under it and
     * no run going on for it. Past it the id expires: the conversation kept
     * under it is cleared, the interceptors are told the client left, and
     * another identity may connect under the id. Longer than a long-polling
     * client is between polls. Env: {@link #TRACKING_ID_IDLE_ENV}. Accepts the
     * spellings of {@link #REATTACH_GRACE_PROPERTY}; a value that is not
     * positive is ignored. Default {@link #DEFAULT_TRACKING_ID_IDLE}.
     */
    public static final String TRACKING_ID_IDLE_PROPERTY = "atmosphere.ai.tracking-id.idle";
    /** Env var for the idle period of a tracking id. See {@link #TRACKING_ID_IDLE_PROPERTY}. */
    public static final String TRACKING_ID_IDLE_ENV = "LLM_TRACKING_ID_IDLE";
    /** Default idle period of a tracking id. See {@link #TRACKING_ID_IDLE_PROPERTY}. */
    public static final java.time.Duration DEFAULT_TRACKING_ID_IDLE = java.time.Duration.ofMinutes(10);

    /**
     * Sysprop for how long the model of a turn may send nothing before the turn
     * is ended with a {@link java.util.concurrent.TimeoutException} and its model
     * call is cancelled through the runtime's own {@link ExecutionHandle#cancel()}.
     * Every runtime's turn has one {@link StreamIdleWatchdog}, opened from this
     * application's {@link AiEnvironment}; its clock starts when the turn starts,
     * so a provider that never sends its headers is bounded too. A tool running
     * through {@link org.atmosphere.ai.tool.ToolExecutionHelper}, an approval it
     * waits for and a retry backoff are not idle time. On a runtime whose model
     * call reports nothing until it returns (a non-streaming call), the bound
     * covers the whole call. Env: {@link #STREAM_IDLE_TIMEOUT_ENV}. Accepts the
     * spellings of {@link #REATTACH_GRACE_PROPERTY}; {@code 0} turns the bound
     * off. Default {@link #DEFAULT_STREAM_IDLE_TIMEOUT}: long enough for a
     * reasoning model that sends nothing while it thinks.
     *
     * <p>What each runtime counts as activity, and whether ending the turn
     * also releases the provider's connection, is listed in the
     * {@code atmosphere-ai} README ("Stream idle timeout").</p>
     */
    public static final String STREAM_IDLE_TIMEOUT_PROPERTY = "atmosphere.ai.stream.idle-timeout";
    /** Env var for the stream idle timeout. See {@link #STREAM_IDLE_TIMEOUT_PROPERTY}. */
    public static final String STREAM_IDLE_TIMEOUT_ENV = "LLM_STREAM_IDLE_TIMEOUT";
    /** Default stream idle timeout. See {@link #STREAM_IDLE_TIMEOUT_PROPERTY}. */
    public static final java.time.Duration DEFAULT_STREAM_IDLE_TIMEOUT = java.time.Duration.ofMinutes(5);

    /**
     * Sysprop that turns on the cluster approval relay for an application:
     * {@code true} makes a human's approve/deny answer that reaches a node which
     * is not parking the run travel over the application's cluster broadcaster,
     * with the answerer the receiving node authenticated, to the node that is
     * ({@link org.atmosphere.ai.approval.ClusterApprovalRelay}), which takes it
     * only from the run's own principal.
     * The same knob relays the answer to a {@code HumanDesk} question that an
     * AI endpoint receives and no question on its node takes, with the
     * answerer that node authenticated, to the node holding the question
     * ({@link org.atmosphere.ai.human.ClusterHumanInputRelay}); an answer
     * through an {@code AiPipeline} is not relayed. The receiving node is not
     * told whether the holding node took it.
     * Off by default: the holding node trusts the answerer the receiving node
     * names, so enable it only where the cluster bus is trusted. Nodes of a
     * version that relayed tool approvals without their answerer do not
     * exchange them with nodes of this one. Env:
     * {@link #APPROVAL_CLUSTER_RELAY_ENV}.
     */
    public static final String APPROVAL_CLUSTER_RELAY_PROPERTY = "atmosphere.ai.approval.cluster-relay";
    /** Env var for the cluster approval relay. See {@link #APPROVAL_CLUSTER_RELAY_PROPERTY}. */
    public static final String APPROVAL_CLUSTER_RELAY_ENV = "LLM_APPROVAL_CLUSTER_RELAY";

    // -- Well-known endpoints --

    public static final String GEMINI_ENDPOINT = "https://generativelanguage.googleapis.com/v1beta/openai";
    public static final String OPENAI_ENDPOINT = "https://api.openai.com/v1";
    public static final String OLLAMA_ENDPOINT = "http://localhost:11434/v1";

    // -- Default model --

    public static final String DEFAULT_MODEL = "gemini-2.5-flash";
    public static final String DEFAULT_MODE = "remote";

    private AiConfig() {
    }

    /**
     * Immutable settings record holding the resolved LLM configuration.
     *
     * <p>The {@code apiKey} component carries the framework-resolved provider
     * API key regardless of the concrete {@link LlmClient} type, so every
     * {@link AgentRuntime} adapter can read the same key from
     * {@link #apiKey()} instead of inventing its own
     * {@code <provider>.api.key} lookup. On the OpenAI-compatible path it
     * holds exactly the key the underlying {@link OpenAiCompatibleClient} was
     * built with; in fake mode it is {@code null}.</p>
     */
    public record LlmSettings(LlmClient client, String model, String mode, String baseUrl,
                              String apiKey, PromptCacheKeyMode promptCacheKeyMode,
                              GenerationParams generation) {

        /**
         * Canonical-constructor null guard: a {@code null}
         * {@code promptCacheKeyMode} collapses to {@link PromptCacheKeyMode#AUTO}
         * and a {@code null} {@code generation} collapses to
         * {@link GenerationParams#defaults()} so the default path stays
         * byte-identical to the pre-flag / pre-{@code GenerationParams} wire
         * output.
         */
        public LlmSettings {
            promptCacheKeyMode = promptCacheKeyMode == null ? PromptCacheKeyMode.AUTO : promptCacheKeyMode;
            generation = generation == null ? GenerationParams.defaults() : generation;
        }

        /**
         * Backward-compatible 4-arg constructor. Defaults {@code apiKey} the
         * historical way — deriving it from the client only when that client
         * is an {@link OpenAiCompatibleClient}, {@code null} otherwise — and
         * defaults {@code promptCacheKeyMode} to {@link PromptCacheKeyMode#AUTO}
         * so existing callers that pre-date both stored components keep
         * identical behavior.
         *
         * @param client  the resolved LLM client
         * @param model   the model name
         * @param mode    the mode ({@code remote}, {@code local}, or {@code fake})
         * @param baseUrl the resolved base URL
         */
        public LlmSettings(LlmClient client, String model, String mode, String baseUrl) {
            this(client, model, mode, baseUrl,
                    client instanceof OpenAiCompatibleClient oac ? oac.apiKey() : null,
                    PromptCacheKeyMode.AUTO, GenerationParams.defaults());
        }

        /**
         * Backward-compatible 5-arg constructor preserving the post-B1 shape
         * ({@code apiKey} supplied explicitly) while defaulting the
         * {@code promptCacheKeyMode} component to {@link PromptCacheKeyMode#AUTO}
         * and the {@code generation} component to
         * {@link GenerationParams#defaults()}.
         *
         * @param client  the resolved LLM client
         * @param model   the model name
         * @param mode    the mode ({@code remote}, {@code local}, or {@code fake})
         * @param baseUrl the resolved base URL
         * @param apiKey  the framework-resolved provider API key (may be {@code null})
         */
        public LlmSettings(LlmClient client, String model, String mode, String baseUrl, String apiKey) {
            this(client, model, mode, baseUrl, apiKey, PromptCacheKeyMode.AUTO,
                    GenerationParams.defaults());
        }

        /**
         * Backward-compatible 6-arg constructor preserving the post-B5 shape
         * ({@code promptCacheKeyMode} supplied explicitly) while defaulting the
         * new {@code generation} component to {@link GenerationParams#defaults()}
         * so existing callers that pre-date the generation-parameter component
         * keep identical behavior.
         *
         * @param client             the resolved LLM client
         * @param model              the model name
         * @param mode               the mode ({@code remote}, {@code local}, or {@code fake})
         * @param baseUrl            the resolved base URL
         * @param apiKey             the framework-resolved provider API key (may be {@code null})
         * @param promptCacheKeyMode the tri-state {@code prompt_cache_key} control
         */
        public LlmSettings(LlmClient client, String model, String mode, String baseUrl,
                           String apiKey, PromptCacheKeyMode promptCacheKeyMode) {
            this(client, model, mode, baseUrl, apiKey, promptCacheKeyMode,
                    GenerationParams.defaults());
        }

        /**
         * @return {@code true} if running against a local model (e.g. Ollama)
         */
        public boolean isLocal() {
            return "local".equalsIgnoreCase(mode);
        }

        /**
         * @return {@code true} if running in fake/demo mode
         */
        public boolean isFake() {
            return "fake".equalsIgnoreCase(mode);
        }

        /**
         * Whether there is a model to talk to.
         *
         * <p>Ask this instead of testing {@link #apiKey()} directly. A locally
         * served backend — Ollama, vLLM, LM Studio — needs no credential, so an
         * absent key says nothing about reachability. Every place that used
         * {@code apiKey() != null} as a proxy for "an LLM is available" silently
         * degraded a working keyless-local deployment: {@code DemoAgentRuntime}
         * shadowed every real runtime, the LangChain4j auto-configuration built
         * no model at all, and three samples answered "configure an API key"
         * with a model running and idle on localhost.</p>
         *
         * <p>Fake mode is deliberately excluded — it is the mode that exists
         * precisely to avoid reaching a model.</p>
         *
         * @return {@code true} when a credentialed remote or a local backend is
         *         configured
         */
        public boolean hasReachableModel() {
            if (isFake()) {
                return false;
            }
            return isLocal() || (apiKey != null && !apiKey.isBlank());
        }
    }

    // -- Static API: reads and writes AiEnvironment.current() --

    /**
     * The process default's settings ({@link AiEnvironment#processDefault()}),
     * guarded by that environment's lock.
     */
    private static volatile LlmSettings instance;
    /**
     * The generation values {@link #instance} was built with that came from
     * the caller ({@link #configure(String, String, String, String, GenerationParams)},
     * e.g. a workspace {@code RUNTIME.md}) rather than from the knobs, so
     * {@link #knobsNotInEffect} does not report them. Written together with
     * {@link #instance}.
     */
    private static volatile GenerationParams instancePinned = GenerationParams.defaults();

    static LlmSettings processSettings() {
        return instance;
    }

    static GenerationParams processPinned() {
        return instancePinned;
    }

    static void storeProcessSettings(LlmSettings settings, GenerationParams pinned) {
        instance = settings;
        instancePinned = pinned != null ? pinned : GenerationParams.defaults();
    }

    /**
     * Returns the current LLM settings: those of {@link AiEnvironment#current()}
     * (the application bound to the calling thread, else the only one running,
     * else the process default). Available after {@link #configure} or
     * {@link #fromEnvironment()} has been called.
     *
     * @return the current settings, or {@code null} if not yet configured
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).settings()}; with no
     *             application, {@code AiEnvironment.current().settings()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static LlmSettings get() {
        return AiEnvironment.current().settings();
    }

    /**
     * Clears the settings of the process default and of every open
     * {@link AiEnvironment} back to the unconfigured state.
     * Package-private — exposed only so tests can exercise the
     * {@code installClient}-before-{@code configure} guard deterministically
     * regardless of test ordering. Not part of the public API.
     */
    static void resetForTesting() {
        AiEnvironment.resetSettingsForTesting();
    }

    /**
     * Configure LLM settings programmatically.
     *
     * @param mode    {@code remote} or {@code local}
     * @param model   model name
     * @param apiKey  API key (may be null for local mode)
     * @param baseUrl explicit base URL (null for auto-detection)
     * @return the resolved settings
     */
    public static LlmSettings configure(String mode, String model, String apiKey, String baseUrl) {
        return configure(mode, model, apiKey, baseUrl, GenerationParams.defaults());
    }

    /**
     * Configure LLM settings programmatically, with generation values that win
     * over the generation knobs for these settings only. Each component of
     * {@code pinned} that is set replaces the value the knob resolves (system
     * property, then environment variable, then host configuration); an unset
     * component leaves the knob's value. Nothing is written to the JVM system
     * properties, so settings built later do not see these values.
     *
     * <p>The settings are built with the knobs of {@link AiEnvironment#current()}
     * and become the process default's; they are also that application's own
     * when it holds settings of its own.</p>
     *
     * @param mode    {@code remote} or {@code local}
     * @param model   model name
     * @param apiKey  API key (may be null for local mode)
     * @param baseUrl explicit base URL (null for auto-detection)
     * @param pinned  generation values for these settings, {@code null} for none
     * @return the resolved settings
     */
    public static LlmSettings configure(String mode, String model, String apiKey, String baseUrl,
                                        GenerationParams pinned) {
        var pins = pinned != null ? pinned : GenerationParams.defaults();
        var target = AiEnvironment.current();
        var settings = target.buildSettings(mode, model, apiKey, baseUrl, pins);
        target.publishFromStatic(settings, pins);
        return settings;
    }

    /**
     * Configure settings scoped to one agent — the process-wide singleton is
     * untouched, so a workspace's {@code RUNTIME.md} reconfigures only its
     * own agent, never every agent in the JVM (registre#39). The map is
     * bounded by the number of registered agents.
     *
     * @return the resolved agent-scoped settings
     */
    public static LlmSettings configureForAgent(String agentId, String mode, String model,
                                                String apiKey, String baseUrl) {
        return configureForAgent(agentId, mode, model, apiKey, baseUrl, GenerationParams.defaults());
    }

    /**
     * As {@link #configureForAgent(String, String, String, String, String)},
     * with generation values that win over the generation knobs for this
     * agent's settings only (see
     * {@link #configure(String, String, String, String, GenerationParams)}).
     *
     * @param pinned generation values for this agent, {@code null} for none
     * @return the resolved agent-scoped settings
     */
    public static LlmSettings configureForAgent(String agentId, String mode, String model,
                                                String apiKey, String baseUrl, GenerationParams pinned) {
        java.util.Objects.requireNonNull(agentId, "agentId");
        var target = AiEnvironment.current();
        var settings = target.buildSettings(mode, model, apiKey, baseUrl, pinned);
        target.publishAgentFromStatic(agentId, settings);
        logger.info("AI config scoped to agent '{}': mode={}, model={}", agentId, mode, model);
        return settings;
    }

    /**
     * The settings for one agent: its scoped configuration when
     * {@link #configureForAgent} was called for it, else the process-wide
     * {@link #get()} value (which may be {@code null} when unconfigured).
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).forAgent(agentId)}; with no
     *             application, {@code AiEnvironment.current().forAgent(agentId)} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static LlmSettings forAgent(String agentId) {
        return AiEnvironment.current().forAgent(agentId);
    }

    /**
     * The agent-scoped settings, or {@code null} when the agent has none.
     *
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).agentScoped(agentId)}; with no
     *             application, {@code AiEnvironment.current().agentScoped(agentId)} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static LlmSettings agentScoped(String agentId) {
        return AiEnvironment.current().agentScoped(agentId);
    }

    /** Remove an agent's scoped settings (undeploy / tests). */
    public static void resetAgent(String agentId) {
        AiEnvironment.current().resetAgent(agentId);
        AiEnvironment.processDefault().resetAgent(agentId);
    }

    /**
     * Shared construction for the global, agent-scoped and environment
     * configure paths: the knobs are read from {@code knobs}.
     */
    static LlmSettings buildSettings(String mode, String model, String apiKey, String baseUrl,
                                     GenerationParams pinned, AiEnvironment knobs) {
        // Tri-state prompt-cache-key control is resolved once here from the
        // sysprop (then env) and stored on the settings so every
        // realization site reads the same value via AiConfig.get(). AUTO
        // (the default) keeps every path byte-identical to the legacy
        // host-heuristic behavior.
        var cacheKeyMode = knobs.resolvePromptCacheKeyMode();
        // Generation parameters (temperature/max-tokens/top-p/stop) are
        // resolved once here from sysprops (then env) and stored on the
        // settings so every realization site reads the same opt-in values.
        // GenerationParams.defaults() (all null) keeps the wire byte-identical
        // to the pre-feature behavior when nothing is configured. A pinned
        // component (a workspace RUNTIME.md value) wins for these settings only.
        var generation = overlay(knobs.resolveGenerationParams(), pinned);

        if ("fake".equalsIgnoreCase(mode)) {
            logger.info("AI config: mode=fake (using FakeLlmClient — no real API calls)");
            return new LlmSettings(new FakeLlmClient(model), model, mode, "fake", null,
                    cacheKeyMode, generation);
        }

        var resolvedUrl = resolveBaseUrl(mode, baseUrl, model);

        logger.info("AI config: mode={}, model={}, endpoint={}", mode, model, resolvedUrl);

        // Normalize the key exactly as the OpenAiCompatibleClient does: a
        // non-blank explicit key is stored verbatim, anything else (null,
        // blank, whitespace) collapses to null. Storing this normalized
        // value as the record's apiKey component keeps settings.apiKey()
        // bit-for-bit identical to the OpenAiCompatibleClient's own
        // apiKey() — the value the ~19 read-side consumers already see —
        // and crucially does NOT inject an ambient-env fallback into the
        // built-in path (that would flip the no-key demo-mode contract).
        // Cross-provider credential resolution is the adapter's job via
        // CredentialResolver when settings.apiKey() is null.
        var resolvedKey = (apiKey != null && !apiKey.isBlank()) ? apiKey : null;

        // The prompt-cache-key and logprobs modes are fixed on the client it
        // builds, so settings configured later in the JVM (another agent,
        // another application) never change what this client sends.
        var builder = OpenAiCompatibleClient.builder().baseUrl(resolvedUrl)
                .generation(generation)
                .promptCacheKeyMode(cacheKeyMode)
                .logprobsMode(knobs.resolveLogprobsMode())
                // A key goes over plain http only to a loopback host unless
                // this application opts in; the client refuses each call otherwise.
                .allowCleartextApiKey(knobs.resolveAllowCleartextApiKey());
        if (resolvedKey != null) {
            builder.apiKey(resolvedKey);
        } else if (!"local".equalsIgnoreCase(mode)) {
            logger.warn("No API key configured for remote mode. Set LLM_API_KEY or GEMINI_API_KEY environment variable.");
        }

        return new LlmSettings(builder.build(), model, mode, resolvedUrl, resolvedKey,
                cacheKeyMode, generation);
    }

    /**
     * Install a replacement {@link LlmClient} on top of the already-resolved
     * settings, preserving every other component (model, mode, baseUrl,
     * apiKey, promptCacheKeyMode, generation). This is the seam for wrapping
     * or decorating the framework-resolved client — for example, swapping in a
     * {@link org.atmosphere.ai.routing.RoutingLlmClient} that fans a request
     * out to alternate models by content while keeping the resolved client as
     * its fallback.
     *
     * <p>Because {@link AbstractAgentRuntime} resolves the native client
     * lazily on the first {@code execute()} (reading {@link #get()} then), an
     * installation performed at startup — after {@link #configure} but before
     * any request — is what every subsequent dispatch sees. The companion
     * {@link org.atmosphere.ai.AgentRuntimeResolver#reset()} call below drops
     * any runtime that already cached the previous client so the swap is
     * picked up even if a runtime was eagerly configured.</p>
     *
     * @param client the wrapping/decorating client to install (must not be {@code null})
     * @return the new settings now in effect
     * @throws IllegalStateException if {@link #configure} / {@link #fromEnvironment()}
     *                               has not run yet (there is nothing to wrap)
     * @throws NullPointerException  if {@code client} is {@code null}
     */
    public static LlmSettings installClient(LlmClient client) {
        if (client == null) {
            throw new NullPointerException("client must not be null");
        }
        var target = AiEnvironment.current();
        var current = target.settings();
        if (current == null) {
            throw new IllegalStateException(
                    "AiConfig.installClient called before configure()/fromEnvironment() — "
                            + "there is no resolved client to wrap");
        }
        var installed = withClient(current, client);
        target.publishFromStatic(installed, target.pinned());
        // Drop any cached runtime resolution so a runtime that already
        // cached the previous client re-reads the swapped one lazily.
        org.atmosphere.ai.AgentRuntimeResolver.reset();
        logger.info("AI config: installed wrapping client {} (model={}, mode={})",
                client.getClass().getSimpleName(), current.model(), current.mode());
        return installed;
    }

    /** {@code settings} with {@code client} in place of its own, every other component kept. */
    static LlmSettings withClient(LlmSettings settings, LlmClient client) {
        return new LlmSettings(client, settings.model(), settings.mode(),
                settings.baseUrl(), settings.apiKey(), settings.promptCacheKeyMode(),
                settings.generation());
    }

    /**
     * Resolve the tri-state {@code prompt_cache_key} control from the
     * {@code atmosphere.ai.prompt-cache-key} system property, falling back to
     * the {@code LLM_PROMPT_CACHE_KEY} environment variable and the host
     * configuration (see {@link #knob(String)}), then to
     * {@link PromptCacheKeyMode#AUTO}. Parsing is lenient and never throws (see
     * {@link PromptCacheKeyMode#parse(String)}); the sysprop wins over the env
     * var, mirroring the precedence the per-runtime knobs use elsewhere.
     *
     * @return the resolved mode, never {@code null}
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolvePromptCacheKeyMode()}; with no
     *             application, {@code AiEnvironment.current().resolvePromptCacheKeyMode()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static PromptCacheKeyMode resolvePromptCacheKeyMode() {
        return AiEnvironment.current().resolvePromptCacheKeyMode();
    }

    static PromptCacheKeyMode promptCacheKeyMode(java.util.Map<String, String> host) {
        return PromptCacheKeyMode.parse(rawKnob(PROMPT_CACHE_KEY_PROPERTY, PROMPT_CACHE_KEY_ENV, host));
    }

    /**
     * Resolve the tri-state {@code logprobs} control from the
     * {@code atmosphere.ai.logprobs} system property, falling back to the
     * {@code LLM_LOGPROBS} environment variable and the host
     * configuration (see {@link #knob(String)}), then to
     * {@link org.atmosphere.ai.llm.LogprobsMode#AUTO}. Parsing is lenient and
     * never throws (see {@link org.atmosphere.ai.llm.LogprobsMode#parse(String)});
     * the sysprop wins over the env var, mirroring
     * {@link #resolvePromptCacheKeyMode()}.
     *
     * @return the resolved mode, never {@code null}
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolveLogprobsMode()}; with no
     *             application, {@code AiEnvironment.current().resolveLogprobsMode()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static org.atmosphere.ai.llm.LogprobsMode resolveLogprobsMode() {
        return AiEnvironment.current().resolveLogprobsMode();
    }

    static org.atmosphere.ai.llm.LogprobsMode logprobsMode(java.util.Map<String, String> host) {
        return org.atmosphere.ai.llm.LogprobsMode.parse(rawKnob(LOGPROBS_PROPERTY, LOGPROBS_ENV, host));
    }

    /**
     * Resolve the tri-state native structured-output control from the
     * {@code atmosphere.ai.native-structured-output} system property, falling
     * back to the {@code LLM_NATIVE_STRUCTURED_OUTPUT} environment variable, then
     * to {@link NativeStructuredOutputMode#AUTO}. Parsing is lenient and never
     * throws (see {@link NativeStructuredOutputMode#parse(String)}); the sysprop
     * wins over the env var, mirroring {@link #resolvePromptCacheKeyMode()}.
     *
     * @return the resolved mode, never {@code null}
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolveNativeStructuredOutputMode()}; with no
     *             application, {@code AiEnvironment.current().resolveNativeStructuredOutputMode()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static NativeStructuredOutputMode resolveNativeStructuredOutputMode() {
        return AiEnvironment.current().resolveNativeStructuredOutputMode();
    }

    static NativeStructuredOutputMode nativeStructuredOutputMode(java.util.Map<String, String> host) {
        return NativeStructuredOutputMode.parse(
                rawKnob(NATIVE_STRUCTURED_OUTPUT_PROPERTY, NATIVE_STRUCTURED_OUTPUT_ENV, host));
    }

    /**
     * Resolve the tri-state planning control from the
     * {@code atmosphere.ai.planning} system property, falling back to the
     * {@code LLM_PLANNING} environment variable and the host
     * configuration (see {@link #knob(String)}), then to
     * {@link org.atmosphere.ai.plan.PlanningMode#AUTO}. Parsing is lenient and
     * never throws; the sysprop wins over the env var, mirroring
     * {@link #resolvePromptCacheKeyMode()}.
     *
     * @return the resolved mode, never {@code null}
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolvePlanningMode()}; with no
     *             application, {@code AiEnvironment.current().resolvePlanningMode()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static org.atmosphere.ai.plan.PlanningMode resolvePlanningMode() {
        return AiEnvironment.current().resolvePlanningMode();
    }

    static org.atmosphere.ai.plan.PlanningMode planningMode(java.util.Map<String, String> host) {
        return org.atmosphere.ai.plan.PlanningMode.parse(rawKnob(PLANNING_PROPERTY, PLANNING_ENV, host));
    }

    /**
     * Resolve the tri-state filesystem control from the
     * {@code atmosphere.ai.filesystem} system property, falling back to the
     * {@code LLM_FILESYSTEM} environment variable and the host
     * configuration (see {@link #knob(String)}), then to
     * {@link org.atmosphere.ai.fs.FilesystemMode#AUTO}. Parsing is lenient and
     * never throws; the sysprop wins over the env var, mirroring
     * {@link #resolvePromptCacheKeyMode()}.
     *
     * @return the resolved mode, never {@code null}
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolveFilesystemMode()}; with no
     *             application, {@code AiEnvironment.current().resolveFilesystemMode()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static org.atmosphere.ai.fs.FilesystemMode resolveFilesystemMode() {
        return AiEnvironment.current().resolveFilesystemMode();
    }

    static org.atmosphere.ai.fs.FilesystemMode filesystemMode(java.util.Map<String, String> host) {
        return org.atmosphere.ai.fs.FilesystemMode.parse(rawKnob(FILESYSTEM_PROPERTY, FILESYSTEM_ENV, host));
    }

    /**
     * Resolve the opt-in {@link GenerationParams} (temperature, max-tokens,
     * top-p, stop) from system properties, falling back to the matching
     * environment variables and then the host configuration (see
     * {@link #knob(String)}). The sysprop wins over the env var for each knob,
     * mirroring {@link #resolvePromptCacheKeyMode()}. Malformed numeric values
     * are logged and ignored (the component stays unset) — never thrown
     * (Correctness Invariant #4: catch parse errors at the boundary). When no
     * knob is configured this returns {@link GenerationParams#defaults()} so
     * the wire stays byte-identical to the pre-feature behavior.
     *
     * @return the resolved generation parameters, never {@code null}
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolveGenerationParams()}; with no
     *             application, {@code AiEnvironment.current().resolveGenerationParams()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static GenerationParams resolveGenerationParams() {
        return AiEnvironment.current().resolveGenerationParams();
    }

    static GenerationParams generationParams(java.util.Map<String, String> host) {
        var temperature = parseDoubleKnob(TEMPERATURE_PROPERTY, TEMPERATURE_ENV, "temperature", host);
        var maxTokens = parseIntKnob(MAX_TOKENS_PROPERTY, MAX_TOKENS_ENV, "max-tokens", host);
        var topP = parseDoubleKnob(TOP_P_PROPERTY, TOP_P_ENV, "top-p", host);
        var stop = parseStopKnob(STOP_PROPERTY, STOP_ENV, host);
        return new GenerationParams(temperature, maxTokens, topP, stop);
    }

    /**
     * The embedding model named by the {@code atmosphere.ai.embedding-model}
     * system property, falling back to the {@code LLM_EMBEDDING_MODEL}
     * environment variable and then the host configuration (see
     * {@link #knob(String)}); the sysprop wins, mirroring
     * {@link #resolvePromptCacheKeyMode()}. Read on every call, so a value set
     * after startup is seen by the {@code ServiceLoader}-created
     * {@code BuiltInEmbeddingRuntime}.
     *
     * @return the trimmed model name, or empty when neither is set
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolveEmbeddingModel()}; with no
     *             application, {@code AiEnvironment.current().resolveEmbeddingModel()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static java.util.Optional<String> resolveEmbeddingModel() {
        return AiEnvironment.current().resolveEmbeddingModel();
    }

    static java.util.Optional<String> embeddingModel(java.util.Map<String, String> host) {
        return java.util.Optional.ofNullable(rawKnob(EMBEDDING_MODEL_PROPERTY, EMBEDDING_MODEL_ENV, host));
    }

    // -- Knobs and host configuration --

    /**
     * One {@code atmosphere.ai.*} knob: its property name and the environment
     * variable that also sets it.
     *
     * @param property the property name, e.g. {@code atmosphere.ai.temperature}
     * @param env      the environment variable, e.g. {@code LLM_TEMPERATURE}
     */
    public record Knob(String property, String env) {
    }

    /**
     * Every knob this class reads. Hosts bridge their configuration by walking
     * this list, so a knob missing from it cannot be set from a host's
     * configuration: add each new knob here.
     */
    private static final java.util.List<Knob> KNOBS = java.util.List.of(
            new Knob(PROMPT_CACHE_KEY_PROPERTY, PROMPT_CACHE_KEY_ENV),
            new Knob(LOGPROBS_PROPERTY, LOGPROBS_ENV),
            new Knob(NATIVE_STRUCTURED_OUTPUT_PROPERTY, NATIVE_STRUCTURED_OUTPUT_ENV),
            new Knob(PLANNING_PROPERTY, PLANNING_ENV),
            new Knob(FILESYSTEM_PROPERTY, FILESYSTEM_ENV),
            new Knob(TEMPERATURE_PROPERTY, TEMPERATURE_ENV),
            new Knob(MAX_TOKENS_PROPERTY, MAX_TOKENS_ENV),
            new Knob(TOP_P_PROPERTY, TOP_P_ENV),
            new Knob(EMBEDDING_MODEL_PROPERTY, EMBEDDING_MODEL_ENV),
            new Knob(STOP_PROPERTY, STOP_ENV),
            new Knob(RUNTIME_PROPERTY, RUNTIME_ENV),
            new Knob(REATTACH_GRACE_PROPERTY, REATTACH_GRACE_ENV),
            new Knob(STREAM_IDLE_TIMEOUT_PROPERTY, STREAM_IDLE_TIMEOUT_ENV),
            new Knob(TRACKING_ID_IDLE_PROPERTY, TRACKING_ID_IDLE_ENV),
            new Knob(APPROVAL_CLUSTER_RELAY_PROPERTY, APPROVAL_CLUSTER_RELAY_ENV),
            new Knob(org.atmosphere.ai.llm.CleartextApiKeyPolicy.ALLOW_PROPERTY,
                    org.atmosphere.ai.llm.CleartextApiKeyPolicy.ALLOW_ENV));

    private static final java.util.Map<String, Knob> KNOBS_BY_PROPERTY = KNOBS.stream()
            .collect(java.util.stream.Collectors.toUnmodifiableMap(Knob::property, k -> k));

    /**
     * The host configurations installed by {@link #installHostConfig} and not
     * closed yet, oldest first; guarded by {@link #HOST_CONFIG_LOCK}. It holds
     * one entry per host that is running (each host closes its own on stop), so
     * it is bounded by the applications alive in the JVM.
     */
    private static final java.util.ArrayList<HostConfig> HOST_CONFIGS = new java.util.ArrayList<>();
    private static final ReentrantLock HOST_CONFIG_LOCK = new ReentrantLock();
    /** The last entry of {@link #HOST_CONFIGS}, the one read; {@code null} when none. */
    private static volatile HostConfig hostConfig;

    /**
     * The authoritative list of the knobs this class reads, in a stable order.
     *
     * @return every knob, never empty
     */
    public static java.util.List<Knob> knobs() {
        return KNOBS;
    }

    /**
     * The property names of {@link #knobs()}: the keys a host reads from its
     * own configuration and passes to {@link #installHostConfig}.
     *
     * @return the knob property names
     */
    public static java.util.List<String> knobProperties() {
        return KNOBS.stream().map(Knob::property).toList();
    }

    /**
     * The value of one knob for {@link AiEnvironment#current()}, trimmed.
     * Resolution order, first non-blank wins:
     * <ol>
     *   <li>the JVM system property named {@code property} ({@code -D});</li>
     *   <li>the knob's environment variable ({@code LLM_*});</li>
     *   <li>the application's configuration (Spring
     *       {@code application.yml}/{@code application.properties}, Quarkus
     *       {@code application.properties}, a plain servlet's init-params); for
     *       the process default, the host configuration installed last by
     *       {@link #installHostConfig}.</li>
     * </ol>
     * This is the order Spring Boot and MicroProfile Config give their own
     * sources: system properties, then environment, then the application's
     * configuration files.
     *
     * @param property a knob property name, one of {@link #knobProperties()}
     * @return the value, or empty when no source sets it
     * @throws IllegalArgumentException if {@code property} is not a knob
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).knob(property)}; with no
     *             application, {@code AiEnvironment.current().knob(property)} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static java.util.Optional<String> knob(String property) {
        return AiEnvironment.current().knob(property);
    }

    /** The knob named {@code property}; throws {@link IllegalArgumentException} when there is none. */
    static Knob knobFor(String property) {
        var knob = KNOBS_BY_PROPERTY.get(property);
        if (knob == null) {
            throw new IllegalArgumentException("Not an AiConfig knob: " + property
                    + " (knobs: " + knobProperties() + ")");
        }
        return knob;
    }

    /**
     * Install the host's configuration as the lowest-precedence source of the
     * knobs (see {@link #knob(String)}). {@code lookup} is called once per knob
     * property, now, and the non-blank values are kept: later changes to the
     * host's configuration are not seen. Nothing is written to the JVM system
     * properties.
     *
     * <p>Install before {@link #configure}: the generation parameters and the
     * prompt-cache-key and logprobs modes are read when the settings are built, so settings
     * built earlier keep the values they were built with (a host calls
     * {@link #reportKnobsNotInEffect()} once it started, to name them). The cached
     * {@link AgentRuntimeResolver} resolution is dropped, so the
     * {@link #RUNTIME_PROPERTY} of the new configuration is honoured.</p>
     *
     * <p>The Spring Boot starters and the Quarkus extension create an
     * {@link AiEnvironment} per application instead, whose knobs no other
     * application reads. An installation is read by the process default
     * ({@link AiEnvironment#processDefault()}: code with no application, or
     * the static API while several applications run) and, for a knob its
     * init-params leave unset, by an application created from a plain
     * framework's init-params. While several installations are open, the
     * latest one is the one read, whole, and a warning names the earlier ones
     * it shadows. The returned handle removes the installation it belongs to,
     * and only that one: closing the latest makes the previous, still-open
     * installation the one read again. The settings ({@link #get()}) are not
     * rebuilt: settings built while the closed installation was read keep its
     * generation, prompt-cache-key and logprobs values until {@link #configure}
     * runs again, and the close logs a warning naming those knobs.</p>
     *
     * @param lookup the host's configuration, by property name; returns
     *               {@code null} for an unset property
     * @return the handle that uninstalls this host configuration
     * @deprecated a host creates its application's environment instead,
     *             {@link AiEnvironment#create(java.util.function.Function)} (or
     *             {@link AiEnvironment#create(org.atmosphere.cpr.AtmosphereConfig, java.util.function.Function)}
     *             once it has a framework), and closes it when it stops: its knobs are then that
     *             application's, and while it is open the process default reads them too, as it
     *             reads an installation. Kept for hosts that have not moved; not scheduled for
     *             removal in 4.x.
     */
    @Deprecated
    public static HostConfig installHostConfig(java.util.function.Function<String, String> lookup) {
        java.util.Objects.requireNonNull(lookup, "lookup");
        var values = new java.util.LinkedHashMap<String, String>();
        for (var knob : KNOBS) {
            var value = lookup.apply(knob.property());
            if (value != null && !value.isBlank()) {
                values.put(knob.property(), value.trim());
            }
        }
        return pushHostConfig(java.util.Map.copyOf(values), null);
    }

    /**
     * Push knob values onto the host-configuration stack the process default
     * reads. {@code owner} is the {@link AiEnvironment} the values belong to,
     * {@code null} for {@link #installHostConfig}.
     */
    static HostConfig pushHostConfig(java.util.Map<String, String> values, AiEnvironment owner) {
        var installed = new HostConfig(values, owner);
        int shadowed;
        HOST_CONFIG_LOCK.lock();
        try {
            shadowed = HOST_CONFIGS.size();
            HOST_CONFIGS.add(installed);
            hostConfig = installed;
        } finally {
            HOST_CONFIG_LOCK.unlock();
        }
        if (owner != null) {
            // Only the process default reads an environment's values here.
            AiEnvironment.processDefault().runtimes().reset();
            return installed;
        }
        AgentRuntimeResolver.reset();
        if (!values.isEmpty()) {
            logger.info("AI knobs from the host configuration: {}", values.keySet());
        }
        if (shadowed > 0) {
            logger.warn("{} other AI host configuration(s) still installed in this JVM: the knobs are "
                    + "JVM-wide, so every application now reads this one until it is closed", shadowed);
        }
        return installed;
    }

    /** The values of the host configuration installed last, empty when none is. */
    static java.util.Map<String, String> latestHostValues() {
        var host = hostConfig;
        return host != null ? host.values : java.util.Map.of();
    }

    /**
     * The values of the latest host configuration {@link #installHostConfig}
     * installed (one that belongs to no {@link AiEnvironment}), empty when none is.
     */
    static java.util.Map<String, String> latestStaticHostValues() {
        var host = hostConfig;
        if (host == null) {
            return java.util.Map.of();
        }
        if (host.owner == null) {
            return host.values;
        }
        HOST_CONFIG_LOCK.lock();
        try {
            for (int i = HOST_CONFIGS.size() - 1; i >= 0; i--) {
                var candidate = HOST_CONFIGS.get(i);
                if (candidate.owner == null) {
                    return candidate.values;
                }
            }
            return java.util.Map.of();
        } finally {
            HOST_CONFIG_LOCK.unlock();
        }
    }

    /**
     * Names, in a warning, the knobs the settings in use ({@link #get()}) do not
     * apply: settings built before the host configuration was installed (in
     * {@code main()}, a static initializer, a startup observer) keep the
     * generation, prompt-cache-key and logprobs values they were built with, so a value
     * set in the application's configuration would otherwise be silently
     * ignored (Correctness Invariant #5). A host calls it once it started.
     *
     * @return the knob property names not in effect, empty when the settings
     *         apply every knob or none are configured yet
     */
    public static java.util.List<String> reportKnobsNotInEffect() {
        return AiEnvironment.current().reportKnobsNotInEffect();
    }

    /**
     * Names, in a warning, the knobs the settings in use do not apply once a
     * later host configuration closed and an earlier one is read again: the
     * settings that host built keep its generation, prompt-cache-key and logprobs
     * values, so the application still running would otherwise send them
     * without a word (Correctness Invariant #5).
     */
    private static void reportKnobsNotInEffectAfterClose() {
        var processDefault = AiEnvironment.processDefault();
        var settings = processDefault.settings();
        if (settings == null) {
            return;
        }
        var notInEffect = processDefault.knobsNotInEffect(settings, processDefault.pinned());
        if (!notInEffect.isEmpty()) {
            logger.warn("An AI host configuration was closed and the previous one is read again, but the "
                    + "AI settings in use were built while the closed one was read and do not apply {}: "
                    + "rebuild them with AiConfig.configure, or set these knobs as -D system properties "
                    + "or LLM_* environment variables", notInEffect);
        }
    }

    /**
     * The knobs read when settings are built (prompt-cache-key, logprobs,
     * temperature, max-tokens, top-p, stop, allow-cleartext-api-key) whose current value differs from
     * the one {@code settings} carries: settings built before the host
     * configuration was installed, which do not apply it. The logprobs mode and
     * the cleartext-key opt-in are carried by the client, so they are compared
     * only when the settings' client is an {@link OpenAiCompatibleClient}.
     *
     * @param settings settings built by {@link #configure}
     * @return the differing knob property names, in {@link #knobs()} order
     */
    static java.util.List<String> knobsNotInEffect(LlmSettings settings) {
        return knobsNotInEffect(settings, GenerationParams.defaults());
    }

    /**
     * As {@link #knobsNotInEffect(LlmSettings)}, leaving out the generation
     * components {@code pinned} sets: the settings were built with those values
     * on purpose, over the knobs.
     */
    static java.util.List<String> knobsNotInEffect(LlmSettings settings, GenerationParams pinned) {
        return knobsNotInEffect(settings, pinned, AiEnvironment.current());
    }

    /** As {@link #knobsNotInEffect(LlmSettings, GenerationParams)}, against the knobs of {@code knobs}. */
    static java.util.List<String> knobsNotInEffect(LlmSettings settings, GenerationParams pinned,
                                                   AiEnvironment knobs) {
        var generation = overlay(knobs.resolveGenerationParams(), pinned);
        var baked = settings.generation();
        var differing = new java.util.ArrayList<String>();
        if (knobs.resolvePromptCacheKeyMode() != settings.promptCacheKeyMode()) {
            differing.add(PROMPT_CACHE_KEY_PROPERTY);
        }
        if (settings.client() instanceof OpenAiCompatibleClient client
                && knobs.resolveLogprobsMode() != client.logprobsMode()) {
            differing.add(LOGPROBS_PROPERTY);
        }
        if (!java.util.Objects.equals(generation.temperature(), baked.temperature())) {
            differing.add(TEMPERATURE_PROPERTY);
        }
        if (!java.util.Objects.equals(generation.maxTokens(), baked.maxTokens())) {
            differing.add(MAX_TOKENS_PROPERTY);
        }
        if (!java.util.Objects.equals(generation.topP(), baked.topP())) {
            differing.add(TOP_P_PROPERTY);
        }
        if (!java.util.Objects.equals(generation.stop(), baked.stop())) {
            differing.add(STOP_PROPERTY);
        }
        if (settings.client() instanceof OpenAiCompatibleClient client
                && knobs.resolveAllowCleartextApiKey() != client.allowsCleartextApiKey()) {
            differing.add(org.atmosphere.ai.llm.CleartextApiKeyPolicy.ALLOW_PROPERTY);
        }
        return java.util.List.copyOf(differing);
    }

    /**
     * Remove every installed host configuration. Test hook mirroring
     * {@link AgentRuntimeResolver#reset()}.
     */
    public static void resetHostConfig() {
        // Every open AiEnvironment too: an application a test left running
        // would otherwise be the one the static API reads for the rest of the JVM.
        AiEnvironment.closeAll();
        HOST_CONFIG_LOCK.lock();
        try {
            HOST_CONFIGS.clear();
            hostConfig = null;
        } finally {
            HOST_CONFIG_LOCK.unlock();
        }
        AgentRuntimeResolver.reset();
    }

    /**
     * Knob values a host installed with {@link #installHostConfig}. Closing it
     * uninstalls it, and the previous installation still open, if any, is read
     * again (settings already built are not rebuilt, see
     * {@link #installHostConfig}); closing it again does nothing.
     */
    public static final class HostConfig implements AutoCloseable {

        private final java.util.Map<String, String> values;
        private final AiEnvironment owner;

        private HostConfig(java.util.Map<String, String> values, AiEnvironment owner) {
            this.values = values;
            this.owner = owner;
        }

        /**
         * The knob values this installation carries.
         *
         * @return the non-blank values, by knob property name
         */
        public java.util.Map<String, String> values() {
            return values;
        }

        @Override
        public void close() {
            boolean wasRead;
            boolean previousReadAgain;
            HOST_CONFIG_LOCK.lock();
            try {
                if (!HOST_CONFIGS.remove(this)) {
                    return;
                }
                wasRead = hostConfig == this;
                hostConfig = HOST_CONFIGS.isEmpty() ? null : HOST_CONFIGS.getLast();
                previousReadAgain = wasRead && hostConfig != null;
            } finally {
                HOST_CONFIG_LOCK.unlock();
            }
            if (wasRead && owner != null) {
                AiEnvironment.processDefault().runtimes().reset();
            } else if (wasRead || owner == null) {
                // Environments created from init-params also read a host
                // configuration installHostConfig installed.
                AgentRuntimeResolver.reset();
            }
            // When the last one closes, the application is stopping: nothing to warn.
            if (previousReadAgain) {
                reportKnobsNotInEffectAfterClose();
            }
        }
    }

    /**
     * The reattach grace named by the {@code atmosphere.ai.reattach.grace}
     * system property, falling back to the {@code LLM_REATTACH_GRACE}
     * environment variable, then to {@link #DEFAULT_REATTACH_GRACE}; the
     * sysprop wins, mirroring {@link #resolvePromptCacheKeyMode()}. A malformed
     * or negative value is logged and ignored (the default applies), never
     * thrown (Correctness Invariant #4). Read on every call.
     *
     * @return the grace, {@link java.time.Duration#ZERO} when disabled, never {@code null}
     * @deprecated reads {@link AiEnvironment#current()}, which, with several applications
     *             in the JVM and a thread bound to none, is the process default. Read the
     *             application you hold: {@code AiEnvironment.of(config).resolveReattachGrace()}; with no
     *             application, {@code AiEnvironment.current().resolveReattachGrace()} reads exactly what this
     *             method does. Kept for code that runs with no framework; not scheduled
     *             for removal.
     */
    @Deprecated
    public static java.time.Duration resolveReattachGrace() {
        return AiEnvironment.current().resolveReattachGrace();
    }

    /**
     * Whether the application lets an API key go over plain {@code http} to a
     * host that is not loopback ({@link org.atmosphere.ai.llm.CleartextApiKeyPolicy}):
     * only {@code true} opts in.
     */
    static boolean allowCleartextApiKey(java.util.Map<String, String> host) {
        return org.atmosphere.ai.llm.CleartextApiKeyPolicy.optedIn(rawKnob(
                org.atmosphere.ai.llm.CleartextApiKeyPolicy.ALLOW_PROPERTY,
                org.atmosphere.ai.llm.CleartextApiKeyPolicy.ALLOW_ENV, host));
    }

    static java.time.Duration reattachGrace(java.util.Map<String, String> host) {
        var raw = rawKnob(REATTACH_GRACE_PROPERTY, REATTACH_GRACE_ENV, host);
        if (raw == null) {
            return DEFAULT_REATTACH_GRACE;
        }
        var parsed = parseDuration(raw);
        if (parsed == null || parsed.isNegative()) {
            logger.warn("Ignoring malformed reattach grace '{}' (expected e.g. 30s, 500ms, PT30S "
                    + "or a number of seconds); using {}", raw, DEFAULT_REATTACH_GRACE);
            return DEFAULT_REATTACH_GRACE;
        }
        return parsed;
    }

    static java.time.Duration trackingIdIdle(java.util.Map<String, String> host) {
        var raw = rawKnob(TRACKING_ID_IDLE_PROPERTY, TRACKING_ID_IDLE_ENV, host);
        if (raw == null) {
            return DEFAULT_TRACKING_ID_IDLE;
        }
        var parsed = parseDuration(raw);
        if (parsed == null || parsed.isNegative() || parsed.isZero()) {
            logger.warn("Ignoring malformed tracking id idle period '{}' (expected e.g. 10m, 600s, PT10M "
                    + "or a number of seconds, above zero); using {}", raw, DEFAULT_TRACKING_ID_IDLE);
            return DEFAULT_TRACKING_ID_IDLE;
        }
        return parsed;
    }

    static java.time.Duration streamIdleTimeout(java.util.Map<String, String> host) {
        var raw = rawKnob(STREAM_IDLE_TIMEOUT_PROPERTY, STREAM_IDLE_TIMEOUT_ENV, host);
        if (raw == null) {
            return DEFAULT_STREAM_IDLE_TIMEOUT;
        }
        var parsed = parseDuration(raw);
        if (parsed == null || parsed.isNegative()) {
            logger.warn("Ignoring malformed stream idle timeout '{}' (expected e.g. 5m, 90s, PT5M "
                    + "or a number of seconds); using {}", raw, DEFAULT_STREAM_IDLE_TIMEOUT);
            return DEFAULT_STREAM_IDLE_TIMEOUT;
        }
        return parsed;
    }

    /** ISO-8601, {@code <n>ms|s|m|h|d}, or a bare number of seconds; null when unparseable. */
    static java.time.Duration parseDuration(String raw) {
        var value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        try {
            if (value.startsWith("p") || value.startsWith("-p")) {
                return java.time.Duration.parse(value.toUpperCase(java.util.Locale.ROOT));
            }
            if (value.endsWith("ms")) {
                return java.time.Duration.ofMillis(Long.parseLong(value.substring(0, value.length() - 2).trim()));
            }
            var amount = value.isEmpty() ? value : value.substring(0, value.length() - 1).trim();
            return switch (value.isEmpty() ? ' ' : value.charAt(value.length() - 1)) {
                case 's' -> java.time.Duration.ofSeconds(Long.parseLong(amount));
                case 'm' -> java.time.Duration.ofMinutes(Long.parseLong(amount));
                case 'h' -> java.time.Duration.ofHours(Long.parseLong(amount));
                case 'd' -> java.time.Duration.ofDays(Long.parseLong(amount));
                default -> java.time.Duration.ofSeconds(Long.parseLong(value));
            };
        } catch (java.time.format.DateTimeParseException | ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    /**
     * One knob's value, trimmed: the JVM system property, then the environment
     * variable, then {@code host} (the host-configuration layer of the
     * environment reading it); {@code null} when none sets it.
     */
    static String rawKnob(String property, String env, java.util.Map<String, String> host) {
        var raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(env);
        }
        if (raw == null || raw.isBlank()) {
            raw = host != null ? host.get(property) : null;
        }
        return (raw != null && !raw.isBlank()) ? raw.trim() : null;
    }

    private static Double parseDoubleKnob(String property, String env, String label,
                                          java.util.Map<String, String> host) {
        return parseDouble(rawKnob(property, env, host), label);
    }

    private static Double parseDouble(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        raw = raw.trim();
        try {
            return Double.valueOf(raw);
        } catch (NumberFormatException ex) {
            logger.warn("Ignoring malformed {} value '{}' (expected a number)", label, raw);
            return null;
        }
    }

    private static Integer parseIntKnob(String property, String env, String label,
                                        java.util.Map<String, String> host) {
        return parseInt(rawKnob(property, env, host), label);
    }

    private static Integer parseInt(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        raw = raw.trim();
        try {
            return Integer.valueOf(raw);
        } catch (NumberFormatException ex) {
            logger.warn("Ignoring malformed {} value '{}' (expected an integer)", label, raw);
            return null;
        }
    }

    private static java.util.List<String> parseStopKnob(String property, String env,
                                                        java.util.Map<String, String> host) {
        return parseStop(rawKnob(property, env, host));
    }

    private static java.util.List<String> parseStop(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        // Comma-separated; GenerationParams' canonical constructor strips blank
        // entries and collapses an empty result to unset.
        var parts = new java.util.ArrayList<String>();
        for (var token : raw.split(",", -1)) {
            var trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                parts.add(trimmed);
            }
        }
        return parts.isEmpty() ? null : parts;
    }

    /**
     * Parse generation values given as text (a workspace {@code RUNTIME.md},
     * say) with the parsing the generation knobs use: a malformed number is
     * logged and left unset, never thrown (Correctness Invariant #4), and
     * {@link GenerationParams} clamps out-of-range values. {@code null} or blank
     * arguments stay unset.
     *
     * @param temperature the temperature, e.g. {@code 0.2}
     * @param maxTokens   the max-tokens, e.g. {@code 512}
     * @param topP        the top-p, e.g. {@code 0.9}
     * @param stop        comma-separated stop sequences
     * @return the parsed values, never {@code null}
     */
    public static GenerationParams parseGenerationParams(String temperature, String maxTokens,
                                                         String topP, String stop) {
        return new GenerationParams(parseDouble(temperature, "temperature"),
                parseInt(maxTokens, "max-tokens"), parseDouble(topP, "top-p"), parseStop(stop));
    }

    /** {@code base} with each component {@code pinned} sets replaced by the pinned value. */
    private static GenerationParams overlay(GenerationParams base, GenerationParams pinned) {
        if (pinned == null || !pinned.hasAny()) {
            return base;
        }
        return new GenerationParams(
                pinned.temperature() != null ? pinned.temperature() : base.temperature(),
                pinned.maxTokens() != null ? pinned.maxTokens() : base.maxTokens(),
                pinned.topP() != null ? pinned.topP() : base.topP(),
                pinned.stop() != null ? pinned.stop() : base.stop());
    }

    /**
     * Configure from environment variables ({@code LLM_MODE}, {@code LLM_MODEL},
     * {@code LLM_API_KEY}/{@code OPENAI_API_KEY}/{@code GEMINI_API_KEY}, {@code LLM_BASE_URL}).
     * The result replaces the JVM-wide settings ({@link #get()}), like
     * {@link #configure}. Framework code that only needs settings when none are
     * configured uses {@link #getOrConfigureFromEnvironment()} (never replaces)
     * or {@link #settingsFromEnvironment()} (never publishes) instead.
     *
     * @return the resolved settings
     */
    public static LlmSettings fromEnvironment() {
        var mode = env("LLM_MODE", DEFAULT_MODE);
        var model = env("LLM_MODEL", DEFAULT_MODEL);
        var apiKey = env("LLM_API_KEY", env("OPENAI_API_KEY", env("GEMINI_API_KEY", "")));
        var baseUrl = env("LLM_BASE_URL", "");
        return configure(mode, model, apiKey, baseUrl.isBlank() ? null : baseUrl);
    }

    /**
     * Build settings from the environment variables {@link #fromEnvironment()}
     * reads, for the caller only: the JVM-wide settings ({@link #get()}) are
     * left as they are. For a request-time fallback, which must read the
     * settings, never write them.
     *
     * @return settings built from the environment, never {@code null}
     */
    public static LlmSettings settingsFromEnvironment() {
        return buildFromEnvironment(AiEnvironment.current());
    }

    /** Settings built from the {@code LLM_*} environment variables with the knobs of {@code knobs}. */
    static LlmSettings buildFromEnvironment(AiEnvironment knobs) {
        var baseUrl = env("LLM_BASE_URL", "");
        return buildSettings(env("LLM_MODE", DEFAULT_MODE), env("LLM_MODEL", DEFAULT_MODEL),
                env("LLM_API_KEY", env("OPENAI_API_KEY", env("GEMINI_API_KEY", ""))),
                baseUrl.isBlank() ? null : baseUrl, GenerationParams.defaults(), knobs);
    }

    /**
     * The settings in effect ({@link #get()}), or, when none are configured,
     * settings built from the environment ({@link #fromEnvironment()}): the
     * process default publishes them as its own, an application keeps them as
     * its own ({@link AiEnvironment#settingsOrEnvironment()}). The check and
     * the publication are one atomic step, so this never replaces settings
     * another caller configured meanwhile, and concurrent callers all get the
     * one instance published.
     *
     * @return the settings in effect, never {@code null}
     */
    public static LlmSettings getOrConfigureFromEnvironment() {
        return AiEnvironment.current().settingsOrEnvironment();
    }

    /**
     * Auto-detect the base URL from mode and model name.
     *
     * @param mode        {@code remote} or {@code local}
     * @param explicitUrl an explicit URL override (may be null/blank)
     * @param model       the model name for provider auto-detection
     * @return the resolved base URL
     */
    public static String resolveBaseUrl(String mode, String explicitUrl, String model) {
        if (explicitUrl != null && !explicitUrl.isBlank()) {
            warnIfLocalModeOverridden(mode, explicitUrl);
            return explicitUrl;
        }

        if ("local".equalsIgnoreCase(mode)) {
            return OLLAMA_ENDPOINT;
        }

        // Auto-detect from model name for remote mode
        if (model != null && (model.startsWith("gpt-") || model.startsWith("o1") || model.startsWith("o3"))) {
            return OPENAI_ENDPOINT;
        }
        // Default to Gemini for remote mode
        return GEMINI_ENDPOINT;
    }

    /**
     * Whether {@code llm.mode=local} is overridden by an explicit base URL that
     * does not point at this machine. An explicit URL out-ranks the mode, so an
     * inherited {@code LLM_BASE_URL} (a shell profile exporting a hosted
     * endpoint) silently sends a "local" run's prompts to that remote provider.
     *
     * @param mode        the configured mode
     * @param explicitUrl the explicit base URL, may be null/blank
     * @return {@code true} when the mode is local and the URL's host is not a
     *         loopback (or Docker host-gateway) name
     */
    public static boolean isLocalModeOverridden(String mode, String explicitUrl) {
        if (!"local".equalsIgnoreCase(mode) || explicitUrl == null || explicitUrl.isBlank()) {
            return false;
        }
        String host;
        try {
            host = java.net.URI.create(explicitUrl.trim()).getHost();
        } catch (IllegalArgumentException e) {
            logger.debug("Base URL '{}' is not a URI; local-mode check skipped", explicitUrl, e);
            return false;
        }
        if (host == null) {
            return false;
        }
        var name = host.toLowerCase(java.util.Locale.ROOT);
        return !(name.equals("localhost") || name.startsWith("127.") || name.equals("[::1]")
                || name.equals("::1") || name.equals("host.docker.internal"));
    }

    /**
     * Log a WARN when {@link #isLocalModeOverridden} — the endpoint a run
     * actually calls must not contradict the mode it was started in without
     * saying so (Runtime Truth).
     *
     * @param mode        the configured mode
     * @param explicitUrl the explicit base URL that wins over the mode
     */
    public static void warnIfLocalModeOverridden(String mode, String explicitUrl) {
        if (isLocalModeOverridden(mode, explicitUrl)) {
            logger.warn("llm.mode=local, but the explicit base URL {} is not on this machine: "
                    + "prompts go to that remote endpoint, not to a local backend. Unset "
                    + "LLM_BASE_URL (or the runtime's base-url property) to use the local backend.",
                    explicitUrl);
        }
    }

    private static String env(String key, String defaultValue) {
        var val = System.getenv(key);
        return (val != null && !val.isBlank()) ? val : defaultValue;
    }
}
