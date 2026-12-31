# Atmosphere Coordinator

Multi-agent orchestration module for Atmosphere. Provides `@Coordinator`, `@Fleet`, `@AgentRef`, `AgentFleet` injection for parallel fan-out, sequential pipelines, and quality evaluation — all wired at startup with no boilerplate. A pluggable coordination journal is also available, but opt-in: it defaults to `NOOP` (events are discarded) until you register a `CoordinationJournal` `ServiceLoader` provider.

## Maven Coordinates

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-coordinator</artifactId>
    <version>${project.version}</version>
</dependency>
```

## Minimal Example

```java
@Coordinator(name = "ceo", skillFile = "prompts/ceo-skill.md",
             description = "Executive coordinator", version = "1.0.0")
@Fleet({
    @AgentRef(type = ResearchAgent.class),
    @AgentRef(value = "finance", version = "2.0.0")
})
public class CeoCoordinator {

    @Prompt
    public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
        var research = fleet.agent("research").call("web_search", Map.of("query", message));
        session.stream("Synthesis: " + research.textOr("(no result)"));
    }
}
```

`@Coordinator` subsumes `@Agent` — the `CoordinatorProcessor` handles base agent setup (skill file, AI runtime, protocol bridges) and adds fleet wiring on top. The `@Prompt` method runs on a virtual thread, so blocking agent calls do not block Atmosphere's thread pool. `AgentFleet` is injected automatically at dispatch time.

`@Coordinator` requires `@Fleet` — startup fails with a clear error if the annotation is missing.

## Harness delegation tools

When the harness `DELEGATION` feature resolves for a `@Coordinator` (on by default; see [`docs/deep-agent.md`](../../docs/deep-agent.md)), two LLM-callable tools are registered so the model can hand off work:

| Tool | Target | Use |
|------|--------|-----|
| `delegate_task(agent, message)` | a **pre-declared** `@Fleet` member by name | route to a known specialist |
| `task(description, subagent_type)` | a fresh **ephemeral** general-purpose subagent, spawned on demand | a self-contained subtask that should not clutter the main conversation |

`task` is the dynamic counterpart to `delegate_task` (the parity primitive for LangChain deepagents' `task` tool): it spawns a general-purpose subagent with an **isolated context and workspace** — a fresh conversation id, its own plan store, and a bounded file workspace under a per-spawn temp root — runs one self-contained subtask with the built-in harness floor (`write_todos` + the eight file tools, including `delete` and `rename`), and returns only the subagent's final report. The isolated workspace is removed when the subagent returns.

Safety rails (each pinned by `SpawnSubagentToolTest`):
- **Governed** — the subtask prompt is evaluated against the installed governance policies (pre-admission, fail-closed) before any dispatch, the same chain `GovernanceFleetInterceptor` applies to the fleet dispatch edge.
- **Bounded** — recursion depth (`MAX_DEPTH`) caps how deep spawns can nest, and a turn can spawn 8 (`MAX_SPAWNS_PER_REQUEST`), counted by its session id: give every turn its own; a subagent at max depth is refused rather than spawning again.
- **Time-bounded** — a hung subagent is cancelled after `SPAWN_TIMEOUT` and the workspace is cleaned on every exit path.

Only `general-purpose` is spawned dynamically; for a named specialist that already exists in the fleet, the model uses `delegate_task`. A user-declared `@AiTool` named `task` (or `delegate_task`) is authoritative and suppresses the preset tool.

## Parallel Fan-out and Sequential Pipeline

`AgentFleet` provides two execution patterns. `parallel()` dispatches all calls concurrently on virtual threads and waits for all results. Concurrency is bounded per fleet: at most `@Fleet(maxParallel = ...)` dispatches run at once across every `parallel()` / `parallelCancellable()` call (default 16, or the `atmosphere.coordinator.max-parallel` system property); extra calls queue, and a call still queued when its timeout expires returns a failure result. `pipeline()` executes calls in declaration order and aborts immediately on the first failure.

```java
@Prompt
public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
    // Fan out to research and finance simultaneously
    var results = fleet.parallel(
        fleet.call("research", "web_search", Map.of("query", message)),
        fleet.call("finance",  "market_data", Map.of("ticker", "ATMS"))
    );

    var researchText = results.get("research").textOr("no data");
    var financeText  = results.get("finance").textOr("no data");

    // Then run a sequential pipeline: draft -> review -> format
    var draft = fleet.call("drafter", "draft",  Map.of("context", researchText));
    var review = fleet.call("reviewer", "review", Map.of("draft", ""));
    var final_ = fleet.call("formatter", "format", Map.of("reviewed", ""));

    var report = fleet.pipeline(draft, review, final_);
    session.stream(report.textOr("Pipeline failed"));
}
```

`AgentCall` is a pure spec record (no side effects). It is created by `fleet.call()` and executed by `parallel()` or `pipeline()`. The same call spec can be reused across invocations.

## Gathered Fan-out

`fleet.parallel(Gather rule, AgentCall... calls)` fans out like `parallel()` but returns as soon as `rule` is satisfied or can no longer be, and cancels the branches still running: their worker is interrupted, which stops a dispatch waiting on its transport.

```java
var g = fleet.parallel(Gather.first().within(Duration.ofSeconds(20)),
        fleet.call("fast-analyst", "assess", Map.of("q", q)),
        fleet.call("deep-analyst", "assess", Map.of("q", q)),
        fleet.call("local-analyst", "assess", Map.of("q", q)));
