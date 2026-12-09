# atmosphere-sandbox-floo

Floo backend for the `atmosphere-sandbox` SPI. Floo runs isolated
code-execution sandboxes through its API: a sandbox's files live in a
workspace, and a micro-VM attaches only while a command runs, so the
sandbox keeps its files, env, and id between machines. Floo offers a
7-day free trial.

This module is a third-party backend in the sense of the
`atmosphere-sandbox` README: it ships outside `atmosphere-sandbox`
itself, depends only on that module plus the JDK (`java.net.http`),
and registers through
`META-INF/services/org.atmosphere.ai.sandbox.SandboxProvider`, so
applications select it by name (`floo`) or through
`Sandboxes.select(IsolationTier.REMOTE)` without ever constructing
the provider directly.

## Configuration

| Setting | System property | Environment variable | Default |
|---------|-----------------|----------------------|---------|
| API key | `atmosphere.sandbox.floo.api-key` | `FLOO_KEY` | none |
| API base URL | `atmosphere.sandbox.floo.base-url` | `FLOO_SANDBOX_URL` | `https://api.getfloo.com` |

`isAvailable()` reports honestly (Runtime Truth, Invariant #5): it
returns `false` when no API key is configured, and `create` fails
hard with a message naming the missing key instead of falling back
to another backend.

## Usage

```java
try (var sandbox = Sandboxes.select(IsolationTier.REMOTE)
        .create("debian-slim", SandboxLimits.DEFAULT, Map.of())) {
    sandbox.writeFile(Path.of("/workspace/hello.py"), "print('hello')\n");
    var result = sandbox.exec(List.of("python3", "/workspace/hello.py"),
            Duration.ofMinutes(1));
    System.out.println(result.stdout());
}
```

Or annotation-driven, like the Docker backend:
`@SandboxTool(backend = "floo", image = "debian-slim")`.

## Capability notes

- `exec` is argv-form end to end, matching the SPI contract: the
  command list is sent as a JSON array, never joined into a shell
  string.
- `SandboxLimits` map to the create call (`cpu`, `memory_bytes`,
  `timeout_seconds`, and network egress on/off from the
  `NetworkPolicy`); per-call `exec` timeouts override the wall time.
- `expose`, `snapshot`, and `hibernate` keep the `Sandbox` interface
  defaults (unsupported) in this first version.
- End-to-end verification against the live Floo sandbox API needs a
  real `FLOO_KEY`; the request/response mapping is modeled on the
  Floo sandbox API as exercised by the official `floo-sandbox`
  Python SDK.
