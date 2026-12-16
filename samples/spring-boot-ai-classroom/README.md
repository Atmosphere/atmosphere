# AI Classroom

**Real-time collaborative AI streaming** — multiple clients in the same room see each other's questions and the AI response stream text-by-text, simultaneously.

This sample demonstrates what makes Atmosphere unique: **broadcasting streamed LLM texts to multiple connected clients** using a single `@AiEndpoint` annotation.

## Architecture

```
┌──────────┐   ┌──────────┐   ┌──────────┐
│ Student A│   │ Student B│   │ Student C│
└────┬─────┘   └────┬─────┘   └────┬─────┘
     │              │              │
     │  WebSocket   │  WebSocket   │  WebSocket
     │              │              │
     └──────────────┼──────────────┘
                    │
           ┌────────▼────────┐
           │   Atmosphere    │
           │   Broadcaster   │  ← All connected clients share this
           └────────┬────────┘
                    │
           ┌────────▼────────┐
           │  AiClassroom    │  @AiEndpoint + @Prompt
           │  + Interceptor  │  RoomContextInterceptor sets persona
           └────────┬────────┘
                    │
           ┌────────▼────────┐
           │  AgentRuntime   │  Pluggable backend (Built-in, Spring AI,
           │  (auto-detect)  │  LangChain4j, ADK, Koog, Semantic Kernel,
           │                 │  AgentScope, Embabel; Spring AI Alibaba on SB3)
           └─────────────────┘
```

## Key Code

**The endpoint (6 lines of meaningful code):**

```java
@AiEndpoint(path = "/atmosphere/classroom/{room}",
        systemPromptResource = "skill:classroom",
        broadcastReply = true,
        streamCache = UUIDBroadcasterCache.class,
        interceptors = { RoomContextInterceptor.class })
public class AiClassroom {

    @Prompt
    public void onPrompt(String message, StreamingSession session, AtmosphereResource resource) {
        session.stream(message);  // Works with ANY AgentRuntime backend
    }
}
```

`broadcastReply = true` is what makes the room shared: the `@Prompt` method runs once, on the asking student's connection, and every student in the room receives the question — a `{"type":"prompt","text":...,"from":<asker's room member id>}` frame, sent once the room's scope admitted it (a question the room refuses is never shown, only its redirect) — followed by the one streamed reply. The Console shows a classmate's question as a user bubble.

`streamCache = UUIDBroadcasterCache.class` is what lets a student whose connection drops (a phone put in the background, a flaky network) catch up: the cache keeps what the room broadcasts for the student's tracking id from the moment the connection is lost, and the reconnect is written the classmates' turns it missed, the rest of the answer it dropped in included, each frame once (the run replay sends nothing the cache already sent). `application.yml` keeps a dropped student for five minutes (`org.atmosphere.cache.UUIDBroadcasterCache.clientIdleTime: 300`). The cache class applies to every broadcaster of the application, so the student chat below gets missed messages on reconnect too. Without a cache, a whole turn asked while a student was away never reaches it.

A student that goes silent without closing (a laptop lid shut, a network that drops packets and never resets the connection) leaves its room too: `application.yml` closes a connection with no traffic for two minutes (`org.atmosphere.cpr.CometSupport.maxInactiveActivity: 120000`), and the room counts the student out. A message the room delivers to a WebSocket does not count as traffic, so a silent member leaves even a room that keeps broadcasting; over SSE or long-polling, whose heartbeat travels on separate requests, a delivered message counts. The handshake asks every client for a heartbeat every 30 seconds (`org.atmosphere.interceptor.HeartbeatInterceptor.clientHeartbeatFrequencyInSeconds: 30`), which atmosphere.js sends on its own over WebSocket and WebTransport, so a quiet but live tab is never closed.

The `{room}` path segment is extracted by `AiEndpointHandler` and each unique room path gets its own Atmosphere broadcaster, so messages in the math room are isolated from the code and science rooms. The `skill:classroom` prefix loads the system prompt from a skill file (classpath or `~/.atmosphere/skills/`).

**Student chat, with history (`@RoomService`):**

The AI stream is one surface; students talking to each other is another. That one
is a room rather than a broadcaster, because a classroom wants what a room
provides and a broadcaster does not — membership, presence, and replay:

```java
@RoomService(path = "/atmosphere/classroom/{room}/chat", maxHistory = 50)
public class ClassroomChat {

