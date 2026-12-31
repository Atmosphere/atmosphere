# Atmosphere gRPC Transport

Bidirectional streaming transport for Atmosphere using grpc-java. Clients can subscribe, publish, and receive messages over gRPC alongside WebSocket, SSE, and long-polling clients on the same Broadcaster.

## Maven Coordinates

```xml
<dependency>
    <groupId>org.atmosphere</groupId>
    <artifactId>atmosphere-grpc</artifactId>
    <version>${project.version}</version>
</dependency>
```

## Quick Start

### Standalone gRPC Server

```java
var framework = new AtmosphereFramework();

try (var server = AtmosphereGrpcServer.builder()
        .framework(framework)
        .port(9090)
        .handler(new MyGrpcHandler())
        .build()) {
    server.start();
    server.awaitTermination();
}
```

### Spring Boot

```yaml
atmosphere:
  grpc:
    enabled: true
    port: 9090
```

### Topics

A message's `topic` is the id of a broadcaster. A client may name any broadcaster of the application,
rooms and endpoint paths included, except the ones the framework keeps for itself, under
`/__atmosphere/`: a message of a stream that names one is not handled and is answered with an `ERROR`
message for that topic (the stream goes on), and a `Subscribe` or `Send` call fails with
`PERMISSION_DENIED`.

### Authentication

An application that has an `AuthInterceptor` (on Spring Boot, a `TokenValidator` bean) applies it to
its gRPC calls. A client sends its token in the `X-Atmosphere-Auth` metadata of the call, or as
`Authorization: Bearer <token>`; without one that the validator accepts, the call fails with
`UNAUTHENTICATED`.

- The token is checked when the call starts, once for a stream, as for a WebSocket. Install the
  `AuthInterceptor` before the server starts: a connection opened before it goes on receiving
  broadcasts until it sends something or ends.
- An expired token goes through the `TokenRefresher`; the new one is sent back in the
  `X-Atmosphere-Auth-Refresh` metadata of the response, or in its trailers when the call is refused or answered with an error.
- Only the validator and the refresher of an `AuthInterceptor` apply, and every one registered on the
  framework has to accept the token. An interceptor registered for a single handler, or what a subclass
  adds in `inspect`, does not: a topic such a handler alone protects is open to gRPC clients.
- A `GrpcHandler` finds the principal in the request of `channel.resource()`, under
  `FrameworkConfig.AUTH_PRINCIPAL`.
- `Send` is accepted only from the principal that opened the connection it names.
- The other interceptors of the application do not run on gRPC calls, and an authenticated client may
  still name any topic, as above. The reflection service needs no token; turn it off with
  `enableReflection(false)`.

Without an `AuthInterceptor` every client is served, and a server that has no `ServerInterceptor`
either logs a warning when it starts, unless it is built with `authenticate(false)`. To
authenticate the calls in another way, add a `ServerInterceptor` with `interceptor(...)`, and call
`authenticate(false)` if the application also has an `AuthInterceptor` that must not apply here.

To host `AtmosphereGrpcService` in a gRPC server of your own, add `service.definition()` to it: the
bare service refuses every call of an application that has an `AuthInterceptor`. If your server
authenticates the calls itself, create it with `new AtmosphereGrpcService(processor, false)`. Code
that calls `GrpcProcessor.open` directly authenticates its clients itself.

## Key Classes

| Class | Purpose |
|-------|---------|
| `AtmosphereGrpcServer` | Builder and lifecycle for embedded gRPC server |
| `GrpcHandler` | User-facing callback interface for gRPC events |
| `GrpcHandlerAdapter` | Default no-op implementation of `GrpcHandler` |
| `GrpcChannel` | Wraps gRPC stream + AtmosphereResource |

## Full Documentation

See <https://atmosphere.github.io/docs/reference/grpc/> for complete documentation.

## Samples

- [gRPC Chat](../../samples/grpc-chat/)

## Requirements

- Java 21+
- `atmosphere-runtime` (transitive)
- grpc-java 1.71+