if (g.satisfied()) {
    session.send(g.accepted().getFirst().text());
}
var quorum = fleet.parallel(Gather.atLeast(2).within(Duration.ofSeconds(30)), calls);
```

| Rule | Satisfied when | Unsatisfiable when |
|------|----------------|--------------------|
| `Gather.all()` | every branch succeeded | one branch failed |
| `Gather.first()` | one branch succeeded | every branch failed |
| `Gather.firstWhere(predicate)` | one result passes the `Predicate<AgentResult>` (it sees failed results too; a predicate that throws counts as not passing) | no result passed |
| `Gather.atLeast(n)` | `n` branches succeeded | fewer than `n` branches can still succeed |

`within(Duration)` returns a copy with a deadline (positive; `null` means the per-agent timeouts only). `atLeast(n)` needs `1 <= n <= calls.length`; no calls, a `null` call, an unknown agent or a non-positive deadline throw `IllegalArgumentException` before anything is dispatched.

The result is a `Gathered(satisfied, accepted, settled, superseded)` record. Every branch is settled when it is returned: `accepted` holds the results that counted toward the rule in completion order, `settled` maps every branch, in call order and keyed by the calls as given (`agent`, `agent#2`, ...), to its result, and `superseded` names the branches the gather cancelled while they were still running; a branch that had already finished keeps its own result. `satisfied` is `false` when the rule became unsatisfiable, the deadline expired, the run was cancelled (`fleet.isCancelled()`, e.g. the `@Prompt` turn of the fleet `forTurn` gives) or the calling thread was interrupted (its interrupt flag is restored). On a cancelled run nothing is dispatched.

The gather dispatches through the fleet's own `parallelCancellable()`, and `InterceptingAgentFleet` and `JournalingAgentFleet` forward that method to the fleet they wrap. So every branch passes the fleet interceptors (a governance deny is a failed branch, never dispatched), counts against `@Fleet(maxParallel)`, and is journaled: one `CoordinationStarted`, an `AgentDispatched` per branch, then `AgentCompleted`/`AgentFailed`, or `AgentSuperseded` (a child of the branch's `AgentDispatched`) for a cancelled loser. A runtime that ignores the interrupt may finish in the background; its result is discarded. The predicate form of `firstWhere` is Java only; branches are never streamed.

## Verified Plans (`@Orchestration`)

A coordinator can declare a plan instead of writing the dispatch by hand: a `Workflow` (from `atmosphere-verifier`) of delegates, fan-outs, conditionals and human gates. An `@Orchestration` method takes no parameter, may be static or not, and returns the plan; the `@Prompt` method runs it by name.

```java
@Coordinator(name = "analyst")
@Fleet({@AgentRef(type = ResearchAgent.class), @AgentRef(type = FinanceAgent.class),
        @AgentRef(value = "risk", required = false)})
public class Analyst {

    @Orchestration(name = "assess", controlFlow = ControlFlowMode.BRANCHING)
    Workflow assess() {
        return Workflow.of("Assess a company")
                .delegate("research", "search", Map.of("q", Workflow.ref("input.company")), "findings")
                .fanOut("views", FanOutNode.Rule.all().within(Duration.ofSeconds(30)),
                        Workflow.branch("finance", "audit", Map.of("on", Workflow.ref("findings")), "audit"),
                        Workflow.branch("risk", "score", Map.of("on", Workflow.ref("findings")), "risk"))
                .when("views.risk.score >= 80",
                        then -> then.approve("Proceed with a high-risk company?", Duration.ofHours(4)))
                .build();
    }

    @Prompt
    public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
        PlanOutcome outcome = fleet.execute("assess", Map.of("company", message), session);
        session.send(outcome.completed()
                ? String.valueOf(outcome.bindings().get("views"))
                : "stopped at " + outcome.failedStep() + ": " + outcome.reason());
    }
}
```

