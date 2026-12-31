/*
 * Copyright 2008-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.atmosphere.wasync.transport;

import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.atmosphere.grpc.proto.AtmosphereMessage;
import org.atmosphere.grpc.proto.AtmosphereServiceGrpc;
import org.atmosphere.grpc.proto.MessageType;
import org.atmosphere.wasync.Decoder;
import org.atmosphere.wasync.Event;
import org.atmosphere.wasync.FunctionResolver;
import org.atmosphere.wasync.Options;
import org.atmosphere.wasync.Request;
import org.atmosphere.wasync.Socket;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * {@link org.atmosphere.wasync.Transport} implementation using gRPC bidirectional streaming.
 *
 * <p>Connects to an {@code AtmosphereService} gRPC server and uses a single
 * bidirectional stream for subscribe/unsubscribe and message exchange.</p>
 */
public class GrpcTransport extends AbstractTransport {

    private static final Set<String> SECURE = Set.of("https", "wss", "grpcs");

    /** Headers gRPC sets itself, and those of an HTTP/1.1 connection, which HTTP/2 refuses. */
    private static final Set<String> RESERVED = Set.of("content-type", "content-length", "te", "user-agent", "host",
            "connection", "transfer-encoding", "upgrade", "keep-alive", "proxy-connection");
    private static final Pattern NAME = Pattern.compile("[0-9a-z_.-]+");
    private static final Pattern VALUE = Pattern.compile("[\\x20-\\x7e]*");

    private volatile ManagedChannel channel;
    private volatile StreamObserver<AtmosphereMessage> requestObserver;
    private final ReentrantLock observerLock = new ReentrantLock();
    private volatile String topic;
    private List<Decoder<?, ?>> decoders = List.of();
    private FunctionResolver resolver = FunctionResolver.DEFAULT;

    public GrpcTransport(Options options) {
    }

    @Override
    public Request.TRANSPORT name() {
        return Request.TRANSPORT.GRPC;
    }

    /**
     * Connect to the gRPC server at the given URI and subscribe to the request path as topic.
     */
    public CompletableFuture<Void> connect(URI uri, Request request) {
        this.decoders = request.decoders();
        this.resolver = request.functionResolver();

        var host = uri.getHost();
        var port = uri.getPort() > 0 ? uri.getPort() : 443;
        this.topic = uri.getPath() != null ? uri.getPath() : "/";

        var builder = ManagedChannelBuilder.forAddress(host, port);
        // The headers of the request, a token among them, go over this connection.
        if (uri.getScheme() != null && SECURE.contains(uri.getScheme().toLowerCase(Locale.ROOT))) {
            builder.useTransportSecurity();
        } else {
            builder.usePlaintext();
        }
        ManagedChannel ch = builder.build();

        try {
            var stub = AtmosphereServiceGrpc.newStub(ch)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata(request)));

            var future = new CompletableFuture<Void>();

            requestObserver = stub.stream(new StreamObserver<>() {
                @Override
                public void onNext(AtmosphereMessage message) {
                    switch (message.getType()) {
                        case ACK -> {
                            if (status == Socket.STATUS.INIT) {
                                status = Socket.STATUS.OPEN;
                                dispatchEvent(Event.OPEN, message.getTrackingId());
                                future.complete(null);
                                if (connectFuture != null) {
                                    connectFuture.complete(null);
                                }
                            }
                        }
                        case MESSAGE -> {
                            var payload = message.getPayload();
                            if (!payload.isEmpty()) {
                                dispatchMessage(Event.MESSAGE, payload, decoders, resolver);
                            } else if (!message.getBinaryPayload().isEmpty()) {
                                dispatchMessage(Event.MESSAGE_BYTES,
                                        message.getBinaryPayload().toByteArray(), decoders, resolver);
                            }
                        }
                        case ERROR -> {
                            var err = new RuntimeException(message.getPayload());
                            onThrowable(err);
                        }
                        case HEARTBEAT -> logger.trace("Heartbeat received");
                        default -> logger.debug("Unhandled message type: {}", message.getType());
                    }
                }

                @Override
                public void onError(Throwable t) {
                    onThrowable(t);
                    future.completeExceptionally(t);
                }

                @Override
                public void onCompleted() {
                    logger.debug("gRPC stream completed by server");
                    status = Socket.STATUS.CLOSE;
                    dispatchEvent(Event.CLOSE, "server completed stream");
                }
            });

            this.channel = ch;

            // Send SUBSCRIBE message with the request URI path as topic
            var subscribe = AtmosphereMessage.newBuilder()
                    .setType(MessageType.SUBSCRIBE)
                    .setTopic(topic)
                    .build();
            observerLock.lock();
            try {
                requestObserver.onNext(subscribe);
            } finally {
                observerLock.unlock();
            }

            return future;
        } catch (Exception e) {
            ch.shutdownNow();
            throw e;
        }
    }

    /** The headers of the request, such as its token, as the metadata of the call. */
    private Metadata metadata(Request request) {
        var metadata = new Metadata();
        request.headers().forEach((name, values) -> {
            var key = name.toLowerCase(Locale.ROOT);
            // Binary metadata has another format.
            if (key.endsWith(Metadata.BINARY_HEADER_SUFFIX) || key.startsWith("grpc-") || RESERVED.contains(key)
                    || !NAME.matcher(key).matches()) {
                logger.debug("Header {} is not sent over gRPC", name);
                return;
            }
            for (var value : values) {
                if (value == null || !VALUE.matcher(value).matches()) {
                    logger.warn("A value of header {} cannot be sent over gRPC", name);
                } else {
                    metadata.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value);
                }
            }
        });
        return metadata;
    }

    /**
     * Send a text message via the gRPC stream.
     */
    public CompletableFuture<Void> sendText(String text) {
        if (requestObserver == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("gRPC stream not connected"));
        }
        observerLock.lock();
        try {
            var builder = AtmosphereMessage.newBuilder()
                    .setType(MessageType.MESSAGE)
                    .setPayload(text);
            if (topic != null) {
                builder.setTopic(topic);
            }
            var msg = builder.build();
            requestObserver.onNext(msg);
            return CompletableFuture.completedFuture(null);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        } finally {
            observerLock.unlock();
        }
    }

    @Override
    public void close() {
        status = Socket.STATUS.CLOSE;
        if (requestObserver != null) {
            observerLock.lock();
            try {
                requestObserver.onCompleted();
            } catch (Exception e) {
                logger.debug("Error completing gRPC stream", e);
            } finally {
                observerLock.unlock();
            }
        }
        if (channel != null) {
            try {
                channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                channel.shutdownNow();
            }
        }
    }
}
