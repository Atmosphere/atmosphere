# atmosphere-a2a

Agent-to-Agent (A2A) protocol support for Atmosphere `@Agent`s. When
`atmosphere-a2a` is on the classpath, every `@Agent` automatically exposes an
A2A JSON-RPC endpoint (default `{basePath}/a2a`) and serves a discovery
**AgentCard** at `/.well-known/agent-card.json` (the A2A v1.0.0 well-known path)
and at the pre-1.0 `/.well-known/agent.json`. A2A clients can then call
`SendMessage` / `SendStreamingMessage` to invoke the agent, and
`GetExtendedAgentCard` to enumerate its skills. The pre-1.0 slash names
(`message/send`, `tasks/get`, `agent/authenticatedExtendedCard`, ...) are still
accepted as aliases, with a deprecation `WARN` the first time each one is seen.

The implementation targets A2A **v1.0.0** (typed `securitySchemes`, structured
`AgentProvider`, `signatures`, `supportedInterfaces`).

The card is built with the endpoint path (`supportedInterfaces[].url` such as
`/atmosphere/a2a`); when it is served, a relative URL is made absolute against
the request's scheme, host, port and context path, since v1.0.0 requires an
absolute interface URL. Behind a TLS-terminating proxy, have the container honor
the forwarded headers (Spring Boot: `server.forward-headers-strategy`) or the
URL carries the proxy-to-app scheme and host. A card signed with
`org.atmosphere.a2a.signCards` is served exactly as signed, because rewriting its
URLs would break the signature; give such an agent an absolute
`@Agent(endpoint = ...)` if its clients need an absolute URL.

## ⚠️ Security: the A2A endpoint is unauthenticated by default

`SendMessage` drives the agent — **LLM dispatch and tool execution** — so the
A2A inbound endpoint is a mutating surface. Like every Atmosphere transport, it
ships with **no framework-enforced authentication**: the framework registers the
handler with no auth interceptor and delegates authentication to the deployer
(servlet container, Spring Security, or an API gateway), consistent with
Correctness Invariant #6 ("never ship insecure defaults without a startup
warning").

**In production you MUST front the A2A endpoint with authentication.** A startup
`WARN` is emitted for every A2A endpoint registered without a declared security
scheme:

```
A2A endpoint '/agent/a2a' for agent 'support-bot' is exposed WITHOUT
authentication — SendMessage and SendStreamingMessage (and their pre-1.0 aliases
message/send, message/stream) invoke the agent (LLM dispatch + tool execution)
for any caller. Front it with auth ... and declare
org.atmosphere.a2a.securityScheme=bearer|apiKey so the served AgentCard is honest.
```

### Declaring the security scheme

Once you front the endpoint with auth, declare the scheme so the served
AgentCard honestly tells clients what credential to present. The framework does
**not** enforce the scheme (your gateway/filter does) — it relays the declared
contract onto the card (Correctness Invariant #5: advertise only what is true;
here, what the deployer declares they enforce).

| Init parameter | Default | Effect |
|----------------|---------|--------|
| `org.atmosphere.a2a.securityScheme` | *(unset)* | `bearer` or `apiKey` — advertised on the AgentCard's `securitySchemes` + `securityRequirements`. Unset/unknown leaves the card open and keeps the startup warning. |
| `org.atmosphere.a2a.apiKeyHeader` | `X-API-Key` | Header name for the `apiKey` scheme. |
| `org.atmosphere.a2a.suppressAuthWarning` | `false` | Set `true` once auth is enforced out-of-band to silence the startup warning. |

Spring Boot example (`application.yml`):

```yaml
atmosphere:
  init-params:
    org.atmosphere.a2a.securityScheme: bearer
```

The agent is then responsible for the actual enforcement — e.g. a Spring
Security filter chain requiring a bearer token on the `/**/a2a` path.

### Defense in depth already present

Even unauthenticated, two controls limit blast radius (but are **not** a
substitute for fronting the endpoint with auth):

- **Governance runs on the A2A path.** `SendMessage` dispatches through the
  shared `AiPipeline`, so any installed `GovernancePolicy` (deny rules, tool
  approval, guardrails) is enforced and fails closed.
- **A skill handler is never run past a gate it declares.** An `@AgentSkillHandler`
  method is invoked directly, so the AI tool annotations `@RequiresApproval` and
  `@Authorize` cannot be applied to it: an A2A call has nobody to ask and presents no
  role. A handler that carries one of them stays on the agent card and every task for
  it fails (one `WARN` at startup names it). Tools the skill's own prompt calls pass
  the tool gates inside its turn.
- **An approval is answered from the context that parked it.** A tool approval or
  an intent confirmation waits for `/__approval/<id>/approve` or `/deny` sent with
  the `contextId` of the task that asked; a message of another context leaves it
  pending. An answer nothing waits for in its context fails its own task; it is
  never sent to the model as a prompt. The `contextId` is the client's, so this keeps out a caller who only
  learned the approval id: it does not authenticate the approver.
- **Task access uses unguessable capability tokens.** Task ids are
  server-generated random UUIDs; `GetTask` / `CancelTask` require knowing
  the id, and `ListTasks` requires a `contextId`.

## Other card decorations

| Init parameter | Default | Effect |
|----------------|---------|--------|
| `org.atmosphere.a2a.signCards` | `false` | Sign the served AgentCard with an ephemeral Ed25519 key (tamper-detection; key rotates on restart). |
| `org.atmosphere.a2a.pushNotifications` | `false` | Enable webhook push notifications on terminal task state. |

## Sample

See [`samples/spring-boot-a2a-agent`](../../samples/spring-boot-a2a-agent) for a
runnable A2A agent. **That sample ships without auth for local demonstration** —
read its README's security note before exposing it beyond localhost.