**Startup verification.** When the coordinator registers, each `@Orchestration` method is called once on the coordinator instance and its plan is verified by the `PlanVerifier`s on the class path (`ServiceLoader`; when it finds none, as in a native image built without the verifier module's service file, the verifier module's seven built-in verifiers, logged at INFO) against the application's plan policy when it published one, whose allowlist narrows the roster: a delegate is allowed only when that policy allows `agent.skill` or `agent.*` and the agent is an `@AgentRef` of the fleet (its taint rules, automata, capabilities and numeric invariants apply as they are). With no application policy, the policy allows `agent.*` for every `@AgentRef` of the fleet (an optional agent that is absent included). The plan's control-flow mode is the annotation's `controlFlow` (default `LINEAR_ONLY`, which refuses a conditional), in place of the application policy's. A method that takes a parameter or does not return `Workflow`, a method that throws or returns `null`, two plans of one name, a delegate to an agent outside the roster, a tool call, an empty verifier chain (only when even the built-ins cannot be built), or any violation fails the registration with an `IllegalStateException` that lists every reason, before the coordinator's handler, fleet or plans are registered. The startup log lists each verified plan (`orchestration 'assess' verified (4 steps, BRANCHING, agents: [research, finance, risk])`).

**Running a plan.** `fleet.execute(name, input, session)` runs the plan of that name; it is verified again before anything is dispatched. An unknown name dispatches nothing and returns a not-completed outcome with `failedStep == null`. `fleet.execute(workflow, input, session)` runs a plan built at run time (an LLM-written one, for instance) against the application's policy narrowing the roster (the roster alone when the application published none), and `fleet.execute(workflow, input, session, policy)` against the given policy. The steps run on the fleet the `@Prompt` method received, so its governance interceptors, journal, `maxParallel` permits, turn cancellation and durable steps apply to each dispatch. A fleet already bound to a turn runs the plan on that turn, whatever `session` is given; a fleet bound to none is bound to the turn of `session` with `forTurn` first (its cancellation, its durable run, and the desk bound to it, which never parks the turn). Run it on the `@Prompt` method's fleet for a gate that can park the run. A refused plan is logged at INFO with its reasons.

| Step | Builder | What it does |
|------|---------|--------------|
| Delegate | `delegate(agent, skill, args, binding)` | `agent(name).call(skill, args)`; `Workflow.ref("x")` arguments are resolved against the bindings so far (`input.<field>` reads the caller's input). Binds the result text; a failed result, or an agent that is not available, stops the plan. |
| Fan-out | `fanOut(binding, rule, Workflow.branch(...)...)` | `parallel(Gather, calls)` with the matching rule: `FanOutNode.Rule.all()`, `first()`, `firstWhere(condition)`, `atLeast(n)`, each with an optional `within(Duration)`. Each branch is a single delegate keyed by its own binding. Binds a map of each accepted branch's binding to its text, in branch order; an unsatisfied gather stops the plan. A `firstWhere` condition reads `success`, `text`, `agent`, `skill` and, when the text is JSON, `text.<field>`. |
| Conditional | `when(predicate, then)` / `when(predicate, then, otherwise)` | Evaluates one comparison (`name OP operand`, `OP` one of `== != <= >= < >`; a dotted name such as `views.risk.score` reads into a map or JSON text) over the bindings and runs one arm. Needs `ControlFlowMode.BRANCHING`. |
| Human gate | `approve(prompt, timeout, reviewers...)` | Asks the application's `HumanDesk` bound to the turn a yes/no question; only a `true` answer goes on. A refusal, a declined, expired or withdrawn question, or no desk fails the gate closed. |

`PlanOutcome(completed, bindings, failedStep, reason)` holds what the steps bound, in order, up to the step that stopped the plan; `binding(name, Type)` reads a binding as a type (JSON text or a map converted with Jackson), empty when it cannot. A step that fails never throws out of `execute`.

**Durability.** In a durable run, each delegate and fan-out branch is an `AGENT_CALL` step and each plan step is also marked as a `PLAN_STEP` in the run's effect journal. When a run is taken over after a crash, or wakes after a gate parked it, the `@Prompt` body runs again from its start: the plan's committed calls are replayed from the journal instead of being sent again, and only the rest runs live. A gate parks the run only on the desk bound on the `@Prompt` thread (the fleet the method received). A call an earlier drive committed replays even when its agent is no longer available or the turn is cancelled; only a live dispatch fails for those, and a fan-out gathers the same branches on every drive. Each step records `StepEntered` and `StepSettled` in the coordination journal, and each attempt at a step has its own `PLAN_STEP` marker, written after its `StepEntered`; a drive that runs a step again journals only what no earlier drive did (the `StepSettled` of an attempt that parked, both events for a new attempt after a failed one or a crash before the marker).

**The application's plan policy.** Publish a `org.atmosphere.verifier.policy.Policy` under the framework property `CoordinatorProcessor.PLAN_POLICY_PROPERTY` (`org.atmosphere.verifier.policy`) before the coordinators register. The Spring Boot starters (3 and 4) bridge a `Policy` bean: the single (or primary) one, else the one named `orchestrationPolicy`; with several and neither, none is bridged and a warning is logged. The Quarkus extensions (3 and 4) bridge a `Policy` CDI bean the same way (`@Named("orchestrationPolicy")` when there are several). An application policy narrows what a plan may delegate (an agent's skills it does not allow are refused, even for an agent on the roster); with none, plans are verified against the roster alone in the annotation's mode.

