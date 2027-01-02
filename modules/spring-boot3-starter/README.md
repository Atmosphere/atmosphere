# Atmosphere Spring Boot 3 Starter

Auto-configuration for running Atmosphere on Spring Boot 3.5. It registers `AtmosphereServlet`, wires Spring DI into Atmosphere's object factory and exposes `AtmosphereFramework` and `RoomManager` as Spring beans. On Spring Boot 4, use [`atmosphere-spring-boot-starter`](../spring-boot-starter/README.md), which has features this one does not.

## Maven Coordinates

With the Atmosphere BOM imported, as the [Spring Boot 4 starter's README](../spring-boot-starter/README.md#maven-coordinates) shows:

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-spring-boot3-starter</artifactId>
</dependency>
```

Set `atmosphere.packages` to the packages that hold your Atmosphere annotations. [`samples/spring-boot-chat`](../../samples/spring-boot-chat/README.md) runs on this starter when it is built with `-Pspring-boot3`.

## Versions of Spring Boot 3.5

As of January 2027, the latest versions on Maven Central are Spring Boot 3.5.16, Spring Framework 6.2.19 and Spring Security 6.5.11, all published in June 2026. This starter is built and tested with them. Maven Central has no later version of any of them, so an advisory published since then is not fixed on this line: some of those for Spring Framework 6.2 are fixed in 6.2.20, which is not on Maven Central, and in Spring Framework 7, which Spring Boot 3.5 cannot use. The [main README](../../README.md) lists some of them, with what to avoid in an application. For the others, those of Spring Security 6.5 included, search the [GitHub Advisory Database](https://github.com/advisories?query=ecosystem%3Amaven+org.springframework). If you can, move to Spring Boot 4 and `atmosphere-spring-boot-starter`, the maintained path.

## What the Spring Boot 4 Starter Has in Addition

The main differences:

| Feature | On this starter |
|---------|-----------------|
| WebTransport over HTTP/3 (`atmosphere.web-transport.*`) | Ignored, with a warning in the log when it is enabled. Clients connect over WebSocket, SSE or long-polling |
| Governance views of the Console, and `/api/admin/governance/*` | Not served. Policies still apply |
| `atmosphere.auth.transport-enabled` | Ignored: a `TokenValidator` bean protects the transport as well as the admin endpoints |
| Governance metrics, and the Kafka and Postgres sinks of the governance audit | Not configured for you |
| Workspace, Rooms, Checkpoints, Interactions and Verifier tabs of the Console, and the routes they read | Not served |

`/api/console/info` reports these views as absent, so the Console shows no tab for them and does not request them.

## MCP Apps in the Console

`atmosphere.mcp-sandbox-origin` names an origin, other than the application's own, from which the Console loads the sandbox page of an [MCP App](../mcp/README.md#mcp-apps-sep-1865), such as `https://mcp-sandbox.example.com`. That origin has to serve `/atmosphere/console/sandbox.html`. Without it, the Console uses the `localhost` / `127.0.0.1` sibling in development, and its own origin under an opaque sandbox elsewhere.

## Requirements

- Java 21+
- Spring Boot 3.5