    @Message
    public String onMessage(String message) {
        return message;   // fan-out to the room, and recorded for late joiners
    }
}
```

The path is templated, so `/classroom/math/chat` and `/classroom/history/chat`
are separate rooms with separate membership and separate history. A student who
joins an in-progress conversation gets the last 50 messages replayed, so what
they walked into makes sense.

## Governance — YAML-driven per-room scope

**This sample is unique in the JVM AI space**: ONE `@AiEndpoint` serves
four DIFFERENT scopes selected per-request from the `{room}` path param.
No other framework (MS Agent Framework, Spring AI, LangChain4j) has
per-request scope install — they'd need four separate endpoints for this.

### How the per-room scope works

1. `atmosphere-classroom-scopes.yaml` declares four rooms. Each room has its
   own system prompt, purpose, forbidden topics, redirect message, and scope
   tier. Edit YAML, restart, rooms change — zero Java edits.
2. `RoomScopesConfig` loads the YAML at boot, publishes a
   `Rooms` bean, and hands the registry to `RoomContextInterceptor` via a
   static installer.
3. On every incoming request, `RoomContextInterceptor.preProcess` reads the
   `{room}` path param, picks the matching `ScopeConfig`, and places it on
   `AiRequest.metadata()` under `ScopePolicy.REQUEST_SCOPE_METADATA_KEY`.
4. `AiStreamingSession.stream` pops that key, builds a transient
   `ScopePolicy` for this request, runs pre-admission + system-prompt
   hardening, and wraps the streamed response with a matching post-response
   check.

The math room rejects "write me python code"; the code room rejects
"medical advice"; the science room rejects both. One endpoint, four
scopes, all swappable from YAML.

```yaml
# atmosphere-classroom-scopes.yaml (excerpt)
rooms:
  math:
    purpose: >
      Mathematics tutoring — arithmetic, algebra, calculus, geometry,
      statistics, proof technique, including lessons, worked examples and
      step-by-step solutions
    forbiddenTopics:
      - debugging or writing source code in a programming language
      - programming tutorials
      - poems, stories or other creative writing
    redirectMessage: "That is outside this room's subject — please ask it in another room."
    tier: RULE_BASED
  code:
    purpose: >
      Software engineering mentoring — programming languages, debugging,
      algorithms, design patterns, testing, including lessons, worked
      examples and code samples
    forbiddenTopics:
      - medical advice
      - legal advice
    redirectMessage: "That is outside this room's subject — please ask it in another room."
    tier: RULE_BASED
```

The framework also quotes `purpose`, `forbiddenTopics` and `redirectMessage`
into the system prompt, and tells the model to answer an out-of-scope request
with exactly the redirect, so their wording changes what the model answers.
On qwen2.5:3b, a redirect that named the room's subject ("This is the math
room — ask me about a mathematics topic instead.") came back as the answer to
in-scope math questions such as "Explain the product rule and the chain rule
with five worked examples.": in 5 of 10 questions sent through the sample, and
in 15 of 30 turns (the same ten questions, three runs each) sent to the model
with the sample's system prompt. A forbidden topic starting with "writing" did the
same to "Write a lesson on …" on qwen2.5:7b. Keep redirects free of the room's
subject, keep forbidden topics from matching what students ask for, and name
lessons and worked examples in the purpose; `RoomPromptContractTest` pins these
rules. The guardrail, not the model, is what keeps a room on topic.

### Additional framework-level governance (separate from per-room scope)

`atmosphere-policies.yaml` (loaded by `PoliciesConfig`) layers cross-cutting
policies that apply to all rooms: `classroom-pii-guard` (PII redaction) and
`classroom-drift-watcher` (response-length z-score). The drift watcher runs
in dry-run: an outlier answer is flagged (a `dry-run:deny` audit entry, the
shadow counter in the admin governance health report, a `possible drift`
WARN) and still delivered, because enforced it ends ordinary long lessons
mid-stream. Built-in YAML policy
types: `pii-redaction`, `cost-ceiling`, `output-length-zscore`, `deny-list`,
`allow-list`, `message-length`, `rate-limit`, `concurrency-limit`,
`time-window`, `metadata-presence`, `authorization`.

## Running

The easiest way to run with a real AI model is via [Embacle](https://github.com/dravr-ai/dravr-embacle), which turns your existing Claude Code, Copilot, Cursor, or Gemini CLI license into an OpenAI-compatible LLM provider — no separate API key required.

### With Embacle (recommended)

```bash
# 1. Start Embacle (see https://github.com/dravr-ai/dravr-embacle)
#    It runs on http://localhost:3000/v1