**Limits.** At most 256 calls are dispatched per run of a plan, each fan-out branch counting as one; the step that would exceed it stops the plan before dispatching. A fan-out branch is one delegate, not a sub-plan. A condition is a single comparison (no `&&`, `||`, `!`). Tool calls (`ToolCallNode`) are refused on a fleet: `WorkflowExecutor` runs those.

## Coordination Journal

The journal records the full execution graph of every coordination. It is discovered via `ServiceLoader` — drop `InMemoryCoordinationJournal` (or a custom implementation) into `META-INF/services/org.atmosphere.coordinator.journal.CoordinationJournal` and journaling activates automatically. `fleet.journal()` returns `CoordinationJournal.NOOP` when no journal is registered.

```java
@Prompt
public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
    var results = fleet.parallel(
        fleet.call("research", "search",  Map.of("q", message)),
        fleet.call("analyst",  "analyze", Map.of("q", message))
    );

    // Query the journal for all events involving the research agent
    var events = fleet.journal().query(CoordinationQuery.forAgent("research"));
    for (var event : events) {
        switch (event) {
            case CoordinationEvent.AgentCompleted e ->
                session.stream("research took " + e.duration().toMillis() + "ms");
            case CoordinationEvent.AgentFailed e ->
                session.stream("research failed: " + e.error());
            default -> {}
        }
    }

    session.stream(results.get("analyst").textOr("no result"));
}
```

### CoordinationEvent variants

| Event | Fields |
|-------|--------|
| `CoordinationStarted` | coordinationId, coordinatorName, timestamp |
| `AgentDispatched` | coordinationId, agentName, skill, args, timestamp |
| `AgentCompleted` | coordinationId, agentName, skill, resultText, duration, timestamp |
| `AgentFailed` | coordinationId, agentName, skill, error, duration, timestamp |
| `AgentSuperseded` | coordinationId, agentName, skill, duration, timestamp |
| `AgentEvaluated` | coordinationId, agentName, evaluatorName, score, passed, timestamp |
| `AgentActivityChanged` | coordinationId, agentName, activityType, detail, timestamp |
| `CoordinationCompleted` | coordinationId, totalDuration, agentCallCount, timestamp |
| `ForkCreated` | coordinationId (new), parentCoordinationId, parentEventId, reason, timestamp |
| `StepEntered` | coordinationId, stepPath, kind (`delegate`, `fan-out`, `conditional`, `human-gate`), timestamp |
| `StepSettled` | coordinationId, stepPath, outcome (`completed`, `then`/`else`, `approved`, or `failed: ...`), timestamp |

`CoordinationQuery` factory methods: `CoordinationQuery.all()`, `CoordinationQuery.forCoordination(id)`, `CoordinationQuery.forAgent(agentName)`. Null fields in a query are wildcards. Set `limit` to cap result count; `0` means unlimited.

### Inspector filtering

