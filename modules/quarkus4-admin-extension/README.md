# Atmosphere Quarkus Admin Extension

Quarkus extension for the Atmosphere Admin control plane. Adds a real-time dashboard, REST API, and WebSocket event stream to any Quarkus + Atmosphere application.

## Maven Coordinates

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-quarkus4-admin-extension</artifactId>
    <version>${project.version}</version>
</dependency>
```

You also need a Quarkus REST implementation for the admin endpoints:

```xml
<dependency>
    <groupId>io.quarkus</groupId>
    <artifactId>quarkus-rest-jackson</artifactId>
</dependency>
```

## What You Get

| URL | Description |
|-----|-------------|
| `/admin/` | Real-time dashboard UI with live event feed |
| `/api/admin/overview` | System overview JSON |
| `/api/admin/*` | Full REST API (37 endpoints) |
| `/atmosphere/admin/events` | WebSocket event stream (via Atmosphere) |

The dashboard is at `/admin/` (not `/atmosphere/admin/`) because Quarkus routes `/atmosphere/*` through the Atmosphere servlet.

## Quarkus Feature

The extension registers as `atmosphere-admin` in Quarkus:

```
Installed features: [atmosphere, atmosphere-admin, cdi, rest, rest-jackson, ...]
```

## How It Works

- **`AdminProducer`** — CDI `@Produces @Singleton` bean that creates `AtmosphereAdmin` after the framework initializes
- **`AdminResource`** — Jakarta REST `@Path("/api/admin")` resource with all endpoints
- **`AdminProcessor`** — `@BuildStep` processor that registers CDI beans, reflection targets, and Jandex indexing
- **Dashboard HTML** — served automatically from `META-INF/resources/admin/`
- **Event stream** — `AdminEventHandler` registered as an Atmosphere handler at `/atmosphere/admin/events`. Everybody
  receives it by default. With `atmosphere.admin.http-read-auth-required=true` a caller needs the value of
  `atmosphere.admin.auth.token`, in the `X-Atmosphere-Auth` header or query parameter, or an identity of Quarkus
  Security's, with the role when `atmosphere.admin.required-role` is set. Anybody else is answered `401` or `403` over
  HTTP, and has its WebSocket closed. See [Event Stream](../admin/README.md#event-stream)

## REST API

A subset of the Spring Boot admin module's surface (37 endpoints here vs. 63 in Spring) — see [atmosphere-admin README](../admin/README.md) for the full endpoint reference.

## Requirements

- Quarkus 4.0.1+, the version it is built and tested against
- `atmosphere-quarkus4-extension` (transitive)
- `atmosphere-admin` (transitive)
- A Quarkus REST implementation (`quarkus-rest-jackson` recommended)
