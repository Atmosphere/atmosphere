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
package org.atmosphere.grpc;

import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.stub.StreamObserver;
import org.atmosphere.cpr.InternalChannels;
import org.atmosphere.grpc.proto.AtmosphereMessage;
import org.atmosphere.grpc.proto.AtmosphereServiceGrpc;
import org.atmosphere.grpc.proto.MessageType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * gRPC service implementation that extends the generated {@link AtmosphereServiceGrpc.AtmosphereServiceImplBase}.
 *
 * <p>Provides three RPCs:
 * <ul>
 *   <li>{@code Stream} — bidirectional streaming for native gRPC clients</li>
 *   <li>{@code Subscribe} — server-streaming, browser-compatible via Connect / gRPC-Web</li>
 *   <li>{@code Send} — unary, browser-compatible via Connect / gRPC-Web</li>
 * </ul>
 */
public class AtmosphereGrpcService extends AtmosphereServiceGrpc.AtmosphereServiceImplBase {

    private static final Logger logger = LoggerFactory.getLogger(AtmosphereGrpcService.class);

    private final GrpcProcessor processor;
    private final boolean authenticate;

    /**
     * A service hosted by another server than {@link AtmosphereGrpcServer} refuses
     * every call of an application that has an
     * {@link org.atmosphere.interceptor.AuthInterceptor}: use {@link #definition} there.
     */
    public AtmosphereGrpcService(GrpcProcessor processor) {
        this(processor, true);
    }

    /**
     * @param processor    handles the calls
     * @param authenticate whether the application's {@link org.atmosphere.interceptor.AuthInterceptor},
     *                     when it has one, decides on the calls; {@code false} only for a server
     *                     that authenticates them in another way
     * @since 4.0.86
     */
    public AtmosphereGrpcService(GrpcProcessor processor, boolean authenticate) {
        this.processor = processor;
        this.authenticate = authenticate;
    }

    /**
     * This service with the application's {@link org.atmosphere.interceptor.AuthInterceptor}
     * applied to its calls, to add to a gRPC server.
     *
     * @return what to give {@link io.grpc.ServerBuilder#addService(ServerServiceDefinition)}
     * @since 4.0.86
     */
    public ServerServiceDefinition definition() {
        return authenticate
                ? ServerInterceptors.intercept(this, processor.authentication())
                : bindService();
    }

    @Override
    public StreamObserver<AtmosphereMessage> stream(StreamObserver<AtmosphereMessage> responseObserver) {
        if (unauthenticated(responseObserver)) {
            return new StreamObserver<>() {
                @Override
                public void onNext(AtmosphereMessage message) {
                    // The call has already failed.
                }

                @Override
                public void onError(Throwable t) {
                    logger.trace("Refused gRPC stream ended", t);
                }

                @Override
                public void onCompleted() {
                    // The call has already failed.
                }
            };
        }
        var channel = processor.open(responseObserver);

        return new StreamObserver<>() {
            /** Closed here rather than by the client, whose own end of the stream may still follow. */
            private boolean closed;

            @Override
            public void onNext(AtmosphereMessage message) {
                if (closed) {
                    return;
                }
                if (authenticate && channel.caller() == null && processor.authentication().required()) {
                    // Opened before the application installed its AuthInterceptor.
                    logger.debug("Channel {} was opened without credentials; it is closed", channel.uuid());
                    closed = true;
                    processor.close(channel);
                    return;
                }
                try {
                    processor.onMessage(channel, message);
                } catch (Exception e) {
                    logger.error("Error processing message on channel {}", channel.uuid(), e);
                    if (channel.handler() != null) {
                        channel.handler().onError(channel, e);
                    }
                }
            }

            @Override
            public void onError(Throwable t) {
                if (closed) {
                    return;
                }
                logger.error("gRPC stream error on channel {}", channel.uuid(), t);
                if (channel.handler() != null) {
                    channel.handler().onError(channel, t);
                }
                processor.close(channel);
            }

            @Override
            public void onCompleted() {
                if (closed) {
                    return;
                }
                processor.close(channel);
            }
        };
    }

    @Override
    public void subscribe(AtmosphereMessage request, StreamObserver<AtmosphereMessage> responseObserver) {
        if (unauthenticated(responseObserver) || refused(request, responseObserver)) {
            return;
        }
        var channel = processor.open(responseObserver);

        // Force the message type to SUBSCRIBE regardless of what the client sent
        var subscribeMsg = request.toBuilder()
                .setType(MessageType.SUBSCRIBE)
                .setTrackingId(channel.uuid())
                .build();

        try {
            processor.onMessage(channel, subscribeMsg);
            logger.debug("Web client {} subscribed to topic {} via Connect/gRPC-Web",
                    channel.uuid(), request.getTopic());
        } catch (Exception e) {
            logger.error("Error processing subscribe on channel {}", channel.uuid(), e);
            processor.close(channel);
            responseObserver.onError(io.grpc.Status.INTERNAL
                    .withDescription(e.getMessage()).asRuntimeException());
        }
        // Response stream stays open — messages arrive via the Broadcaster → GrpcAsyncIOWriter
    }

    @Override
    public void send(AtmosphereMessage request, StreamObserver<AtmosphereMessage> responseObserver) {
        if (unauthenticated(responseObserver) || refused(request, responseObserver)) {
            return;
        }
        var trackingId = request.getTrackingId();
        var channel = processor.getChannel(trackingId);

        // The client names the channel it sends on: another caller's is not told from one that does not exist.
        if (channel == null || !sameCaller(channel)) {
            responseObserver.onError(io.grpc.Status.NOT_FOUND
                    .withDescription("No channel found for tracking_id: " + trackingId)
                    .asRuntimeException());
            return;
        }

        var message = request.toBuilder()
                .setType(MessageType.MESSAGE)
                .build();

        try {
            processor.onMessage(channel, message);
            var ack = AtmosphereMessage.newBuilder()
                    .setType(MessageType.ACK)
                    .setTopic(request.getTopic())
                    .setTrackingId(trackingId)
                    .build();
            responseObserver.onNext(ack);
            responseObserver.onCompleted();
        } catch (Exception e) {
            logger.error("Error processing send on channel {}", channel.uuid(), e);
            responseObserver.onError(io.grpc.Status.INTERNAL
                    .withDescription(e.getMessage()).asRuntimeException());
        }
    }

    private static boolean sameCaller(GrpcChannel channel) {
        var caller = GrpcAuthentication.caller();
        return channel.caller() == null ? caller == null : channel.caller().is(caller);
    }

    /** Fails a call that reached this service without going through the application's authentication. */
    private boolean unauthenticated(StreamObserver<AtmosphereMessage> responseObserver) {
        if (!authenticate || GrpcAuthentication.caller() != null || !processor.authentication().required()) {
            return false;
        }
        responseObserver.onError(io.grpc.Status.UNAUTHENTICATED
                .withDescription("Authentication required").asRuntimeException());
        return true;
    }

    /** Fails a call whose topic names a channel the framework keeps for itself. */
    private static boolean refused(AtmosphereMessage request, StreamObserver<AtmosphereMessage> responseObserver) {
        if (!InternalChannels.isInternal(request.getTopic())) {
            return false;
        }
        logger.debug("Refused a call on reserved topic {}", request.getTopic());
        responseObserver.onError(io.grpc.Status.PERMISSION_DENIED
                .withDescription(GrpcProcessor.RESERVED_TOPIC).asRuntimeException());
        return true;
    }
}
