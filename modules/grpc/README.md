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
