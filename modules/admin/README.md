# Atmosphere Admin

Management and control plane for Atmosphere. Provides a real-time dashboard, REST API, WebSocket event stream, and MCP tools for inspecting and controlling broadcasters, agents, coordinators, A2A tasks, AI runtimes, and protocol registries at runtime.

## Maven Coordinates

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-admin</artifactId>
    <version>${project.version}</version>
</dependency>
```

Add this alongside your Atmosphere starter. The admin control plane auto-configures when the dependency is on the classpath.

## What You Get

| URL | Description |
|-----|-------------|
| `/atmosphere/admin/` | Real-time dashboard UI with live event feed |
| `/api/admin/overview` | System overview JSON (status, connections, agents, tasks, runtime) |
| `/api/admin/*` | Full REST API (63 endpoints across `AtmosphereAdminEndpoint`'s `@GetMapping` / `@PostMapping` / `@DeleteMapping` declarations) |
| `/atmosphere/admin/events` | [Event stream](#event-stream) (via Atmosphere itself) |
| MCP tools | `atmosphere_overview`, `atmosphere_list_agents`, etc. |

## Packaging Matrix

| Packaging | Dashboard | REST API | Event stream | Notes |
|-----------|-----------|----------|--------------|-------|
| Spring Boot starter | `/atmosphere/admin/` | `/api/admin/*` | `/atmosphere/admin/events` | Add `atmosphere-admin`; `AtmosphereAdminEndpoint` wires the dashboard, flow viewer, governance endpoints, and event handler. |
| Quarkus extension | `/admin/` | `/api/admin/*` | `/atmosphere/admin/events` | Add the Quarkus admin extension; Quarkus serves the console at the shorter `/admin/` path while preserving the REST API. |
| Servlet / embedded | `/atmosphere/admin/` when registered | `/api/admin/*` when registered | `/atmosphere/admin/events` | Register the admin handlers explicitly with the framework. |

The Spring Boot starter is the blessed enterprise packaging path today because
it wires admin, governance, runtime discovery, and coordinator journal bridges
from regular Spring beans. Quarkus is supported for operator inspection and
native-image deployments; mutating endpoints use the same `ControlAuthorizer`
SPI and fail closed unless write operations are explicitly enabled.

## Dashboard

The admin dashboard is a self-contained HTML/CSS/JS page served at `/atmosphere/admin/`. No build step required.

**Tabs:**
- **Dashboard** — Live counters (status, connections, broadcasters, agents, sessions, tasks, AI runtime), real-time event feed, broadcaster list, connected resources table
- **Agents** — Registered agents with name, version, path, headless flag, protocol badges (a2a, mcp, agui). AI runtimes with capabilities. MCP tool registry.
- **Journal** — Coordination event viewer with filtering by coordination ID or agent name
- **Control** — Broadcast messages, disconnect resources, cancel A2A tasks. All write operations logged in the audit trail.

The event feed streams `AdminEvent` instances over WebSocket — the dashboard eats its own dog food by connecting to Atmosphere's own transport layer.

## REST API

### Read Operations

| Endpoint | Description |
|----------|-------------|
| `GET /api/admin/overview` | Aggregated system snapshot |
| `GET /api/admin/broadcasters` | All active broadcasters |
| `GET /api/admin/broadcasters/detail?id=...` | Single broadcaster detail with subscribers |
| `GET /api/admin/resources` | All connected resources (UUID, transport, broadcaster) |
| `GET /api/admin/handlers` | Registered Atmosphere handlers |
| `GET /api/admin/interceptors` | Interceptor chain |
| `GET /api/admin/agents` | All registered agents (name, version, headless, protocols) |
| `GET /api/admin/agents/{name}` | Single agent detail |
| `GET /api/admin/agents/{name}/sessions` | Active sessions for an agent |
| `GET /api/admin/coordinators` | Coordinator fleet summaries |
| `GET /api/admin/coordinators/{name}/fleet` | Fleet detail (agents, availability, weight) |
| `GET /api/admin/journal` | Query coordination events (params: coordinationId, agent, since, until, limit) |
| `GET /api/admin/journal/{id}` | Events for a specific coordination |
| `GET /api/admin/journal/{id}/log` | Formatted log output |
| `GET /api/admin/tasks` | A2A tasks (param: contextId) |
| `GET /api/admin/tasks/{taskId}` | Task detail (state, messages, artifacts) |
| `GET /api/admin/runtimes` | Available AI runtimes with capabilities |
| `GET /api/admin/runtimes/active` | Currently active runtime |
| `GET /api/admin/mcp/tools` | Registered MCP tools |
| `GET /api/admin/mcp/resources` | Registered MCP resources |
| `GET /api/admin/mcp/prompts` | Registered MCP prompts |
| `GET /api/admin/audit` | Recent control action audit trail |

### Write Operations

| Endpoint | Description |
|----------|-------------|
| `POST /api/admin/broadcasters/broadcast` | Broadcast message (`{"broadcasterId":"...","message":"..."}`) |
| `POST /api/admin/broadcasters/unicast` | Unicast to resource (`{"broadcasterId":"...","uuid":"...","message":"..."}`) |
| `DELETE /api/admin/broadcasters/destroy?id=...` | Destroy a broadcaster |
| `DELETE /api/admin/resources/{uuid}` | Disconnect a client |
| `POST /api/admin/resources/{uuid}/resume` | Resume a suspended resource |
| `POST /api/admin/tasks/{taskId}/cancel` | Cancel an A2A task |

The broadcasters the framework keeps for itself, under `/__atmosphere/` (that of the
[event stream](#event-stream) is one), are listed but not written to:
broadcast, unicast and destroy answer 404 for them, and the MCP tools `"success": false`.

All write operations are recorded in the audit log.

Every mutating endpoint passes through three gates (Correctness
Invariant #6 — Security), the same on the Spring Boot 4 starter, the
Spring Boot 3 starter and Quarkus:

1. **Feature flag** — `atmosphere.admin.http-write-enabled=true`.
   Defaults off. Consulted on every call (dynamic) so an operator can
   flip the emergency-write switch without restarting.
2. **Authenticated principal** — resolved in this order so the
   gate works across every auth stack the framework supports:
   1. servlet / Jakarta REST `getUserPrincipal()` (Spring Security,
      Jakarta Security, OIDC filters);
   2. `org.atmosphere.auth.principal` request attribute set by
      Atmosphere's own `AuthInterceptor` on `X-Atmosphere-Auth` token
      validation;
   3. `ai.userId` request attribute set by the AI pipeline;
   4. **Quarkus only** — `X-Atmosphere-Auth` header compared
      constant-time against `atmosphere.admin.auth.token`; on match
      a synthetic principal is admitted. Intended for sample fixtures
      and operator tooling that have not yet integrated Jakarta
      Security.

   Returns 401 when all applicable sources are null/blank.
3. **`ControlAuthorizer`** — user-supplied `@Bean` / CDI bean wins;
   fallback is `REQUIRE_PRINCIPAL`, or `DENY_ALL` on Spring Boot with
   `atmosphere.admin.require-principal=false`. Returns 403 on deny.

Every decision (grant and deny) is recorded in the audit log. The log is
bounded (1000 entries); the refusals recorded without a principal, which any
client can cause, are kept apart (the last 50), so they never push out the
record of an action, whoever carried it out.

#### Opt-in read-side auth

Default posture keeps `GET` / `HEAD` / `OPTIONS` on `/api/admin/*`
open so local demo consoles and dashboards work without credentials.
Set `atmosphere.admin.http-read-auth-required=true` to require the
same principal chain (minus `ControlAuthorizer`) on read endpoints —
anonymous readers then receive `401`. Wired by
`AdminApiAuthFilter` on Spring and `AdminReadAuthFilter`
(a JAX-RS `@Provider`) on Quarkus. Multi-tenant operators who
expose `/api/admin/*` on a routable network flip this one flag.

The [event stream](#event-stream) obeys this flag too, on every transport.
Its events carry metadata (connection ids, broadcaster ids, transports,
counts), so the content gates below do not apply to it.

#### Default-deny content reads

Some read endpoints carry **arbitrary user/model content**, not just
operational metadata, so they are **default-DENY** regardless of the
opt-in read gate above — an anonymous reader gets `401` out of the box:

| Endpoint(s) | Content exposed | Opt-out flag (default `true`) |
|---|---|---|
| `GET /api/admin/agents/{name}/plan`, `/files`, `/files/content` | model-written workspace plan + file bodies | `atmosphere.admin.workspace-read-auth-required` |
| `GET /api/admin/governance/decisions` | 200-char preview of each request **message** and **response** + user/session/agent/conversation ids (`GovernanceDecisionLog#snapshot`) | `atmosphere.admin.content-read-auth-required` |
| `GET /api/admin/audit` | broadcast/unicast message bodies + principals | `atmosphere.admin.content-read-auth-required` |
| `GET /api/admin/journal`, `/journal/{id}`, `/journal/{id}/log`, `/journal/{id}/tree` | agent-to-agent coordination content | `atmosphere.admin.content-read-auth-required` |
| `GET /api/admin/agents/{id}/rules`, `/facts`, `/conversation/{sessionId}` | an agent's rules, remembered facts and stored conversations | `atmosphere.admin.content-read-auth-required` |
| `GET /api/admin/workflow`, `/workflow/{id}` | workflow definitions: agent arguments, approval messages | `atmosphere.admin.content-read-auth-required` |
| `GET /api/admin/workflow/approvals` | pending tool approvals with their arguments | `atmosphere.admin.content-read-auth-required` |
| `GET /api/admin/evals/runs`, `/evals/runs/{id}`, `/evals/dataset`, `/evals/dataset/{id}` | eval prompts and answers | `atmosphere.admin.content-read-auth-required` |
| `GET /api/admin/tasks`, `/tasks/{id}` | A2A task status messages | `atmosphere.admin.content-read-auth-required` |

Governance **metadata** (`/governance/summary`, `/health`, `/policies`)
and the Ed25519-signed `/governance/commitments` stream carry no user
content and stay on the open read plane, as do `/flow`, `/flow/{id}`,
`/evals/baselines`, `/workflow/plans` and `/workflow/plans/{coordinator}/{name}/verify`. A demo that wants the
corresponding console tabs without a token opts out explicitly — e.g.
`atmosphere.admin.content-read-auth-required: false` — accepting that it
exposes recorded prompt/response previews to anonymous callers. Enforced
identically on Spring (`AdminApiAuthFilter`) and Quarkus
(`AdminReadAuthFilter`) — Correctness Invariant #6 (default deny) and #7
(mode parity).

#### Opt-in role authorization (JWT)

For JWT-based identity, set `atmosphere.admin.required-role=<role>` to
require that callers authenticated by the container security layer carry
that role:

- **over HTTP**, for a write, and for a read that one of the gates above keeps
  from anonymous callers: the general one
  (`atmosphere.admin.http-read-auth-required=true`), the workspace one or the
  content one;
- **on the [event stream](#event-stream)**, while
  `atmosphere.admin.http-read-auth-required=true`;
- **through the [MCP tools](#mcp-tools-ai-manages-ai)**, for the write and
  parked-run tools, and for the three tools that return recorded content as long
  as `atmosphere.admin.content-read-auth-required` is not `false`.
  `atmosphere.admin.http-read-auth-required` does not apply to MCP: the other
  read tools ask for neither a principal nor the role, whatever its value, and
  with the content gate off the three content tools do not either.

Without the flag, any caller the container authenticated passes those read gates:
in an application whose ordinary users sign in too, set the role, or restrict
`/api/admin/**` in the container's own rules. The role is matched through the standard servlet
`isUserInRole` contract, so it works with whatever maps onto it on each
runtime — no Atmosphere-specific wiring:

- **Quarkus** — `quarkus-smallrye-jwt` surfaces the JWT `groups` claim as
  `SecurityContext.isUserInRole(...)`. A token with
  `"groups": ["atmosphere-admin"]` satisfies
  `atmosphere.admin.required-role=atmosphere-admin`.
- **Spring Boot** — Spring Security maps a JWT's granted authorities onto
  `HttpServletRequest.isUserInRole(...)` (by its `ROLE_` convention, so
  `required-role=atmosphere-admin` matches the `ROLE_atmosphere-admin`
  authority). Configure the JWT→authority mapping the usual Spring
  Security way.

The gate is **default-off**, and over HTTP it constrains only
the container-security (JWT) principal. The `X-Atmosphere-Auth` operator
token and the framework-attribute identities carry no roles and remain
governed by `ControlAuthorizer`, so enabling the flag never breaks
existing token-based HTTP tooling. The MCP tools exempt a token's caller only when the
`TokenValidator` bean, the one the HTTP admin validates tokens with, accepted its token
or accepts it when asked: see [MCP tools](#mcp-tools-ai-manages-ai). A caller that is authenticated but lacks
the role is denied `403`; for a write the decision is recorded in the audit log
as `<action>.denied.role`. For finer-grained checks (scopes, tenants,
per-action rules), install a `ControlAuthorizer` instead of — or in
addition to — this flag.

#### Spring Boot operator setup

```java
@Bean
TokenValidator myTokenValidator() {
  return token -> validateAndResolvePrincipal(token);  // your JWT lib
}

@Bean
ControlAuthorizer roleScoped() {
  return (action, target, principal) ->
      roles(principal).contains("atmosphere-admin");
}
```

`application.yml`:

```yaml
atmosphere:
  admin:
    http-write-enabled: true
```

The starter's `AdminApiAuthFilter` reads `X-Atmosphere-Auth` on
`/api/admin/*` and populates `getUserPrincipal()` — no servlet
filter-chain wiring required.

#### Quarkus operator setup

Produce a CDI `ControlAuthorizer`:

```java
@ApplicationScoped
public class RoleAuthorizer implements ControlAuthorizer {
  @Override
  public boolean authorize(String action, String target, String principal) {
    return principal != null && isAdmin(principal);
  }
}
```

`application.properties`:

```properties
atmosphere.admin.http-write-enabled=true
```

Jakarta Security (e.g. `quarkus-smallrye-jwt`) populates
`SecurityContext.getUserPrincipal()` natively; the gate picks it up
without extra wiring. Atmosphere `AuthInterceptor` populates the
`org.atmosphere.auth.principal` attribute, so either auth stack works.

### Agent-to-Agent Flow Viewer

| Endpoint | Description |
|----------|-------------|
| `GET /api/admin/flow[?lookbackMinutes=N]` | Render the coordination journal as a graph (nodes=agents, edges=dispatches) |
| `GET /api/admin/flow/{coordinationId}` | Same graph scoped to a single run |

Operator checks:

```bash
curl http://localhost:8080/api/admin/flow?lookbackMinutes=30
curl http://localhost:8080/api/admin/flow/<coordination-id>
curl -H 'X-Atmosphere-Auth: <token>' http://localhost:8080/api/admin/journal/<coordination-id>/log
```

Payload shape:

```json
{
  "nodes": [{"id": "ceo", "label": "ceo"}, {"id": "research-agent", "label": "research-agent"}],
  "edges": [
    {"from": "ceo", "to": "research-agent",
     "dispatches": 3, "successes": 3, "failures": 0,
     "averageDurationMs": 142}
  ]
}
```

The viewer attributes edges by `coordinationId` — concurrent
coordinator runs that interleave their events in the journal stay
correctly scoped to their own coordinator. Closes the 44% gap the
Dynatrace 2026 report flagged around manual agent-to-agent flow
review.

Backed by `atmosphere-coordinator`'s `CoordinationJournal` (Spring bean
bridge via `AtmosphereCoordinatorAutoConfiguration`). When no journal
is installed the endpoint returns empty nodes/edges rather than
failing.

### Governance Decision Viewer

When `atmosphere-ai` governance is on the classpath, the admin module exposes
read-side decision inspection and health checks:

```bash
curl http://localhost:8080/api/admin/governance/policies
curl http://localhost:8080/api/admin/governance/health
curl -H 'X-Atmosphere-Auth: <token>' http://localhost:8080/api/admin/governance/decisions
curl http://localhost:8080/api/admin/governance/agt-verify
```

Mutating governance operations, including the kill switch, require
`atmosphere.admin.http-write-enabled=true`, an authenticated principal, and a
grant from `ControlAuthorizer`.

### Workflow Authoring

`WorkflowManifest` is the JSON authoring/persistence record for a
workflow — a directed graph of nodes (`agent`, `condition`, `fan-out`,
`join`, `approval`, `output`) connected by edges, dispatched through the
`AgentFleet` of a registered `@Coordinator`. Operators list / create /
edit / delete workflows from the UI at `/atmosphere/admin/workflow.html`,
and run them and answer their approval gates over HTTP:

```bash
curl -H 'X-Atmosphere-Auth: <token>' http://localhost:8080/api/admin/workflow       # list
curl -H 'X-Atmosphere-Auth: <token>' http://localhost:8080/api/admin/workflow/{id}  # one
curl -X POST http://localhost:8080/api/admin/workflow \         # save
     -H 'Content-Type: application/json' -d '{…manifest…}'
curl -X DELETE http://localhost:8080/api/admin/workflow/{id}    # delete
curl -X POST 'http://localhost:8080/api/admin/workflow/{id}/run?coordinator=ops' \
     -H 'Content-Type: application/json' -d '{"input":"…"}'     # run
curl -H 'X-Atmosphere-Auth: <token>' http://localhost:8080/api/admin/workflow/approvals         # waiting approval gates
curl -X POST http://localhost:8080/api/admin/workflow/approvals/{approvalId} \
     -H 'Content-Type: application/json' -d '{"approve":true}'  # answer one
```

Listing and reading the definitions is
[default-deny](#default-deny-content-reads), as their approvals are: the page
names what to do when its read is refused.

Save, delete, run and answering an approval route through
`ControlAuthorizer` (`workflow.write`, `workflow.delete`, `workflow.run`,
`workflow.approve`) and each one that succeeds records a `ControlAuditLog`
entry. `POST /api/admin/workflow/verify` (below) is authorized as
`workflow.write` but only reads, so it records no entry when it succeeds;
a call the HTTP write guard denies is recorded, verify included. The caller-supplied `version` field implements
optimistic concurrency — the server returns `409` when it does not equal
`existing.version + 1`.

`WorkflowStore` is the persistence SPI. `InMemoryWorkflowStore` is the
default (loses state on JVM restart); production deployments register a
JDBC- / Redis-backed implementation via a Spring `@Bean` (the auto-config
picks it up via `ObjectProvider<WorkflowStore>`).

#### Workflow engine

`atmosphere.admin.workflow.engine` selects the engine that runs a manifest
(Spring Boot `application.properties`, Quarkus `application.properties`).
It is read only when `atmosphere-coordinator` is on the classpath (which
brings `atmosphere-ai`): without it no engine is wired, workflows are
authoring only, and both hosts ignore the property.

| Value | Engine |
|-------|--------|
| `plan` (default, also when unset) | `PlanWorkflowEngine`: `ManifestCodec.toPlan` translates the manifest into the plan IR (`org.atmosphere.verifier.ast.Workflow`) and `AgentFleet.execute` verifies it against the fleet's roster and plan policy, then runs it |
| `graph` | `WorkflowRunner`: the graph interpreter, which also runs condition nodes, edge conditions, diamonds and multi-node fan-out branches (it refuses a cycle) |

Any other value fails startup (on Quarkus too, although the admin facade
is built on first use) with
`atmosphere.admin.workflow.engine=<value> names no admin workflow engine: use 'plan' (the default) or 'graph'`.

The plan engine runs what the plan IR expresses: a chain of `agent` nodes
(each a delegate to the agent named by `config.agent`, or by the node id,
with the skill `config.skill`, default `run`), a `fan-out` of single agent
nodes into one `join`, `approval` gates (`message`, `timeoutSeconds`, at
most 30 days) and `output` nodes. It refuses, with no fallback to
the graph engine, a manifest that has a `condition` node, an edge
condition (`success`, `failure`, `contains:…`, `default`), a node with more
than one outgoing edge other than a fan-out, a node with more than one
incoming edge other than the join of a fan-out, a fan-out branch of more
than one node, an `agent` or `fan-out` node after a `join` (the plan
IR hands the next step the fan-out's results as a map, not the joined
text), more than one entry node, an unknown
node type, a cycle, or more agent calls (each `agent` node and each fan-out
branch counting one) than the 256 one plan run dispatches
(`PlanSupport.MAX_DISPATCHES`; a fleet would stop the run at the call over
it, after the calls before it ran). Saving such a manifest (`POST /api/admin/workflow`)
and running it (`POST /api/admin/workflow/{id}/run`) answer `400`:

```
workflow 'routed' cannot run on the plan engine (atmosphere.admin.workflow.engine=plan, the default): node 'gate': a condition node routes on [contains:spam]; success, failure, contains: and default have no equivalent in the plan IR's condition language. Set atmosphere.admin.workflow.engine=graph to run it on the graph engine.
```

Save and run answer the same message. Run
semantics differ from the graph engine where the plan IR does: the steps
run in order and the first step that fails stops the plan (the nodes
after it are `SKIPPED`; the graph engine goes on past a failed agent
node); a fan-out needs every branch; a plan the verifier refuses
dispatches nothing and the run is `FAILED` with every node `SKIPPED`.

Approval gates on the plan engine are asked through a `HumanDesk` the
engine owns (at most 1,000 waiting gates); they are listed and answered
through the same `/api/admin/workflow/approvals` endpoints and JSON. Only
an approval opens a gate: a denial, its timeout, or the application
shutting down fails it closed.

`ManifestCodec.toPlan(manifest)` and
`ManifestCodec.toManifest(id, name, plan, createdBy)` translate between
the two forms and throw `ManifestCodecException` (`nodeId()`, `reason()`)
for what the other form cannot state.

#### Orchestration plans and verification

```bash
curl http://localhost:8080/api/admin/workflow/plans                            # @Orchestration plans
curl http://localhost:8080/api/admin/workflow/plans/{coordinator}/{name}/verify # verify one
curl -X POST 'http://localhost:8080/api/admin/workflow/verify?coordinator=ops' \
     -H 'Content-Type: application/json' -d '{…manifest…}'                    # verify a manifest
```

`GET /workflow/plans` lists the plans each registered coordinator
declared with `@Orchestration` (coordinator, name, goal, control flow,
steps, and why the plan has no manifest form when it has none).
`GET /workflow/plans/{coordinator}/{name}/verify` runs the plan verifier
over one of them (`404` when the coordinator declared no such plan).
`POST /workflow/verify` translates a posted manifest into the plan IR and
runs the verifier over it against the named coordinator's fleet (the
only one registered when `coordinator` is omitted); a manifest the IR
cannot express is reported as a finding, and a manifest of more than 500
nodes (`WorkflowRunner.MAX_NODES`) answers `400` without being verified. Neither runs nor stores
anything: the answer is `{"verified", "coordinator", "subject",
"findings"}`. Both `GET`s are reads under the admin read gate; the `POST`
reads caller-supplied content and requires `workflow.write`. These
endpoints answer the same under either engine.

### Eval Dashboard

The eval dashboard surfaces LLM-as-judge results submitted by CI so an
operator sees pass-rate trends per `GoldenEvalBaseline` without leaving
the control plane. CI pipelines `POST` an `EvalRun` JSON after every
golden-eval run:

```bash
curl -H 'X-Atmosphere-Auth: <token>' http://localhost:8080/api/admin/evals/runs                # most-recent runs
curl -H 'X-Atmosphere-Auth: <token>' 'http://localhost:8080/api/admin/evals/runs?baseline=intent-support'
curl http://localhost:8080/api/admin/evals/baselines           # pass-rate per baseline
curl -X POST http://localhost:8080/api/admin/evals/runs \       # record (CI)
     -H 'Content-Type: application/json' -d '{…run…}'
```

UI lives at `/atmosphere/admin/evals.html`. The eval API is served by the
Spring Boot 4 starter only: the Spring Boot 3 starter ships the page, which
says there that the application does not serve it, or, when
`atmosphere.admin.http-read-auth-required=true` refuses the read before it is
routed, that it may not. `EvalRunStore` is the SPI;
the default `InMemoryEvalRunStore` is a bounded ring buffer (500 runs
per baseline, oldest evicted) so a long-running deployment does not
accumulate unbounded history. Setting `atmosphere.admin.evals.db=<file>`
swaps in the durable SQLite stores (`SqliteEvalRunStore` +
`SqliteEvalDatasetStore`, same bounds) so history and curated datasets
survive restart; a user-defined store `@Bean` still wins.

#### Schema versioning

Both SQLite eval stores stamp their schema version when they open, via
`org.atmosphere.admin.evals.SchemaMigrations` (a package-local copy of the
canonical `org.atmosphere.checkpoint.SchemaMigrations`, copied so `admin` gains
no dependency on `atmosphere-checkpoint`). The version lives in a shared
`atmosphere_schema_version (component, version)` table keyed by the anchor
table — `eval_runs` and `eval_dataset` respectively — so the two stores version
independently even when they share one database file (the common case, since
`atmosphere.admin.evals.db` points both at the same path).

- Fresh database → every migration step runs, final version stamped.
- Unstamped database whose tables exist → adopted as version 1, later steps run.
- Already current → no-op.
- Stamped **newer** than this build → the constructor refuses with an
  `IllegalStateException` naming the file, the found version, and the supported
  version, and closes the connection it opened.

To add a migration, append one idempotent step to `createSchema()` in the
relevant store — never edit or reorder an existing step — and update the
expected version in `SqliteEvalStoreSchemaVersionTest`. Both eval schemas are
currently at version 1.

`POST /api/admin/evals/score` (`{"prompt":"...","response":"..."}`, on the
Spring Boot 4 starter like the rest of the eval API) hands a live turn to the
application's `SampledLiveScorer` bean. A turn that is scored is one entry of the
audit log: who sent it, the run's id, its baseline and verdict, never the prompt
or the response. One that is not sampled changes nothing and leaves none.

### Running Evals

`POST /api/admin/evals/run` replays the curated dataset against the live
agent — `EvalRunner` executes each case prompt on the resolved
`AgentRuntime` (bounded virtual-thread concurrency, per-case timeout),
scores it with `LlmJudgeLiveScorer` (LLM-as-judge via
`atmosphere-ai-test`'s `LlmJudge`), and persists one `EvalRun` row per
case plus an aggregate row (id = run id, `passRate` in `scores`):

```bash
curl -X POST http://localhost:8080/api/admin/evals/run \
     -H 'Content-Type: application/json' \
     -d '{"baseline":"nightly","tag":"golden","judgeModel":"gpt-4o-mini"}'
# → 202 {"runId":"nightly-…","totalCases":N,"progress":"/api/admin/evals/runs?baseline=nightly"}
```

Progress is the existing run listing — per-case rows land as they
complete. The route sits behind the same write gate (`evals.write`) as
every other mutating admin endpoint and returns `503` until both
`atmosphere-ai` and `atmosphere-ai-test` are on the classpath, `409`
while a run is already in flight. Tunables:
`atmosphere.admin.evals.runner.{judge-model,pass-threshold,case-timeout-ms,max-concurrency}`.

When the durable batch surface is live (`atmosphere.ai.batch.enabled=true`
and at least one `@Agent` / `@AiEndpoint` registered — see
`modules/ai/README.md`), the runner routes the replay through it instead of
its direct path: the whole dataset is submitted as one batch job (one item
per case, dispatched through an `AiPipeline` over the target runtime) and
the per-case rows are scored from the persisted per-item results. Semantics
match the direct path — same rows, same aggregate, the per-case timeout
enforced by the batch executor — except that an overall-deadline overrun
cancels the batch job and marks the aggregate incomplete. The Spring Boot
starter wires this automatically; resolution happens per run, so toggling
the batch surface off falls back to the direct path with no restart of the
runner.

## Event Stream

Connect to `/atmosphere/admin/events`, over WebSocket or any other transport of Atmosphere's, to receive real-time `AdminEvent` JSON:

```json
{"type":"ResourceConnected","uuid":"abc123","transport":"WEBSOCKET","broadcaster":"/atmosphere/agent/ceo","timestamp":"..."}
{"type":"MessageBroadcast","broadcasterId":"/atmosphere/agent/ceo","resourceCount":3,"timestamp":"..."}
```

### Who receives it

Everybody by default, as for the metadata reads of `/api/admin/*`, unless something else guards the application's transport (see below). With `atmosphere.admin.http-read-auth-required=true` a caller needs what those reads need:

- a token, in the `X-Atmosphere-Auth` header or, as a browser can set no header on a WebSocket or an `EventSource`, in the query parameter of that name: `/atmosphere/admin/events?X-Atmosphere-Auth=<token>`. On Spring Boot it is one the application's `TokenValidator` bean accepts, on Quarkus the value of `atmosphere.admin.auth.token`. A query string may end up in access logs;
- or an identity of the container's (Spring Security, Quarkus Security), with the role when `atmosphere.admin.required-role` is set.

A user whom an `AuthInterceptor` of the application signed in with another validator is not an administrator, and is refused unless the bean accepts the token too, even when that validator is of the bean's class.

On Spring Boot a `TokenValidator` bean does more than that: the starter puts an `AuthInterceptor` in front of the whole Atmosphere transport, this stream included, which refuses a request without a token before the check above, whatever `atmosphere.admin.http-read-auth-required` says. In such an application an anonymous caller, or one with only a container identity, does not receive the stream, although the HTTP reads may serve it. To leave the stream to the check above, set `atmosphere.auth.transport-enabled=false` on Spring Boot 4, or exclude `org.atmosphere.spring.boot.AtmosphereAuthAutoConfiguration` on Spring Boot 3; the application's other endpoints then need a guard of their own.

A caller with no such credentials is answered `401`, one without the role `403`; neither is subscribed or sent an event. That is the HTTP status over SSE, streaming and long-polling, where each poll is asked again. A WebSocket sees no status: the container has accepted the upgrade by the time Atmosphere refuses the caller, so the client's `onopen` may run before the connection is closed, with code 1000. A WebSocket or a stream already accepted stays open when its token expires. A credential that cannot be checked is refused.

The dashboard page opens the stream without a token. With the flag on, its live events need an identity the browser sends by itself (a session cookie, HTTP Basic). On Spring Boot with a `TokenValidator` bean, they need the transport setting above whatever the flag says.

An application that registers the handler itself, `framework.addAtmosphereHandler(AdminEventHandler.ADMIN_BROADCASTER_ID, new AdminEventHandler(), interceptors)`, serves every caller. `AdminEventHandler.register(framework, new AdminReadGate(settings))` registers it with the check, on the application's own `AdminReadGate.Settings`.

### The broadcaster behind it

The events are sent on the broadcaster `/__atmosphere/admin/events` (`AdminEventHandler.CHANNEL`), which no client can name: a gRPC or MCP topic, a request path or an admin write that does is refused. The broadcaster `/atmosphere/admin/events`, which exists for the path, carries no event, and what is broadcast to it reaches no client of the stream.

### Event Types

| Event | Fields |
|-------|--------|
| `ResourceConnected` | uuid, transport, broadcaster |
| `ResourceDisconnected` | uuid, reason |
| `BroadcasterCreated` | id |
| `BroadcasterDestroyed` | id |
| `MessageBroadcast` | broadcasterId, resourceCount |

`AdminEvent` also declares `AgentSessionStarted`, `AgentSessionEnded`, `TaskStateChanged`, `AgentDispatched`, `AgentCompleted` and `ControlActionExecuted`. Nothing sends them today.

## MCP Tools (AI-manages-AI)

Both Spring Boot starters register the admin operations as MCP tools in the application's `McpRegistry` bean named `mcpRegistry`, when `atmosphere-mcp` is on the classpath — enabling an AI operator agent to inspect and control the fleet. The Quarkus extensions do not register them.

**Read tools** (always registered): `atmosphere_overview`, `atmosphere_list_broadcasters`, `atmosphere_list_resources`, `atmosphere_list_agents`, `atmosphere_agent_sessions`, `atmosphere_list_handlers`, `atmosphere_list_interceptors`, `atmosphere_audit_log`, plus optional subsystem tools.

Three of them return recorded content and are gated as the [HTTP reads of the same content](#default-deny-content-reads) are: a caller with no authenticated principal gets `{"error": "unauthorized"}`. An application's own `ControlAuthorizer` bean decides instead when there is one, and `atmosphere.admin.content-read-auth-required=false` opens them to everyone. A read, or a refusal, of an authenticated caller is recorded in the audit log. With `atmosphere.admin.required-role` set they ask for it as the HTTP reads do: a caller the container authenticated without it gets `{"error": "Forbidden: caller lacks required role"}`, whatever the `ControlAuthorizer`; a caller an Atmosphere token authenticated is not asked for it when the HTTP admin accepts its tokens too, that is when the application's `TokenValidator` bean accepted the token, or accepts it when asked. Any other token gives no such exemption: with `atmosphere.admin.required-role` set, its caller gets the same `Forbidden` answer. That is the case of any token in an application without the bean, and, when the bean does not accept it, of a bearer token the MCP endpoint validates itself with the class `org.atmosphere.auth.tokenValidator` names (see *Authorization* in the MCP module's README) and of one an `AuthInterceptor` accepted with a validator of its own. A filter of the application that sets the `org.atmosphere.auth.principal` attribute itself is trusted, once there is a bean, as it is for an HTTP write; the HTTP reads do not take it for a caller. The role is read from the request that carries the call. A WebSocket message has no container request to ask, so on a Jakarta WebSocket (both Spring Boot starters, embedded Jetty and Tomcat) the container is asked while the connection's handshake is negotiated, for the role required then, and the answer holds for the connection: a role given or taken away later, or a changed `atmosphere.admin.required-role`, counts from the caller's next connection. These admin tools are the Spring Boot starters' only, but an application's own role-gated tools run on Quarkus too: a WebSocket of the servlet container, the default `quarkus.atmosphere.container`, answers by the same rule, from the `SecurityIdentity` of its handshake (with `quarkus.http.auth.proactive=false` the handshake carries none, so the connection has no caller and no role), and with `quarkus.atmosphere.container=vertx` the role comes from the `SecurityIdentity` over HTTP and WebSocket. A transport that keeps no role refuses a role-gated tool to a caller the container authenticated, who uses MCP over HTTP.

| Tool | Authorizer action |
|------|-------------------|
| `atmosphere_audit_log` | `read_audit_log` (target `*`) |
| `atmosphere_query_journal` | `query_journal` (target the coordination id, or `*`) |
| `atmosphere_list_tasks` | `list_tasks` (target the context id, or `*`) |

When `atmosphere-verifier` is on the classpath, the static plan-and-verify ("Guardians") stack is also exposed read-only: `atmosphere_verifier_summary` (active chain, SMT solver, policy), `atmosphere_verifier_examples`, and `atmosphere_verifier_check` (plan a goal and run every verifier over the resulting plan *without executing it* — status `verified`/`refused` with the per-verifier violations). The mutating verify-then-execute path stays behind the admin write gate.

**Write tools** (opt-in via `atmosphere.admin-mcp-write-tools=true`): `atmosphere_broadcast`, `atmosphere_disconnect_resource`, `atmosphere_destroy_broadcaster`, `atmosphere_cancel_task`, `atmosphere_resume_run`, and `atmosphere_read_tape` when `atmosphere-ai` is on the classpath. Gated by `atmosphere.admin.required-role`, as above, then by the `ControlAuthorizer` SPI: the application's bean, else an authenticated principal, or nobody with `atmosphere.admin.require-principal=false`, as for the HTTP writes.

**Parked-run tools** (registered with the write tools when `atmosphere-ai` is on the classpath, each gated in the same way and audit-logged, a denied call included). They act on the application the admin serves. The list shows the runs this node holds; `atmosphere_run_output` reads the replay buffer of a run registered on this node; `atmosphere_cancel_parked_run` also ends a run its journal records parked that no node here holds (one whose node restarted, say), and on a journal shared by several nodes that includes a run another node holds: the cancel records the run ended in the journal, but does not end that node's parked question, its hold of the run or its replay buffer. See *Parked runs* in the AI module's README:

| Tool | Authorizer action | What it does |
|------|-------------------|--------------|
| `atmosphere_list_parked_runs` | `list_parked_runs` (target `*`) | The runs parked on a human's question, with their state, endpoint, question request id and deadline (not the connection their memory is kept for), and whether parking is on |
| `atmosphere_run_output` | `run_output` (target the run id) | A run's frames from its replay buffer, whole events up to 64 KiB, `truncated` when more were left out, and the question it is parked on |
| `atmosphere_cancel_parked_run` | `cancel_parked_run` (target the run id) | Ends a parked run as cancelled: its question and the run are recorded failed and its client is sent a `cancelled` frame. Returns `CANCELLED`, `NOT_PARKED` (nothing parked under that id) or `BUSY` (the run is being answered, woken or driven, or its journal refused: nothing changed) |

## Configuration

```properties
atmosphere.admin.enabled=true              # Master kill switch (default: true)
atmosphere.admin.mcp-tools=true            # Register read MCP tools (default: true)
atmosphere.admin-mcp-write-tools=false     # Register write MCP tools (default: false)
atmosphere.admin.workflow.engine=plan      # Workflow engine: plan (default) or graph
```

## Key Components

| Class / Interface | Description |
|-------------------|-------------|
| `AtmosphereAdmin` | Central facade aggregating all domain controllers |
| `FrameworkController` | Broadcaster, resource, handler, interceptor operations |
| `AgentController` | Agent discovery, session listing, metadata extraction |
| `CoordinatorController` | Fleet inspection, coordination journal queries |
| `TaskController` | A2A task listing, detail, cancellation |
| `AiRuntimeController` | Runtime listing, active runtime, capabilities |
| `McpController` | MCP tool/resource/prompt registry inspection |
| `AdminEvent` | Sealed interface — 11 event types for real-time streaming |
| `AdminEventHandler` | Atmosphere handler at `/atmosphere/admin/events` |
| `AdminReadGate` | Decides who may open the event stream |
| `AdminEventProducer` | Hooks into framework listeners, produces events |
| `AdminMcpBridge` | Registers operations as MCP tools |
| `ControlAuthorizer` | SPI for gating write operations and MCP content reads |
| `ControlAuditLog` | In-memory ring buffer for write operation audit; refusals without a principal have a smaller ring of their own |
| `AgentSessionRegistry` | Tracks active sessions per agent (in `atmosphere-agent` module) |

## Requirements

- Java 21+
- `atmosphere-runtime` (transitive)
- Optional: `atmosphere-ai`, `atmosphere-agent`, `atmosphere-coordinator`, `atmosphere-a2a`, `atmosphere-mcp`