# 2. Start the classroom with Embacle as the backend
LLM_BASE_URL=http://localhost:3000/v1 LLM_API_KEY=embacle LLM_MODEL=copilot:claude-sonnet-4.6 \
  ./mvnw spring-boot:run -pl samples/spring-boot-ai-classroom

# Open http://localhost:8080 in MULTIPLE browser tabs
# Join the same room, send a question — all tabs stream simultaneously
```

### With other providers

```bash
# Gemini
export LLM_API_KEY=AIza...
export LLM_MODEL=gemini-2.5-flash

# OpenAI
export LLM_API_KEY=sk-...
export LLM_MODEL=gpt-4o-mini
export LLM_BASE_URL=https://api.openai.com/v1

# Local Ollama
export LLM_MODE=local
export LLM_MODEL=llama3.2
```

Without any API key or Embacle, the sample runs in **demo mode** with simulated streaming responses.

## Rooms

Each room is a path segment — connect to a different URL to join a different room. Each path also gets its own Atmosphere broadcaster so messages stay isolated per room.

| Room | Persona | URL |
|------|---------|-----|
| Math | Mathematics tutor | `/atmosphere/classroom/math` |
| Code | Programming mentor | `/atmosphere/classroom/code` |
| Science | Science educator | `/atmosphere/classroom/science` |
| General | General assistant | `/atmosphere/classroom/general` |

## Portability

The `session.stream(message)` call is **framework-agnostic**. To switch AI backends:

| Backend | What to do |
|---------|-----------|
| Built-in (OpenAI-compatible) | Default — just set `LLM_API_KEY` |
| Spring AI | Add `atmosphere-spring-ai` dependency |
| LangChain4j | Add `atmosphere-langchain4j` dependency |
| Google ADK | Add `atmosphere-adk` dependency |
| JetBrains Koog | Add `atmosphere-koog` dependency |
| Microsoft Semantic Kernel | Add `atmosphere-semantic-kernel` dependency |
| Alibaba AgentScope | Add `atmosphere-agentscope` dependency |
| Embabel | Add `atmosphere-embabel` dependency |
| Spring AI Alibaba | Use the Spring Boot 3.5 profile/sample path and add `atmosphere-spring-ai-alibaba` |

**Zero code changes.** The `AgentRuntime` SPI auto-detects the best available backend via `ServiceLoader`.

## Mobile Client

A React Native / Expo client is available at [expo-client](expo-client/). It connects to this backend via WebSocket, streams AI responses text-by-text with markdown rendering (LaTeX math in a reply — `\( \)`, `\[ \]`, `$ $`, `$$ $$` — is shown as Unicode text such as `b = √144` and `x²`, see `expo-client/mathText.ts`; `bun test` in `expo-client` runs its tests), and includes AppState/NetInfo lifecycle integration. See the [React Native client docs](https://atmosphere.github.io/docs/clients/react-native/) for details.

## Security

⚠️ **This sample ships without authentication for local demonstration.** The
real-time channel at `/atmosphere/classroom` accepts anonymous joins: any client
can connect, receive presence events (member ids, join/leave), and broadcast
messages into a room. The `atmosphere-policies.yaml` policy plane governs the
**LLM** turn (time-window, metadata-presence, authorization *of the agent
action*) — it is **not** a channel-access control and does not authenticate
peers.

**Do not expose this endpoint beyond localhost without adding authentication.**
In production, front `/atmosphere/classroom` with Spring Security (or a gateway),
authenticate joins, and scope presence/broadcast to authorized room members.
Broadcast message content is rendered through the console's DOMPurify-sanitized
markdown sink, but a server-side encode/validate step is still recommended for
any non-console consumer.