Add a `CoordinationJournalInspector` to suppress events before storage:

```java
journal.inspector(event ->
    !(event instanceof CoordinationEvent.AgentDispatched)); // skip dispatch noise
```

The `JournalingAgentFleet` decorator wraps the fleet transparently — all `parallel()`, `pipeline()`, and individual `agent().call()` paths record events automatically.

### Causal lineage (event-sourced runtime)

Every event is also recorded as an `EventEnvelope(eventId, parentEventId, event)` so consumers can reconstruct the causal DAG. The journal exposes a lineage-aware view alongside the flat event view:

```java
journal.recordEnveloped(EventEnvelope.childOf(parentId, event));
List<EventEnvelope> envelopes = journal.retrieveEnveloped(coordinationId);
```

`JournalingAgentFleet` threads the parent IDs through every dispatch path: `CoordinationStarted` → `AgentDispatched` → `AgentCompleted`/`AgentFailed` → `AgentEvaluated`. `route()` and `proxy.call()` paths emit roots (no surrounding `Started`). Legacy `record(event)` callers continue to work — events are wrapped as root envelopes with no parent.

### CoordinationProjection — DAG from log

`CoordinationProjection.from(journal, coordinationId)` builds a read-only causal DAG from the stored envelopes. Pure projection: no execution, no LLM calls.

```java
var projection = CoordinationProjection.from(journal, "ceo");
projection.walk((env, depth) -> {
    var pad = " ".repeat(depth * 2);
    System.out.println(pad + env.event().toLogLine());
});
// Aggregates
projection.agents();          // distinct agents participating
projection.failedDispatches();
projection.evaluations();
```

### Persistent backend — `FileCoordinationJournal`

Append-only NDJSON file, one JSON object per line, replays into an in-memory index on `start()`:

```java
var journal = new FileCoordinationJournal(Path.of("coord.ndjson"));
journal.start();
// ... record events ...
journal.stop();
// Process restart later — replay survives:
var sameJournal = new FileCoordinationJournal(Path.of("coord.ndjson"));
sameJournal.start();
var envelopes = sameJournal.retrieveEnveloped("ceo");  // full lineage restored
```

A malformed (truncated) final line from a JVM kill mid-append is logged and skipped — the rest of the file is still loaded.

### `CoordinationFork` — what-if branching

Branches a new coordination off any event in an existing one. The parent coordination is immutable; the fork is a peer with its own id and its own future.

```java
var fork = new CoordinationFork(journal);
var result = fork
    .from("ceo", parentEventId)
    .reason("try beta instead of alpha")
    .with(new AgentCall("beta", "answer", Map.of("q", "...")))
    .execute(fleet);
// result.newCoordinationId() identifies the forked branch
// CoordinationProjection.from(journal, result.newCoordinationId()) shows the alternate's events
```

Typical use cases: evaluation tooling (compare agent A vs B for a logged prompt), debugging (rewind to a decision point and rerun with different args), regression isolation (replay a flaky coordination with deterministic inputs).

## Agent Activity Streaming

`AgentActivity` is a sealed interface that models what an agent is doing right now. `DefaultAgentProxy` emits activity transitions at key lifecycle points — `Thinking` before dispatch and on each retry, `Retrying` during backoff, and `Completed`/`Failed` after the call resolves. Listeners receive these transitions in real time on the calling thread. (`Executing`, `CircuitOpen`, and `Evaluated` are emitted by other paths — `CircuitOpen` by `ResilientAgentProxy`, `Evaluated` by the journaling fleet.)

`StreamingActivityListener` converts each `AgentActivity` variant into an `AiEvent.AgentStep` event and delivers it to the client via `StreamingSession.emit()`. This means clients receive live agent progress over the same WebSocket/SSE connection without any additional wiring — the existing event pipeline (interceptors, filters, AG-UI bridge) processes activity events automatically.

Wire per-session streaming by calling `fleet.withActivityListener()` at the top of a `@Prompt` method:

```java
@Prompt
public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
    var liveFleet = fleet.withActivityListener(new StreamingActivityListener(session));

    var results = liveFleet.parallel(
        liveFleet.call("research", "web_search", Map.of("query", message)),
        liveFleet.call("analyst",  "analyze",    Map.of("query", message))
    );

    session.stream(results.get("analyst").textOr("no result"));
}
```

`withActivityListener()` returns a new fleet instance scoped to this call — the original fleet is unchanged and other concurrent sessions are unaffected.

