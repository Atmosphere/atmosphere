# Migrating to Atmosphere 4.0

This guide covers upgrading from Atmosphere 2.x or 3.x to Atmosphere 4.0. It is
organized by topic so you can jump to the sections relevant to your application.

Already on 4.0? Go to
[Upgrading from an earlier 4.0 release](#upgrading-from-an-earlier-40-release).

---

## Table of Contents

- [Upgrading from an earlier 4.0 release](#upgrading-from-an-earlier-40-release)

1. [Prerequisites](#1-prerequisites)
2. [Dependency Changes](#2-dependency-changes)
3. [Package Renames (javax to jakarta)](#3-package-renames-javax-to-jakarta)
4. [Configuration Changes](#4-configuration-changes)
5. [Server-Side API Changes](#5-server-side-api-changes)
6. [Client Library Migration (atmosphere.js)](#6-client-library-migration-atmospherejs)
7. [Server Container Requirements](#7-server-container-requirements)
8. [New Features in 4.0](#8-new-features-in-40)
9. [Testing](#9-testing)
10. [Troubleshooting](#10-troubleshooting)

---

## Upgrading from an earlier 4.0 release

### To 4.0.86, from 4.0.85

- **A `GovernancePolicy` registered in `META-INF/services` applies everywhere.**
  `PolicyAdmissionGate`, which also decides on tool calls, and the governance admin
  routes ignored it; the endpoints, agents and coordinators enforced it. An
  application has one instance of it: a rate or concurrency limit now counts over
  the whole application, as one declared as a Spring bean does, rather than for each
  endpoint, and a rate limit also counts tool calls and admin checks. One that
  cannot be created no longer hides those registered after it.
- **Two policies with the same name** count as one for `PolicyAdmissionGate` and the
  admin routes, as they do for the endpoints: the first applies, one registered as a
  service before one that is published.
- **`ConcurrencyLimitPolicy` counts turns, and gives each slot back once.** A turn that
  failed, was cancelled or was denied by another policy kept its slot until a restart,
  and a long reply freed the slot of another turn. A tool call, a dispatch to another
  agent and a subtask no longer take one; a call to an `@AgentSkill` method takes one
  while the method runs. Remove a hook of yours that calls
  `ConcurrencyLimitPolicy.release(subject)` when a session of an endpoint ends: it
  would free the slot of another turn. An agent that a tool calls for the same user
  is a turn as well, so leave room for it in the limit.
- **A policy of yours that holds something for a turn** registers how to give it back
  with `PolicyContext.admission().onEnd(...)`; `admission()` is `null` for a caller
  that runs the response phase once per turn instead. A policy that wraps another
  passes it the context, or `context.withRequest(...)`; with a new `PolicyContext`,
  what the other holds is given back too early or never.
- **`PolicyContext` has a fourth component**, `admission`. The constructor with three
  is still there; a record pattern on it needs the fourth.
- **`AuthInterceptor` without a `TokenValidator` rejects every request**, with an
  error in the log. It let every request through. Set
  `org.atmosphere.auth.tokenValidator`, pass a validator to its constructor, or
  remove the interceptor.
- **A request whose `AtmosphereInterceptor` throws is refused.** The exception was logged
  and the request went on to the next interceptor and the handler, as if the one that
  failed had accepted it. Now an HTTP request is answered `500` and is not suspended, a
  WebSocket being opened is closed, and a WebSocket message is dropped while its
  connection stays open. This applies to `inspect`, whatever it throws, and cannot be
  turned off: catch in your interceptor what must not refuse a request, such as an
  optional service that is down. `postInspect` is called on the interceptors that ran
  before the one that threw, with the request attribute
  `FrameworkConfig.REJECTED_REQUEST` set: one that acts on what the request carries must
  check it. An exception in `postInspect` is only logged, as before.
- **With `org.atmosphere.cpr.removeSessionTimeout`, a session times out again once its
  requests end.** Its timeout came back after a connection was closed or cancelled, but
  not after a long-polling request was answered: such a session never expired. Tomcat
  counts the time from the session's last request, so a session whose WebSocket was open
  for longer than the timeout is over when it closes, as before.
- **Rooms work over SSE, streaming and long-polling.** A client that joined with a
  `POST` was dropped at the first message. What the room protocol answers (`join_ack`,
  history, errors) now comes on the client's connection, as over a WebSocket, and no
  longer in the reply to the `POST`; a client with no connection still gets it there,
  as `application/json`. With atmosphere.js, set `enableProtocol` and
  `trackMessageLength` on these transports: the first tells the server who joins, the
  second lets the client tell apart messages that come together.
- **A long-polling client stays in its rooms between two polls**, for as long, and with
  as many messages kept, as `org.atmosphere.cache.UUIDBroadcasterCache.clientIdleTime`
  (60 seconds) and `maxPerClient` (1000) say, up to 4 MiB. At most 10,000 such clients
  can be in a room at the same time, one more gets an error when it joins:
  `org.atmosphere.room.protocol.maxLongPollingMembers` changes that. In a presence
  event the `AtmosphereResource` of such a client is not one of its polls. It has the
  headers, parameters and addresses of the request it joined with, but not its
  attributes or session, and what is written to its response goes nowhere: use the room.
- **A client in several broadcasters gets every message.** One that was in several, such
  as its endpoint's and a room's, could lose messages or be dropped when they wrote
  together over SSE, streaming or long-polling. A handler's `onStateChange` is now given
  an event of its own for each delivery: compare `event.getResource()`, not the event
  itself, with one kept from an earlier call.
- **`resume()` lets a long-polling request finish its answer.** Called while another
  thread writes the answer, it takes effect once that is written; the answer was cut
  short. A heartbeat that is due, or `IdleResourceInterceptor`, leaves such a request
  alone. `close()`, `cancel()`, the timeout of `suspend` and another request of the same
  client still end it at once.
- **An `AsyncIOInterceptor` must not wait for a broadcast to the connection it is
  writing to**: an HTTP connection is written to by one thread at a time, so it would
  wait forever.
- **On a streaming or long-polling connection of an application that uses the room
  protocol, text is sent as UTF-8** unless its content type names a charset. The
  container's default, ISO-8859-1, turned other characters into `?`.
- **`AtmosphereRooms` of atmosphere.js speaks the server's room protocol.** It named the
  member and the target of a direct message as the server does not read them, and ignored
  its answers: members had no identity, and the `joined`, `join`, `leave` and `message`
  handlers were not called for what `RoomProtocolInterceptor` sends. They are now, and
  `error` is called when the server refuses. The server also understands the older clients.
- **A direct message reaches every connection of its target**, such as two tabs that
  joined with the same member id. One of them, in no defined order, got it.
- **`@RoomAuth` applies on a `@ManagedService`**, and on a handler registered after
  the interceptor or that inherits it, where it was ignored. When handlers declare different
  authorizers, all of them have to agree; one of them, in no defined order, decided
  before. One that cannot be created refuses every room operation instead of
  allowing it.
- **A typing notice needs the right to `BROADCAST`** from your `RoomAuthorizer`, and
  a leave from a client that is not in the room is ignored.
- **gRPC clients send a token when the application authenticates.** The
  `AuthInterceptor` of an application now decides on its gRPC calls too: send the
  token in the `X-Atmosphere-Auth` metadata, or as `Authorization: Bearer`. A call
  without a valid one fails with `UNAUTHENTICATED`. If your gRPC server
  authenticates its calls in another way, build it with `authenticate(false)`.
  Without an `AuthInterceptor` calls are served as before; a gRPC server that has
  no `ServerInterceptor` either logs a warning when it starts, unless it is built
  with `authenticate(false)`.
- **A gRPC server of your own** adds `service.definition()` rather than the
  `AtmosphereGrpcService` itself, or creates it with
  `new AtmosphereGrpcService(processor, false)` to authenticate the calls itself.
- **wAsync sends the headers of a request over gRPC**, as call metadata, and uses
  TLS for an `https`, `wss` or `grpcs` address. It ignored the headers before, and
  never used TLS: use `http` for a gRPC server that has none.
- **atmosphere.js gives up on a server that accepts each WebSocket and closes it.** The
  reconnect count starts again when a connection delivered a message or stayed open for
  10 seconds, no longer as soon as it opens. The delay between attempts then grows, and
  `failureToReconnect` is called after `maxReconnectOnClose` attempts, where the client
  went on for ever.
- **The MCP endpoint of an agent or a coordinator no longer lists its file, plan and
  `delegate_task` tools.** They work on what a turn holds, so every call from an MCP
  client failed. A `ToolExecutor` of yours that needs a turn returns `true` from
  `needsTurn()` to be left out as well; for `@AiTool` methods, their class implements
  `TurnTool`.
- **`/api/admin/metrics` answers with the application's metrics.** It always said that
  Micrometer was not on the classpath. On Spring Boot it reads the `MeterRegistry` bean,
  the primary one when there are several, and none if none is primary; on Quarkus, Micrometer's global registry.
  Until a registry backend is added, it answers only that there is none, not zeros.
  `rooms`, `cache` and `backpressure` are there only when the application has
  `AtmosphereMetrics` instrument them: nothing does by default.
- **Text that is not ASCII arrives whole over long-polling and streaming.** An AI reply or
  a broadcast with an accent lost its characters, and over long-polling atmosphere.js
  never delivered it. A client that asks for message lengths, as atmosphere.js does, is now
  answered in UTF-8, and the `Content-Type` says so, unless the application names a charset.
- **`atmosphere.mcp-sandbox-origin` applies on Spring Boot 3**, where it was ignored: the
  Console loads MCP Apps from that origin, and its Content-Security-Policy allows it. The
  origin has to serve `/atmosphere/console/sandbox.html`.
- **On Spring Boot 3, an A2A agent's card is served** at `/.well-known/agent-card.json` and
  `/.well-known/agent.json`, as on Spring Boot 4: they answered `404`. And
  `atmosphere-channels` starts there, where a configured channel stopped the application
  for want of a Jackson 3 `ObjectMapper` bean.

### To 4.0.85, from 4.0.84

- **A request whose token cannot be read is rejected.** With `AuthInterceptor`,
  a request whose query string or form the server cannot decode is answered 401,
  as one without a token is, or its WebSocket is closed. A request that sends its
  token in the `X-Atmosphere-Auth` header is not affected.

### To 4.0.84, from 4.0.83

Most applications upgrade by changing the version. The items under
[Check these first](#check-these-first) can stop a request, a build or a stored
history that worked on 4.0.83. The tables after it list the other changes.
"Spring Boot" without a number means both starters, and "Quarkus" both extension
lines.

#### Check these first

**Connections and identity**

- **One user per tracking id.** While a connection authenticated as a user is
  live, a request that names its `X-Atmosphere-tracking-id` must be authenticated
  as the same user. Any other one, an unauthenticated one included, is answered
  403, or its WebSocket is closed. Send the same credentials on every request of
  a connection, its POSTs and close message included, and take a new id when the
  user changes. The user is the container's principal or
  `FrameworkConfig.AUTH_PRINCIPAL`; an interceptor of yours that sets that attribute
  needs the `FIRST_BEFORE_DEFAULT` priority to be seen by this check.
- **One AI endpoint per tracking id.** An id in use at one AI endpoint is answered
  403, or its WebSocket is closed, at another AI endpoint of the application, even
  for the same user. Give each connection its own id.
- **`org.atmosphere.auth.disconnectOnFailure=false`.** An HTTP request with no
  token, or whose token is rejected, is now answered 401 and never suspended. A
  WebSocket stays open but receives no broadcast, and what it sends goes
  unanswered, MCP requests included: a client has to time out on its own.
- **A `TokenValidator` that fails rejects the token.** When it throws, or answers
  `null` or a `Valid` without a principal, the request is answered 401 or its
  WebSocket is closed. An expired token whose `TokenRefresher` throws is rejected
  too.
- **`/__atmosphere/` is reserved.** Endpoint paths and broadcaster ids that start
  with it belong to the framework: an HTTP request for one is answered
  404, and a WebSocket opened on one is not served. Rename yours.

**Admin API**

- **More reads need an authenticated caller by default** (401 otherwise): tasks on
  all hosts; on Spring Boot 4 and Quarkus also the journal tree, agent rules, facts
  and conversations, and workflow definitions and approvals; on Spring Boot 4 also
  eval runs and dataset. `atmosphere.admin.content-read-auth-required=false`
  reopens every read of recorded content.
- **Spring Boot 3 admin writes need an authenticated caller**, then
  `atmosphere.admin.required-role` if set, then the consent of the
  `ControlAuthorizer`, as on Spring Boot 4. `atmosphere.admin.http-write-enabled=true`
  alone is no longer enough.
- **Admin MCP tools on Spring Boot.** `atmosphere_audit_log`,
  `atmosphere_query_journal` and `atmosphere_list_tasks` need an authenticated
  caller. A `ControlAuthorizer` bean of yours decides instead: it is asked for
  `read_audit_log`, `query_journal` and `list_tasks`, with a null principal for an
  anonymous caller. `atmosphere.admin.required-role` now applies to these three and to
  the write tools, and `atmosphere.admin.require-principal=false` denies the write
  tools unless you have a `ControlAuthorizer` bean.

**AI conversations and approvals**

- **Stored conversations have an owner.** At an AI endpoint with a persistent store
  (SQLite, Redis or a `ConversationPersistence` of yours), a conversation goes on only
  with the identity it was stored for.
  An authenticated user who reconnects to a conversation stored by 4.0.83 **starts
  with an empty history, once, and the old one is deleted**: export what you must
  keep before the upgrade. Another identity is answered 403. While the store cannot be
  read, a new connection is answered 503, the owner's included. A WebSocket is closed
  instead. Not affected: the default in-memory memory, conversations over channels,
  A2A and in-process agents, and an `AiConversationMemory` of yours until it
  implements `storesOwners()`.
- **AG-UI threads restart once.** Their conversation, plan and files are kept under
  `agui.<threadId>` instead of `<threadId>`. The old entries stay under the old key;
  copy them to the new one to keep them.
- **Approvals are answered where they were asked**: the same A2A `contextId`, AG-UI
  `threadId`, channel conversation or in-process conversation. Over A2A and
  AG-UI, and for an in-process agent with a `@Prompt` method, an answer nothing waits
  for is an error, and is no longer sent to the model.
- **Gated tools called directly.** This concerns headless agents, and an
  `McpRegistry` or `A2aRegistry` you scan yourself. An `@McpTool` or
  `@AgentSkillHandler` method that also carries `@RequiresApproval` or `@Authorize`
  stays listed, but calls to it are refused; a startup warning names it. Move the
  work to an `@AiTool` that an agent's model calls, where an approval can be asked.
  Called over MCP, an `@AiTool` with `@RequiresApproval` is refused too, and one with
  `@Authorize` runs only for a request that carries the role or permission. A method
  that is both `@AiTool` and `@McpTool` under one name is called as the `@AiTool`,
  with the argument names of `@Param`.
- **Verified plans go through the tool gates.** A `PlanAndVerify` plan is refused a
  tool that carries `@Authorize`, and one that carries `@RequiresApproval` unless a
  `GatedToolDispatcher` obtained the approval. The tool time limit (120 seconds by
  default) applies too.

**Clusters and dependencies**

- **Rolling upgrades.** With `atmosphere.ai.approval.cluster-relay=true`, 4.0.83 and
  4.0.84 nodes do not relay tool approvals to each other. Use sticky sessions, or
  upgrade the nodes together. They also check stored conversations, key AG-UI
  threads and publish admin events differently: keep a client on nodes of one
  version during the upgrade.
- **Relayed approvals** are taken only from the user who owns the run. A run with no
  authenticated user is answered only from a connection its turn is registered on.
- **Kafka clients 4.4.0** (was 3.9.2) in `atmosphere-kafka` and
  `atmosphere-ai-audit-kafka`, unless your platform's BOM manages another version.
  Kafka documents 2.1 as the oldest broker a 4.x client supports.

**Java API**

| 4.0.83 | 4.0.84 |
|--------|--------|
| `AiStreamingSession.tryResolveAnySession(String)` | removed; `tryResolveRelayedApproval(AtmosphereConfig, String, HumanInputs.Answerer)` |
| `ClusterApprovalRelay.forApplication(AtmosphereConfig, Predicate<String>)` | `forApplication(AtmosphereConfig)` |
| `ClusterApprovalRelay.publish(String)` | `publish(String, HumanInputs.Answerer)` |
| `AtmosphereAdminEndpoint(AtmosphereAdmin, boolean)` (Spring Boot 3) | `(AtmosphereAdmin, Environment)`; its write methods take the `HttpServletRequest` first |
| `new ToolDefinition(...)` with nine arguments, to copy a tool | pass `tool.authorization()` as the tenth, or the copy loses its `@Authorize` requirement |

Record patterns on `ToolDefinition`, `PipelineCaller` and `EffectRecord.PromptSeed`
need the new last component.

#### Transport and core

| Change | What to do |
|--------|------------|
| A WebSocket refused at the path of a `WebSocketHandler` is closed, and the handler does not get `onOpen` | Observe refusals in the interceptor that makes them |
| A refused connection ends under a uuid of the server's, not the id the client sent | Read the `X-Atmosphere-tracking-id` header to correlate it |
| `BroadcastOnPostAtmosphereInterceptor` does not broadcast a message that `AuthInterceptor` rejected or `RateLimitingInterceptor` dropped | In a `postInspect` of yours that uses the body, skip requests with the `FrameworkConfig.REJECTED_REQUEST` attribute |
| `isUserInRole` can be true on a WebSocket: for roles registered with `AtmosphereConfig.handshakeRoles()`, and, with `quarkus.atmosphere.container=vertx`, for any role the caller has, on HTTP requests too. On a WebSocket the answer is the handshake's | Register the roles you check; review code that relied on `false` |
| Query parameters `X-Atmosphere-Transport`, `Connection` and `Upgrade` are ignored on a WebSocket | Drop them from hand-written clients |
| A durable session is kept without its token only for the same user | Send the token, or the same credentials |
| `atmosphere.connections.active` and `.total`, and `connections` in the admin overview and the Quarkus health check, count each connection once, not once per broadcaster it joined | Review alert thresholds |
| After a failed WebSocket write, the message is cached as it was before the interceptors framed it, as text on a text WebSocket | Remove workarounds for messages framed twice |
| New default method `BroadcasterCache.forget(broadcasterId, uuid)` | Override it in a cache of yours that keeps messages by uuid |
| `atmosphere.js` 5.0.56 sends the connection's headers and token on its close message as HTTP headers where its requests do, instead of query parameters; the React Native `EventSource` stops after `close()` or HTTP 204 | Upgrade the client with the server when a header authenticates its requests |
| The Quarkus 3 extensions are built and tested with `brotli4j` 1.24.0, which fixes the Brotli decoder (GHSA-x524-jrqf-vwq6). Quarkus 3.39.5 itself ships 1.23.0, and the version your application gets comes from its own Quarkus BOM. Quarkus 4.0.1 ships 1.24.0 | On Quarkus 3, import `com.aayushatharva.brotli4j:brotli4j-bom:1.24.0` before the Quarkus BOM |

#### AI, agents and MCP

| Change | What to do |
|--------|------------|
| The tracking id of an authenticated user whose client went silent without disconnecting (a long-polling client that stops polling) is released after 10 minutes, checked every minute. Its conversation is deleted then, from a persistent store too | Raise `atmosphere.ai.tracking-id.idle` (for example `1h`) if such clients pause longer |
| A prompt sent under the live connection of another authenticated user is answered 403, not 503. It is still 503 when the user is known only by an `ai.userId` set before the endpoint accepts the connection | Do not retry it: use your own connection's id |
| Broadcaster messages cached for a tracking id at an AI endpoint are replayed to the same identity only | None with the built-in caches |
| The conversation store holds an extra `atmosphere.owner/<id>` entry per owned conversation | Allow for it in scripts that read the store |
| New default methods: `ConversationPersistence.loadOrFail`; `storesOwners`, `stored`, `getHistory` and `addMessage` with an owner on `AiConversationMemory` | Implement them in a store or memory of yours that outlives the process |
| MCP tools that read the caller's name receive the token's principal name | Check the names your authorizer accepts |
| An MCP tool that refuses a caller without the role it asks for, and an admin MCP tool that answers `{"error": …}`, now answer with `isError: true`. The 401 sent for a WebSocket message carries that message's `id` | Check `isError` instead of looking for `error` in a successful result |
| Text broadcast on the path of an MCP endpoint is sent to its clients; it was handled as if each of them had sent it | To run a tool from server code, call it, do not broadcast a request |
| Anthropic runtime: tool calls see the session's policies, permission mode and roles; the native memory tool goes through the same gates, as `memory` | Check that they allow the tools the agent needs |
| CrewAI runtime: a tool called back by the sidecar follows the turn's `ToolApprovalPolicy` | Check the policy you set |
| Approval ids are 36 characters long (were 16) | Widen columns or patterns that store or match them |
| A blank `ai.userId` counts as anonymous for `HumanDesk` | Set a real id, or none |

#### Admin and Console

| Change | Where | What to do |
|--------|-------|------------|
| With `atmosphere.admin.http-read-auth-required=true`, `/atmosphere/admin/events` refuses callers the HTTP reads refuse: 401 or 403, or a WebSocket closed with code 1000. It stays open by default | All | Send the token in the header or the `X-Atmosphere-Auth` query parameter |
| Admin events are sent on the broadcaster `/__atmosphere/admin/events`; the URL is unchanged | All | Use `AdminEventHandler.CHANNEL` in code, and allow the new Redis channel or Kafka topic |
| A caller signed in through the container is served gated reads, where 4.0.83 answered 401 | Spring Boot | Set `atmosphere.admin.required-role` if ordinary users sign in the same way |
| `atmosphere.admin.required-role` applies to gated reads, not only writes | All | Give the role to accounts that read the admin API |
| `/api/admin/checkpoints` follows `atmosphere.admin.http-read-auth-required` | Quarkus | Send credentials |
| The governance routes report and apply the policies of the application: `/api/admin/governance/check` can now deny, and the kill switch and policy reload work for callers allowed to write | Quarkus | Check what a gateway that asks `check` does with a denial |
| A valid admin token exempts its caller from the required role on writes, also when the container authenticated the request | Quarkus | None |
| New audit actions; refused calls with no principal are kept apart, 50 with the default log size | All | Accept the new names |
| The Console page is served with a Content-Security-Policy and `X-Frame-Options: DENY` | Spring Boot 3 | Open it as a top-level page. A bean of yours named `atmosphereConsoleFilter` replaces the filter that serves the Console, files included |
| The Console is served without `atmosphere-ai` too | Spring Boot 3 | None |
| Console files answer 404 under another spelling of their path (on Quarkus, only with a slash after the file name) | Spring Boot, Quarkus | Link to `/atmosphere/console/` |

An application that serves the Console bundle as static files can map the new
`org.atmosphere.util.ConsoleHeadersFilter` to `/atmosphere/console/*` to send a
Content-Security-Policy (the one Quarkus sends) and `X-Frame-Options: DENY`.

---

## 1. Prerequisites

### JDK Version

Atmosphere 4.0 requires **JDK 21 or later**. Previous versions supported JDK 8+.

```bash
# Verify your JDK version
java -version
# Must show 21 or later
```

### Jakarta EE 10+ Container

Atmosphere 4.0 targets **Jakarta Servlet 6.0** (Jakarta EE 10). You need a
container that implements these APIs:

| Container | Minimum Version |
|-----------|----------------|
| Apache Tomcat | 11.0+ |
| Eclipse Jetty | 12.0+ (EE10 module) |
| Undertow (standalone) | 2.3+ |
| Quarkus | 3.21+ (via `atmosphere-quarkus-extension`) |
| Spring Boot | 4.0+ (via `atmosphere-spring-boot-starter`) |

Older containers (Tomcat 9/10, Jetty 9/10/11, WildFly 26 and below) are **not
supported**.

### Maven Version

Maven 3.6.3 or later is required (enforced by the build).

---

## 2. Dependency Changes

### Core Runtime

The `groupId` and `artifactId` are unchanged. Only the version changes.

**Before (2.x / 3.x):**

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-runtime</artifactId>
    <version>2.7.14</version>  <!-- or 3.0.x -->
</dependency>
```

**After (4.0):**

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-runtime</artifactId>
    <version>4.0.0</version>
</dependency>
```

### Servlet API Dependency

The Servlet API dependency has changed from `javax.servlet` to `jakarta.servlet`:

**Before:**

```xml
<dependency>
    <groupId>javax.servlet</groupId>
    <artifactId>javax.servlet-api</artifactId>
    <version>4.0.1</version>
    <scope>provided</scope>
</dependency>
```

**After:**

```xml
<dependency>
    <groupId>jakarta.servlet</groupId>
    <artifactId>jakarta.servlet-api</artifactId>
    <version>5.0.0</version>
    <scope>provided</scope>
</dependency>
```

### WebSocket API Dependency

```xml
<!-- Before -->
<dependency>
    <groupId>javax.websocket</groupId>
    <artifactId>javax.websocket-api</artifactId>
    <version>1.1</version>
    <scope>provided</scope>
</dependency>

<!-- After -->
<dependency>
    <groupId>jakarta.websocket</groupId>
    <artifactId>jakarta.websocket-api</artifactId>
    <version>2.0.0</version>
    <scope>provided</scope>
</dependency>
```

### Removed Dependencies

The following external dependencies and integration modules from older Atmosphere
releases are **no longer shipped** as part of the core distribution. If you were
using them, check the new dedicated modules:

| Old Dependency / Module | Replacement |
|------------------------|-------------|
| `atmosphere-redis` (2.x plugin) | `atmosphere-redis` (new module, `org.atmosphere:atmosphere-redis:4.0.0`) |
| `atmosphere-kafka` (external) | `atmosphere-kafka` (new module, `org.atmosphere:atmosphere-kafka:4.0.0`) |
| `atmosphere-jgroups` | Removed. Use Redis or Kafka for clustering. |
| `atmosphere-jms` | Removed. Use Redis or Kafka for clustering. |
| `atmosphere-hazelcast` | Removed. Use Redis or Kafka for clustering. |
| `atmosphere-rabbitmq` | Removed. Use Redis or Kafka for clustering. |
| `atmosphere-xmpp` | Removed. |
| `atmosphere-jersey` | Removed. Use `@ManagedService` or `@AtmosphereService` directly. |

### Removed APIs and Features

The following APIs and features have been removed in 4.0:

| Removed | Description | Alternative |
|---------|-------------|-------------|
| `@MeteorService` | Annotation-driven Meteor/Comet endpoints | Use `@ManagedService` with long-polling or SSE transport |
| `Meteor` class | Comet push abstraction | Use `@ManagedService` with `Broadcaster` for server push |
| `JSONPAtmosphereInterceptor` | JSONP transport support | Use long-polling or SSE — all modern browsers support CORS |
| `NettyCometSupport` | Netty native comet transport | Use Jetty 12, Tomcat 11, or another Jakarta EE 10 container |

> **Note:** These removals are intentional. The Meteor API predated WebSocket
> and modern SSE support. JSONP was a workaround for same-origin-policy
> restrictions that CORS has replaced. Netty comet was a niche deployment
> option superseded by the standard Jakarta Servlet container model.

### New Optional Modules

Atmosphere 4.0 introduces several new optional modules:

```xml
<!-- Spring Boot auto-configuration -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-spring-boot-starter</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Quarkus extension -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-quarkus-extension</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- AI/LLM streaming SPI -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-ai</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Redis clustering -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-redis</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Kafka clustering -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-kafka</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Durable sessions (survives server restart) -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-durable-sessions</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Durable sessions backed by SQLite -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-durable-sessions-sqlite</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Durable sessions backed by Redis -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-durable-sessions-redis</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- MCP (Model Context Protocol) support -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-mcp</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Spring AI integration -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-spring-ai</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- LangChain4j integration -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-langchain4j</artifactId>
    <version>4.0.0</version>
</dependency>

<!-- Kotlin extensions -->
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-kotlin</artifactId>
    <version>4.0.0</version>
</dependency>
```

---

## 3. Package Renames (javax to jakarta)

This is the most impactful change for existing code. **Every** `javax.servlet`
and `javax.websocket` import must be changed to the `jakarta` namespace.

### Search and Replace

Run this across your codebase:

| Old Import | New Import |
|-----------|-----------|
| `javax.servlet.*` | `jakarta.servlet.*` |
| `javax.websocket.*` | `jakarta.websocket.*` |
| `javax.inject.*` | `jakarta.inject.*` |
| `javax.enterprise.*` | `jakarta.enterprise.*` |

**Example:**

```java
// Before
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpSession;

// After
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
```

Atmosphere's own packages (`org.atmosphere.*`) are **unchanged**.

### Automated Migration

For large codebases, use an IDE migration tool or a script:

```bash
# Linux/macOS - update all Java files
find src -name "*.java" -exec sed -i '' \
  -e 's/javax\.servlet/jakarta.servlet/g' \
  -e 's/javax\.websocket/jakarta.websocket/g' \
  -e 's/javax\.inject/jakarta.inject/g' \
  {} +
```

### web.xml Namespace

If you use a `web.xml`, update the namespace:

**Before:**

```xml
<web-app version="3.0" xmlns="http://java.sun.com/xml/ns/javaee"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://java.sun.com/xml/ns/javaee
         http://java.sun.com/xml/ns/javaee/web-app_3_0.xsd">
```

**After:**

```xml
<web-app version="6.0" xmlns="https://jakarta.ee/xml/ns/jakartaee"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="https://jakarta.ee/xml/ns/jakartaee
         https://jakarta.ee/xml/ns/jakartaee/web-app_6_0.xsd">
```

---

## 4. Configuration Changes

### web.xml Configuration

The core servlet class names are unchanged. The main required change is the
namespace (see above).

```xml
<servlet>
    <servlet-name>AtmosphereServlet</servlet-name>
    <!-- Class name is unchanged -->
    <servlet-class>org.atmosphere.cpr.AtmosphereServlet</servlet-class>
    <init-param>
        <param-name>org.atmosphere.cpr.packages</param-name>
        <param-value>com.yourapp.atmosphere</param-value>
    </init-param>
    <load-on-startup>0</load-on-startup>
    <async-supported>true</async-supported>
</servlet>
<servlet-mapping>
    <servlet-name>AtmosphereServlet</servlet-name>
    <url-pattern>/atmosphere/*</url-pattern>
</servlet-mapping>
```

All `org.atmosphere.*` init-param names remain the same. The key configuration
constants in `ApplicationConfig` are unchanged.

### New Configuration Parameters

Atmosphere 4.0 adds several new init-params:

| Parameter | Default | Description |
|-----------|---------|-------------|
| `org.atmosphere.useVirtualThreads` | `true` | Use JDK 21 virtual threads for message dispatching. Set to `false` to use platform thread pools. |
| `org.atmosphere.redis.url` | `redis://localhost:6379` | Redis URL for `RedisBroadcaster` |
| `org.atmosphere.redis.password` | (none) | Redis password |
| `org.atmosphere.kafka.bootstrap.servers` | `localhost:9092` | Kafka bootstrap servers for `KafkaBroadcaster` |
| `org.atmosphere.kafka.topic.prefix` | `atmosphere.` | Kafka topic name prefix |
| `org.atmosphere.kafka.group.id` | (auto-generated) | Kafka consumer group ID |

### Spring Boot Configuration (New)

If you are migrating to Spring Boot 4.0, you can replace your `web.xml` and manual
servlet registration entirely with auto-configuration.

**Before (manual servlet registration in Spring Boot 2.x/3.x):**

```java
@Configuration
public class AtmosphereConfig {
    @Bean
    public AtmosphereServlet atmosphereServlet() {
        return new AtmosphereServlet();
    }

    @Bean
    public ServletRegistrationBean<AtmosphereServlet> registration(AtmosphereServlet servlet) {
        ServletRegistrationBean<AtmosphereServlet> reg =
            new ServletRegistrationBean<>(servlet, "/atmosphere/*");
        reg.setLoadOnStartup(0);
        reg.setAsyncSupported(true);
        reg.addInitParameter("org.atmosphere.cpr.packages", "com.yourapp");
        return reg;
    }
}
```

**After (Spring Boot 4.0 with auto-configuration):**

Just add the starter dependency and configure via `application.yml`:

```yaml
atmosphere:
  packages: com.yourapp.atmosphere
  servlet-path: /atmosphere/*
  session-support: false
  heartbeat-interval: 60s
  init-params:
    org.atmosphere.websocket.maxIdleTime: "300000"
```

No `@Configuration` class needed. The auto-configuration:
- Registers the `AtmosphereServlet` with async support
- Injects Spring beans via `SpringAtmosphereObjectFactory`
- Scans for Atmosphere annotations (`@ManagedService`, `@RoomService`, etc.)
- Exposes `AtmosphereFramework` and `RoomManager` as Spring beans
- Optionally integrates with Spring Boot Actuator for health checks

### Quarkus Configuration (New)

For Quarkus 3.21+, use the extension instead of `web.xml`:

```properties
# application.properties
quarkus.atmosphere.packages=com.yourapp.atmosphere
quarkus.atmosphere.servlet-path=/atmosphere/*
quarkus.atmosphere.load-on-startup=1
quarkus.atmosphere.session-support=false
```

Note: `load-on-startup` must be greater than 0 in Quarkus (Quarkus skips servlet
initialization when the value is 0 or negative).

---

## 5. Server-Side API Changes

### Annotations

All existing Atmosphere annotations remain and work as before:

- `@ManagedService` -- still the primary way to create Atmosphere endpoints
- `@AtmosphereHandlerService`
- `@AtmosphereService`
- `@WebSocketHandlerService`
- `@Ready`, `@Disconnect`, `@Message`, `@Heartbeat`

New annotations in 4.0:

| Annotation | Module | Description |
|-----------|--------|-------------|
| `@RoomService` | `atmosphere-runtime` | Like `@ManagedService` but scoped to a `Room`. Supports path params (e.g., `/chat/{roomId}`). |
| `@AiEndpoint` | `atmosphere-ai` | Eliminates boilerplate for AI streaming endpoints. Pair with `@Prompt`. |
| `@Prompt` | `atmosphere-ai` | Marks the method that receives user messages in an `@AiEndpoint`. |

**@RoomService example:**

```java
@RoomService(path = "/chat/{roomId}")
public class ChatRoom {

    @Ready
    public void onJoin(AtmosphereResource r) {
        // invoked when a client joins the room
    }

    @Message
    public String onMessage(String message) {
        return message; // broadcast to all room members
    }

    @Disconnect
    public void onLeave(AtmosphereResourceEvent event) {
        // invoked when a client disconnects
    }
}
```

**@AiEndpoint example:**

```java
@AiEndpoint(path = "/atmosphere/ai-chat",
            systemPrompt = "You are a helpful assistant.")
public class MyAiChat {

    @Prompt
    public void onPrompt(String message, StreamingSession session) {
        // Stream streaming texts back to the client
        session.send("Hello ");
        session.send("World!");
        session.complete();
    }
}
```

### AtmosphereServlet

The class `org.atmosphere.cpr.AtmosphereServlet` is unchanged. It still extends
`jakarta.servlet.http.HttpServlet` (was `javax.servlet.http.HttpServlet`).

### AtmosphereFramework

The `AtmosphereFramework` class API is largely unchanged. Key points:

- `framework.init()` still works the same way
- `framework.addAtmosphereHandler()` still works
- `framework.objectFactory()` now accepts a Spring or CDI object factory

**Internal refactoring (4.0):** `AtmosphereFramework` has been decomposed
into focused component classes (`BroadcasterSetup`, `ClasspathScanner`,
`InterceptorRegistry`, `HandlerRegistry`, `WebSocketConfig`,
`FrameworkEventDispatcher`, `FrameworkDiagnostics`). The public API is
fully preserved -- no application code changes are required.

If your code accesses **`AtmosphereHandlerWrapper`** fields directly:

```java
// 3.x -- direct field access
wrapper.broadcaster = myBroadcaster;
wrapper.interceptors.add(myInterceptor);
handler = wrapper.atmosphereHandler;

// 4.0 -- use accessor methods
wrapper.setBroadcaster(myBroadcaster);
wrapper.interceptors().add(myInterceptor);
handler = wrapper.atmosphereHandler();
```

### Broadcaster

The `DefaultBroadcaster` API is unchanged. One behavioral change:

- **Virtual threads by default.** `DefaultBroadcaster` now uses `ReentrantLock`
  instead of `synchronized` to avoid pinning virtual threads. This is transparent
  to application code, but if you have custom `Broadcaster` implementations that
  use `synchronized` blocks with blocking I/O, consider switching to
  `ReentrantLock`.
- Thread pool sizes (`maxProcessingThreads`, `maxAsyncWriteThreads`) are ignored
  when virtual threads are enabled because virtual threads do not use bounded
  pools. Set `org.atmosphere.useVirtualThreads=false` to restore the old behavior.

### Room API (New)

Atmosphere 4.0 adds a high-level `Room` abstraction on top of `Broadcaster`:

```java
RoomManager rooms = RoomManager.getOrCreate(framework);
Room lobby = rooms.room("lobby");

// Join a resource to a room
lobby.join(resource);

// Broadcast to all room members
lobby.broadcast("Hello everyone!");

// Send to a specific member by UUID
lobby.sendTo("some message", targetUuid);

// Track presence events
lobby.onPresence(event -> {
    System.out.println(event.member() + " " + event.type());
});

// Virtual members (e.g., AI agents)
lobby.joinVirtual(myVirtualMember);
```

### Observability (New)

Atmosphere 4.0 has optional Micrometer and OpenTelemetry support built into the
core runtime (optional dependencies):

```java
// Micrometer metrics
MeterRegistry registry = new SimpleMeterRegistry();
AtmosphereMetrics.install(framework, registry);

// Published metrics:
// atmosphere.connections.active   (gauge)
// atmosphere.connections.total    (counter)
// atmosphere.connections.disconnects (counter)
// atmosphere.broadcasters.active  (gauge)
// atmosphere.messages.broadcast   (counter)
// atmosphere.messages.delivered   (counter)
```

### Clustering

Clustering is now handled through dedicated modules instead of external plugins:

**Before (2.x with atmosphere-redis plugin):**

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-redis</artifactId>
    <version>2.7.x</version>
</dependency>
```

**After (4.0):**

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-redis</artifactId>
    <version>4.0.0</version>
</dependency>
```

Configuration is done via init-params:

```xml
<init-param>
    <param-name>org.atmosphere.redis.url</param-name>
    <param-value>redis://your-redis-host:6379</param-value>
</init-param>
```

---

## 6. Client Library Migration (atmosphere.js)

This is a **breaking change**. The old `atmosphere.js` (jQuery-based, 2.x/3.x)
has been replaced with a modern TypeScript library (5.x).

### Installation

**Before (2.x / 3.x):**

```html
<script src="atmosphere.js"></script>
<!-- or -->
<script src="jquery.atmosphere.js"></script>
```

**After (5.0):**

```bash
npm install atmosphere.js
```

### Import Style

**Before (global `atmosphere` object):**

```javascript
var socket = atmosphere;
var request = new atmosphere.AtmosphereRequest();
request.url = '/chat';
request.transport = 'websocket';
request.fallbackTransport = 'long-polling';

request.onOpen = function(response) { /* ... */ };
request.onMessage = function(response) { /* ... */ };
request.onClose = function(response) { /* ... */ };
request.onError = function(response) { /* ... */ };

var subSocket = socket.subscribe(request);
subSocket.push(JSON.stringify(msg));
```

**After (ES module with TypeScript):**

```typescript
import { Atmosphere } from 'atmosphere.js';

const atmosphere = new Atmosphere();

const subscription = await atmosphere.subscribe(
  {
    url: '/chat',
    transport: 'websocket',
    fallbackTransport: 'long-polling',
  },
  {
    open: (response) => { /* ... */ },
    message: (response) => {
      const data = response.responseBody;
      // ...
    },
    close: (response) => { /* ... */ },
    error: (error) => { /* ... */ },
    reconnect: (request, response) => { /* ... */ },
    transportFailure: (reason, request) => { /* ... */ },
  }
);

subscription.push(JSON.stringify(msg));

// Or push objects directly (auto-serialized to JSON)
subscription.push({ author: 'user', message: 'hello' });
```

### Key API Differences

| Feature | 2.x / 3.x | 5.0 |
|---------|-----------|-----|
| Module system | Global / AMD | ES modules + CommonJS |
| Language | JavaScript | TypeScript (with full type definitions) |
| jQuery dependency | Required for some transports | None |
| Subscribe | `atmosphere.subscribe(request)` | `await atmosphere.subscribe(request, handlers)` |
| Callbacks | Properties on request (`request.onOpen`) | Separate handlers object |
| Push | `subSocket.push(string)` | `subscription.push(string \| object \| ArrayBuffer)` |
| Close | `subSocket.close()` | `await subscription.close()` |
| Close all | `atmosphere.unsubscribe()` | `await atmosphere.closeAll()` |
| Transport types | `'websocket'`, `'sse'`, `'long-polling'`, `'streaming'`, `'jsonp'` | `'websocket'`, `'sse'`, `'long-polling'`, `'streaming'` (JSONP removed) |
| Fallback | Single fallback | Configurable fallback: e.g. WebSocket → SSE or WebSocket → Long-Polling |
| Event system | Callbacks only | Callbacks + `subscription.on('event', handler)` |
| Interceptors | N/A | `AtmosphereInterceptor` interface for transforming outgoing/incoming messages |
| Reconnect config | `request.reconnectInterval` | Same, plus `maxReconnectOnClose`, `maxWebsocketErrorRetries` |

### React / Vue / Svelte Hooks (New)

The 5.0 client ships with framework-specific hooks:

**React:**

```tsx
import { AtmosphereProvider, useAtmosphere, useRoom } from 'atmosphere.js/react';

function App() {
  return (
    <AtmosphereProvider>
      <ChatComponent />
    </AtmosphereProvider>
  );
}

function ChatComponent() {
  const { data, state, push } = useAtmosphere<ChatMessage>({
    request: { url: '/atmosphere/chat', transport: 'websocket' },
  });

  return (
    <div>
      <p>State: {state}</p>
      {data && <p>Last message: {JSON.stringify(data)}</p>}
      <button onClick={() => push({ text: 'Hello!' })}>Send</button>
    </div>
  );
}
```

**Room support in React:**

```tsx
import { useRoom } from 'atmosphere.js/react';

function ChatRoom() {
  const { members, messages, broadcast, joined } = useRoom<ChatMessage>({
    request: { url: '/atmosphere/room', transport: 'websocket' },
    room: 'lobby',
    member: { id: 'user-1' },
  });

  return (
    <div>
      <p>Members: {members.map(m => m.id).join(', ')}</p>
      {messages.map((m, i) => <p key={i}>{m.member.id}: {JSON.stringify(m.data)}</p>)}
      <button onClick={() => broadcast({ text: 'Hello room!' })}>Send</button>
    </div>
  );
}
```

**Vue:**

```vue
<script setup lang="ts">
import { useAtmosphere } from 'atmosphere.js/vue';

const { data, state, push } = useAtmosphere({
  request: { url: '/atmosphere/chat', transport: 'websocket' },
});
</script>
```

### AI Streaming Client (New)

For `@AiEndpoint` server endpoints:

```typescript
import { atmosphere, subscribeStreaming } from 'atmosphere.js';

const handle = await subscribeStreaming(atmosphere, {
  url: '/atmosphere/ai-chat',
  transport: 'websocket',
}, {
  onStreamingText: (streamingText) => process.stdout.write(streamingText),
  onProgress: (msg) => console.log('Progress:', msg),
  onComplete: (summary) => console.log('\nDone!', summary),
  onError: (err) => console.error(err),
  onMetadata: (key, value) => console.log(`${key}: ${value}`),
});

handle.send('What is Atmosphere?');
```

### Room Protocol Client (New)

For `@RoomService` server endpoints:

```typescript
import { Atmosphere, AtmosphereRooms } from 'atmosphere.js';

const atmosphere = new Atmosphere();
const rooms = new AtmosphereRooms(atmosphere, {
  url: '/atmosphere/room',
  transport: 'websocket',
});

const lobby = await rooms.join('lobby', { id: 'user-1' }, {
  message: (data, member) => console.log(`${member.id}: ${data}`),
  join: (event) => console.log(`${event.member.id} joined`),
  leave: (event) => console.log(`${event.member.id} left`),
  joined: (roomName, memberList) => console.log(`Joined ${roomName} with`, memberList),
});

lobby.broadcast('Hello everyone!');
lobby.sendTo('user-2', 'Private message');
lobby.leave();
```

---

## 7. Server Container Requirements

### Minimum Container Versions

| Container | Minimum Version | Servlet API | Notes |
|-----------|----------------|-------------|-------|
| Tomcat | 11.0.x | 6.0 | Requires Jakarta EE 10 |
| Jetty | 12.0.x | 5.0/6.0 | Use `jetty-ee10-servlet` or `jetty-ee11-servlet` module |
| Undertow | 2.3.x | 5.0 | Used by Quarkus internally |
| WildFly | 30+ | 6.0 | |

### Removed Container Support

The following containers are no longer supported:

- Tomcat 7, 8, 8.5, 9, 10, 10.1
- Jetty 7, 8, 9, 10, 11
- GlassFish 3, 4, 5 (use GlassFish 7+ or Payara 6+)
- JBoss AS 7 / WildFly 8-29
- WebLogic 12c (use WebLogic 14.1.2+ with Jakarta EE 10)

### Embedded Jetty 12 Example

If you embed Jetty, you need to update to the Jetty 12 API:

**Before (Jetty 9/10/11):**

```java
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.eclipse.jetty.websocket.jsr356.server.deploy.WebSocketServerContainerInitializer;
```

**After (Jetty 12 EE10):**

```java
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.ee10.websocket.jakarta.server.config.JakartaWebSocketServletContainerInitializer;

Server server = new Server();
ServerConnector connector = new ServerConnector(server);
connector.setPort(8080);
server.addConnector(connector);

ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
context.setContextPath("/");

// Configure WebSocket FIRST (before AtmosphereServlet init)
JakartaWebSocketServletContainerInitializer.configure(context, (servletContext, serverContainer) -> {
    // WebSocket ServerContainer is now available
});

// Add AtmosphereServlet
ServletHolder atmosphereServlet = new ServletHolder(AtmosphereServlet.class);
atmosphereServlet.setInitParameter(ApplicationConfig.ANNOTATION_PACKAGE, "com.yourapp");
atmosphereServlet.setInitParameter(ApplicationConfig.WEBSOCKET_SUPPORT, "true");
atmosphereServlet.setInitOrder(1);
atmosphereServlet.setAsyncSupported(true);
context.addServlet(atmosphereServlet, "/atmosphere/*");

server.setHandler(context);
server.start();
```

---

## 8. New Features in 4.0

### Virtual Threads (Default)

Atmosphere 4.0 uses JDK 21 virtual threads by default for all message dispatching
and async write operations. This provides near-unlimited scalability without
configuring thread pool sizes.

- `ExecutorsFactory` creates `Executors.newVirtualThreadPerTaskExecutor()` by default
- Thread pool size configurations (`maxProcessingThreads`, `maxAsyncWriteThreads`) are
  ignored when virtual threads are enabled
- `DefaultBroadcaster` uses `ReentrantLock` instead of `synchronized` to avoid
  pinning virtual threads
- Only `ScheduledExecutorService` (used for timed tasks like heartbeats) remains on
  platform threads, which is expected

To opt out:

```xml
<init-param>
    <param-name>org.atmosphere.useVirtualThreads</param-name>
    <param-value>false</param-value>
</init-param>
```

### Rooms with Presence Tracking

The `org.atmosphere.room` package provides a higher-level abstraction over
broadcasters. See the `Room` interface, `RoomManager`, `RoomMember`, and
`PresenceEvent` classes.

### Durable Sessions

Sessions that survive server restarts, with pluggable storage backends:

- `InMemorySessionStore` (default, development only)
- `SqliteSessionStore` (requires `atmosphere-durable-sessions-sqlite`)
- `RedisSessionStore` (requires `atmosphere-durable-sessions-redis`)

Spring Boot configuration:

```yaml
atmosphere:
  durable-sessions:
    enabled: true
    session-ttl: 1440m
    cleanup-interval: 60s
```

### AI/LLM Streaming

The `atmosphere-ai` module provides `@AiEndpoint`, `@Prompt`, and
`StreamingSession` for building real-time AI chat applications with text-by-text
streaming.

### Observability

Built-in Micrometer metrics and OpenTelemetry tracing (optional dependencies in
`atmosphere-runtime`). The Spring Boot starter integrates automatically with
Spring Boot Actuator.

### Redis and Kafka Clustering

First-party modules for clustering Atmosphere across multiple server instances.

---

## 9. Testing

### Test Framework

- **Core module (`atmosphere-runtime`):** Tests use **JUnit 5** (`org.junit.jupiter`), migrated from TestNG in the 4.x line.
- **Spring Boot starter:** Tests use **JUnit 5** via `spring-boot-starter-test`.
- **Quarkus extension:** Tests use **JUnit 5** via `quarkus-junit5`.
- For new application code, either TestNG or JUnit 5 works fine.

### Running Tests

```bash
# Run all tests
./mvnw test

# Run tests for a specific module
./mvnw test -pl modules/cpr

# Run a single test class
./mvnw test -pl modules/cpr -Dtest=BroadcasterTest

# Run a single test method
./mvnw test -pl modules/cpr -Dtest=BroadcasterTest#testBroadcast

# Run with debug output
./mvnw test -pl modules/cpr -Dtest=BroadcasterTest -Dsurefire.useFile=false
```

### Surefire Configuration

The test suite requires `--add-opens` flags for concurrent lock access:

```xml
<plugin>
    <groupId>org.apache.maven.plugins</groupId>
    <artifactId>maven-surefire-plugin</artifactId>
    <configuration>
        <argLine>
            --add-opens java.base/java.util.concurrent.locks=ALL-UNNAMED
            --add-opens java.base/java.util.concurrent=ALL-UNNAMED
        </argLine>
    </configuration>
</plugin>
```

---

## 10. Troubleshooting

### ClassNotFoundException: javax.servlet.*

You have code or a dependency still referencing the old `javax.servlet` namespace.
Update all imports to `jakarta.servlet`. Check transitive dependencies with:

```bash
./mvnw dependency:tree | grep javax.servlet
```

### Virtual Thread Pinning Warnings

If you see warnings about virtual thread pinning (`VirtualThread ... pinned`),
check for `synchronized` blocks in your Atmosphere handlers that perform blocking
I/O. Replace them with `ReentrantLock`:

```java
// Before (pins virtual thread)
synchronized (lock) {
    blockingOperation();
}

// After (virtual-thread friendly)
private final ReentrantLock lock = new ReentrantLock();
lock.lock();
try {
    blockingOperation();
} finally {
    lock.unlock();
}
```

### Quarkus: Servlet Not Initialized

If the Atmosphere servlet is not starting in Quarkus, verify that
`quarkus.atmosphere.load-on-startup` is greater than 0:

```properties
quarkus.atmosphere.load-on-startup=1
```

Quarkus skips `setLoadOnStartup` when the value is 0 or negative, unlike the
standard Servlet spec where 0 means "load on startup".

### Spring Boot: Annotations Not Detected

If your `@ManagedService` classes are not being discovered, make sure the
`atmosphere.packages` property includes the package containing your annotated
classes:

```yaml
atmosphere:
  packages: com.yourapp.atmosphere
```

The Spring Boot auto-configuration uses Spring's classpath scanner (since embedded
containers do not process `@HandlesTypes` from `ServletContainerInitializer`).

### JSONP Transport Removed

The JSONP transport has been removed in atmosphere.js 5.0. If your application
relied on JSONP, switch to long-polling or SSE, which work across all modern
browsers without JSONP.

### Old atmosphere-javascript 2.x / jQuery

The old jQuery-based `atmosphere.js` (and `jquery.atmosphere.js`) is not compatible
with Atmosphere 4.0 server. You must upgrade to `atmosphere.js` 5.0 (the npm
package). If you need to keep a jQuery-based frontend during migration, you can
proxy the old client through a compatibility layer, but this is not officially
supported.

---

## Quick Migration Checklist

- [ ] Upgrade JDK to 21+
- [ ] Upgrade server container (Tomcat 11, Jetty 12, etc.)
- [ ] Update `atmosphere-runtime` version to `4.0.0`
- [ ] Replace `javax.servlet-api` with `jakarta.servlet-api`
- [ ] Replace `javax.websocket-api` with `jakarta.websocket-api`
- [ ] Find and replace all `javax.servlet` imports with `jakarta.servlet`
- [ ] Find and replace all `javax.websocket` imports with `jakarta.websocket`
- [ ] Update `web.xml` namespace (or switch to Spring Boot / Quarkus config)
- [ ] Replace `atmosphere-javascript` / jQuery client with `atmosphere.js` 5.0 npm package
- [ ] Update client-side code to new subscribe/handlers API
- [ ] Replace any removed clustering plugins (JGroups, JMS, etc.) with Redis or Kafka modules
- [ ] Test with virtual threads enabled (default) and check for pinning issues
- [ ] Run full test suite: `./mvnw install`