Clients receive `agent-step` JSON events as agents progress:

```json
{"event":"agent-step","data":{"stepName":"thinking","description":"Agent 'research' is thinking...","data":{"agent":"research","skill":"web_search"}},"sessionId":"...","seq":1}
{"event":"agent-step","data":{"stepName":"completed","description":"Agent 'research' completed in 62ms","data":{"agent":"research","durationMs":62,"skill":"web_search"}},"sessionId":"...","seq":2}
```

### AgentActivity variants

| Variant | Fields | stepName on wire |
|---------|--------|-----------------|
| `Idle` | agentName, since | (not emitted) |
| `Thinking` | agentName, skill, since | `thinking` |
| `Executing` | agentName, skill, detail, since | `executing` |
| `WaitingForInput` | agentName, reason, since | `waiting-for-input` |
| `Retrying` | agentName, skill, attempt, maxAttempts, nextAttemptAt | `retrying` |
| `CircuitOpen` | agentName, reason, cooldownUntil | `circuit-open` |
| `Completed` | agentName, skill, elapsed | `completed` |
| `Failed` | agentName, skill, error, elapsed | `failed` |
| `Evaluated` | agentName, evaluatorName, score, passed, reason | `eval` |

`AgentActivityListener` is a `@FunctionalInterface` and is also discoverable via `ServiceLoader` — add it to `META-INF/services/org.atmosphere.coordinator.fleet.AgentActivityListener` to attach a global listener to all fleet instances. Per-session listeners registered via `withActivityListener()` stack on top of any ServiceLoader-discovered listeners.

## Result Evaluation

`ResultEvaluator` implementations are discovered via `ServiceLoader`. When journaling is active, `JournalingAgentFleet` auto-evaluates every successful agent result on a virtual thread and records an `AgentEvaluated` event. You can also call `fleet.evaluate()` explicitly to gate on quality scores synchronously.

```java
public class LengthEvaluator implements ResultEvaluator {

    @Override
    public Evaluation evaluate(AgentResult result, AgentCall originalCall) {
        var wordCount = result.text().split("\\s+").length;
        if (wordCount >= 50) {
            return Evaluation.pass(Math.min(1.0, wordCount / 200.0),
                    "Response has " + wordCount + " words");
        }
        return Evaluation.fail(wordCount / 50.0,
                "Too short: " + wordCount + " words (minimum 50)");
    }
}
```

Register via `META-INF/services/org.atmosphere.coordinator.evaluation.ResultEvaluator`.

Calling `evaluate()` explicitly in a `@Prompt` method:

```java
@Prompt
public void onPrompt(String message, AgentFleet fleet, StreamingSession session) {
    var call   = fleet.call("drafter", "draft", Map.of("topic", message));
    var result = fleet.agent("drafter").call("draft", Map.of("topic", message));

    var evals = fleet.evaluate(result, call);
    var passed = evals.stream().allMatch(Evaluation::passed);

    if (passed) {
        session.stream(result.text());
    } else {
        var reason = evals.stream()
                .filter(e -> !e.passed())
                .map(Evaluation::reason)
                .findFirst().orElse("quality check failed");
        session.error(new IllegalStateException(reason));
    }
}
```

`Evaluation` is a record: `score` (0.0–1.0), `passed`, `reason`, `metadata`. `Evaluation.pass(score, reason)` and `Evaluation.fail(score, reason)` are convenience factories.

## Remote Agents via Environment Variables

Transport is resolved automatically at startup. If an agent is registered in the same JVM, `LocalAgentTransport` is used (in-process, no HTTP). If the agent is remote, set an environment variable or system property:

```bash
# Environment variable (AGENT_<NAME>_URL, uppercase, hyphens become underscores)
export AGENT_FINANCE_URL=https://finance-agent.internal/a2a

# System property alternative
-Datmosphere.fleet.agents.finance.url=https://finance-agent.internal/a2a
```

```java
@Coordinator(name = "ceo")
@Fleet({
    @AgentRef(type = ResearchAgent.class),         // local — resolved in-JVM
    @AgentRef(value = "finance", required = false)  // remote — reads AGENT_FINANCE_URL
})
public class CeoCoordinator { ... }
```

When the env var is set, `A2aAgentTransport` is used: JSON-RPC 2.0 over HTTP for `call()`, SSE streaming for `stream()`, with automatic fallback to synchronous if streaming fails.

Optional agents (`required = false`) allow the coordinator to start even when the remote endpoint is unreachable. `fleet.available()` returns only currently reachable agents.

## Fleet Topology Logging

At startup, `CoordinatorProcessor` logs the resolved fleet:

```
Coordinator 'ceo' registered at /atmosphere/agent/ceo (v1.0.0, fleet: 2 agents, protocols: [a2a, mcp])
  ceo (v1.0.0)
  +-- research        (local, v1.0.0, weight=1, required)  [ResearchAgent]
  +-- finance         (remote, v2.0.0, weight=1, optional)
  orchestration 'assess' verified (4 steps, BRANCHING, agents: [research, finance])
```

Circular fleet dependencies (coordinator A manages coordinator B which manages A) are detected at startup and fail with a clear `IllegalStateException`.

## Key Components

| Class / Interface | Description |
|-------------------|-------------|
| `@Coordinator` | Marks a class as a coordinator; attributes: `name`, `skillFile`, `description`, `version`, `responseAs` (structured-output type), `responseAsOn` (`ProtocolSurface.A2A` / `AG_UI`: the protocol surfaces that also answer with that type; empty by default, `OPENAI` is refused because a coordinator serves no OpenAI-compatible surface), `journalFormat` (auto-emit journal as tool card), `humanInput` (offers the model the built-in `ask_human` tool, see the `atmosphere-ai` README, *Typed human input*) |
| `@Fleet` | Declares the set of agents this coordinator manages; `maxParallel` caps simultaneous sub-agent dispatches (default 16) |
| `@Orchestration` | Declares a verified plan the fleet runs by name (`fleet.execute(name, input, session)`); attributes: `name` (default: the method's name), `controlFlow` (default `LINEAR_ONLY`) |
| `Orchestrations` | The verified plans of one application: `Orchestrations.of(config).plan(coordinator, name)`, `plans()` |
| `@AgentRef` | Reference to a single agent by class (`type`) or name (`value`); attributes: `version`, `required`, `weight`, `maxRetries`, `circuitBreaker`, `timeoutMs` |
| `AgentFleet` | Injected into `@Prompt` methods; provides `agent()`, `agents()`, `available()`, `call()`, `parallel()`, `pipeline()`, `evaluate()`, `journal()` |
| `AgentProxy` | Proxy to a single agent; exposes `call()`, `callAsync()`, `stream()`, `isAvailable()`, `isLocal()`, `weight()` |
| `AgentCall` | Immutable record: pending call spec (`agentName`, `skill`, `args`) |
| `AgentResult` | Immutable record: `agentName`, `skillId`, `text`, `metadata`, `duration`, `success`; `textOr(fallback)` and `failure()` factory |
| `DefaultAgentFleet` | Default `AgentFleet` — parallel fan-out on virtual threads, pipeline with abort-on-failure |
| `CoordinatorProcessor` | `@AtmosphereAnnotation` processor; resolves fleet, wires journal/evaluators, registers protocol bridges |
| `CoordinationJournal` | SPI for execution journaling; `NOOP` constant when not active |
| `CoordinationEvent` | Sealed event hierarchy: `CoordinationStarted`, `AgentDispatched`, `AgentCompleted`, `AgentFailed`, `AgentSuperseded`, `AgentEvaluated`, `AgentHandoff`, `RouteEvaluated`, `CoordinationCompleted`, `AgentActivityChanged`, `CircuitStateChanged`, `CommitmentRecorded`, `ForkCreated`, `StepEntered`, `StepSettled` |
| `CoordinationQuery` | Record for filtering journal queries; factory methods `all()`, `forCoordination()`, `forAgent()` |
| `CoordinationJournalInspector` | Hook to filter events before recording; returning `false` discards the event |
| `InMemoryCoordinationJournal` | Thread-safe in-memory journal (`ConcurrentHashMap` + `CopyOnWriteArrayList`) |
| `JournalingAgentFleet` | Transparent `AgentFleet` decorator; records events and triggers auto-evaluation |
| `ResultEvaluator` | SPI for quality assessment; ServiceLoader-discovered |
| `Evaluation` | Record: `score` (0.0–1.0), `passed`, `reason`, `metadata`; `pass()` and `fail()` factories |
| `AgentActivity` | Sealed interface modeling an agent's current state; 9 record variants: `Idle`, `Thinking`, `Executing`, `WaitingForInput`, `Retrying`, `CircuitOpen`, `Completed`, `Failed`, `Evaluated` |
| `AgentActivityListener` | `@FunctionalInterface` SPI callback for activity state transitions; ServiceLoader-discoverable |
| `StreamingActivityListener` | Bridges `AgentActivity` transitions to `AiEvent.AgentStep` events via `StreamingSession.emit()` |
| `AgentTransport` | SPI for agent-to-agent communication |
| `LocalAgentTransport` | In-JVM transport via reflection on the A2A protocol handler |
| `A2aAgentTransport` | Remote transport: JSON-RPC 2.0 over HTTP, SSE streaming with sync fallback |

## Protocol Bridges

`CoordinatorProcessor` registers additional endpoints when the corresponding module is on the classpath. All detection is automatic — no configuration required.

| Module on classpath | Endpoint | Protocol |
|---------------------|----------|----------|
| `atmosphere-a2a` | `{basePath}/a2a` | A2A JSON-RPC 2.0 |
| `atmosphere-mcp` | `{basePath}/mcp` | Model Context Protocol |
| `atmosphere-agui` | `{basePath}/agui` | AG-UI SSE |
| `atmosphere-channels` | (channel bridge) | Atmosphere Channels |

The base path for a coordinator named `ceo` is `/atmosphere/agent/ceo`. The web endpoint (WebSocket/SSE) is always registered at the base path regardless of which optional modules are present.

## Configuration

Transport resolution uses environment variables and system properties:

```bash
# Remote agent URL — replace AGENT_NAME with uppercase agent name, hyphens as underscores
export AGENT_RESEARCH_URL=https://research.internal/a2a
export AGENT_RISK_ANALYSIS_URL=https://risk.internal/a2a   # hyphen -> underscore
```

```bash
# System property alternative (useful in containers)
-Datmosphere.fleet.agents.research.url=https://research.internal/a2a
```

The coordinator's own LLM settings follow the same environment variables as `atmosphere-ai`:

```bash
export LLM_MODE=remote
export LLM_MODEL=gemini-2.5-flash
export LLM_API_KEY=AIza...
```

See [atmosphere-ai README](../ai/README.md) for the full LLM configuration reference.

## Test Support

The module includes test stubs in `src/test` for exercising coordinator `@Prompt` methods without any infrastructure or LLM dependency.

### StubAgentFleet

Build a fleet with canned responses:

```java
var fleet = StubAgentFleet.builder()
    .agent("weather", "Sunny, 72F in Madrid")
    .agent("activities", "Visit Retiro Park, Prado Museum")
    .build();

// Call your @Prompt method directly
coordinator.onPrompt("What to do in Madrid?", fleet, session);
```

### StubAgentTransport

Builder with predicate matching for fine-grained control:

```java
var transport = StubAgentTransport.builder()
    .when("weather", "Sunny, 72F")
    .when("news", "No news today")
    .when(msg -> msg.startsWith("urgent"), "BREAKING: ...")
    .defaultResponse("I don't know")
    .unavailable()  // simulate unreachable agent
    .build();
```

### StubAgentRuntime

Stub `AgentRuntime` with `priority = Integer.MAX_VALUE` — wins auto-detection in tests:

```java
var runtime = StubAgentRuntime.builder()
    .when("weather", "Sunny and 72F")
    .when(msg -> msg.contains("joke"), "Why did the chicken...")
    .defaultResponse("I don't understand")
    .build();
```

### StubActivityListener

Captures `AgentActivity` events during a test for assertion:

```java
var listener = new StubActivityListener();
var proxy = new DefaultAgentProxy("weather", "1.0.0", 1, true, 2,
                                   transport, List.of(listener));
proxy.call("search", Map.of());

listener.assertTransition("weather", "Thinking", "Completed");
```

`assertTransition(agentName, expectedTypes...)` asserts that the named agent went through exactly the listed variant simple names, in order. `activitiesFor(agentName)` returns the raw list for custom assertions. `clear()` resets state between test cases.

### CoordinatorAssertions

Fluent assertions for `AgentResult`:

```java
CoordinatorAssertions.assertThat(result)
    .succeeded()
    .containsText("Madrid")
    .fromAgent("weather")
    .completedWithin(Duration.ofSeconds(5));
```

## Requirements

- Java 21+
- `atmosphere-runtime` (transitive)
- `atmosphere-ai` (transitive)
- `atmosphere-agent` (transitive)
- Optional: `atmosphere-a2a`, `atmosphere-mcp`, `atmosphere-agui`, `atmosphere-channels`
