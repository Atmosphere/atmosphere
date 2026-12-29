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

import io.grpc.ManagedChannel;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.grpc.proto.AtmosphereMessage;
import org.atmosphere.grpc.proto.AtmosphereServiceGrpc;
import org.atmosphere.grpc.proto.MessageType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GrpcIntegrationTest {

    private io.grpc.Server server;
    private ManagedChannel clientChannel;
    private GrpcProcessor processor;
    private AtmosphereFramework framework;
    private final CopyOnWriteArrayList<String> handlerMessages = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<GrpcChannel> openedChannels = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<GrpcChannel> closedChannels = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        framework = new AtmosphereFramework();
        framework.init();

        var handler = new GrpcHandlerAdapter() {
            @Override
            public void onOpen(GrpcChannel channel) {
                openedChannels.add(channel);
            }

            @Override
            public void onMessage(GrpcChannel channel, String message) {
                handlerMessages.add(message);
            }

            @Override
            public void onClose(GrpcChannel channel) {
                closedChannels.add(channel);
            }
        };

        processor = new GrpcProcessor(framework, handler);
        var service = new AtmosphereGrpcService(processor);

        var serverName = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .addService(service)
                .build()
                .start();

        clientChannel = InProcessChannelBuilder.forName(serverName)
                .directExecutor()
                .build();
    }

    @AfterEach
    void tearDown() {
        clientChannel.shutdownNow();
        server.shutdownNow();
    }

    @Test
    void clientConnectsAndReceivesAckOnSubscribe() throws Exception {
        var responses = new CopyOnWriteArrayList<AtmosphereMessage>();
        var latch = new CountDownLatch(1);

        var stub = AtmosphereServiceGrpc.newStub(clientChannel);
        var requestObserver = stub.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                responses.add(message);
                latch.countDown();
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        });

        // Subscribe to a topic
        requestObserver.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.SUBSCRIBE)
                .setTopic("/chat")
                .build());

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Should receive ACK");
        assertEquals(1, responses.size());
        assertEquals(MessageType.ACK, responses.get(0).getType());
        assertEquals("/chat", responses.get(0).getTopic());

        requestObserver.onCompleted();
    }

    @Test
    void clientSendsMessageAndHandlerReceivesIt() throws Exception {
        var stub = AtmosphereServiceGrpc.newStub(clientChannel);
        var requestObserver = stub.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        });

        // Send a text message
        requestObserver.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.MESSAGE)
                .setPayload("hello from client")
                .build());

        // Allow processing
        Thread.sleep(200);

        assertFalse(handlerMessages.isEmpty(), "Handler should receive message");
        assertEquals("hello from client", handlerMessages.get(0));

        requestObserver.onCompleted();
    }

    @Test
    void heartbeatReturnsPong() throws Exception {
        var responses = new CopyOnWriteArrayList<AtmosphereMessage>();
        var latch = new CountDownLatch(1);

        var stub = AtmosphereServiceGrpc.newStub(clientChannel);
        var requestObserver = stub.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                if (message.getType() == MessageType.HEARTBEAT) {
                    responses.add(message);
                    latch.countDown();
                }
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        });

        requestObserver.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.HEARTBEAT)
                .build());

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Should receive heartbeat pong");
        assertEquals(MessageType.HEARTBEAT, responses.get(0).getType());

        requestObserver.onCompleted();
    }

    @Test
    void onOpenCalledWhenClientConnects() throws Exception {
        var latch = new CountDownLatch(1);

        var stub = AtmosphereServiceGrpc.newStub(clientChannel);
        var requestObserver = stub.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                latch.countDown();
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        });

        // Send heartbeat to trigger some interaction
        requestObserver.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.HEARTBEAT)
                .build());

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(1, openedChannels.size());

        requestObserver.onCompleted();
    }

    @Test
    void onCloseCalledWhenClientCompletes() throws Exception {
        var completedLatch = new CountDownLatch(1);

        var stub = AtmosphereServiceGrpc.newStub(clientChannel);
        var requestObserver = stub.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
                completedLatch.countDown();
            }
        });

        // Complete the client stream
        requestObserver.onCompleted();

        assertTrue(completedLatch.await(5, TimeUnit.SECONDS));
        // Give processor time to handle close
        Thread.sleep(200);

        assertEquals(1, closedChannels.size());
    }

    @Test
    void multipleClientsGetIndependentChannels() throws Exception {
        var latch = new CountDownLatch(2);

        var stub1 = AtmosphereServiceGrpc.newStub(clientChannel);
        var stub2 = AtmosphereServiceGrpc.newStub(clientChannel);

        var observer1 = stub1.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                latch.countDown();
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        });

        var observer2 = stub2.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                latch.countDown();
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        });

        // Both send heartbeats
        observer1.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.HEARTBEAT)
                .build());
        observer2.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.HEARTBEAT)
                .build());

        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertEquals(2, openedChannels.size());

        // Verify different UUIDs
        var uuid1 = openedChannels.get(0).uuid();
        var uuid2 = openedChannels.get(1).uuid();
        assertFalse(uuid1.equals(uuid2), "Each client should get a unique channel UUID");

        observer1.onCompleted();
        observer2.onCompleted();
    }

    @Test
    void subscribeAndBroadcastMessageDeliveredToSubscriber() throws Exception {
        var responses = new CopyOnWriteArrayList<AtmosphereMessage>();
        var ackLatch = new CountDownLatch(1);
        var broadcastLatch = new CountDownLatch(1);

        var stub = AtmosphereServiceGrpc.newStub(clientChannel);
        var requestObserver = stub.stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                responses.add(message);
                if (message.getType() == MessageType.ACK) {
                    ackLatch.countDown();
                } else if (message.getType() == MessageType.MESSAGE
                        && (message.getPayload().contains("broadcast message")
                            || message.getBinaryPayload().toStringUtf8().contains("broadcast message"))) {
                    broadcastLatch.countDown();
                }
            }

            @Override
            public void onError(Throwable t) {
            }

            @Override
            public void onCompleted() {
            }
        });

        // Subscribe to /chat
        requestObserver.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.SUBSCRIBE)
                .setTopic("/chat")
                .build());

        assertTrue(ackLatch.await(5, TimeUnit.SECONDS), "Should receive ACK for subscribe");

        // Send a message to /chat topic to broadcast
        requestObserver.onNext(AtmosphereMessage.newBuilder()
                .setType(MessageType.MESSAGE)
                .setTopic("/chat")
                .setPayload("broadcast message")
                .build());

        // The broadcaster writes through AtmosphereResponseImpl which sends
        // HTTP headers first, then the actual payload as separate writes.
        assertTrue(broadcastLatch.await(5, TimeUnit.SECONDS),
                "Should receive broadcast message; got: " + responses);

        requestObserver.onCompleted();
    }

    @Test
    void subscribedChannelsAreSuspendedBeforeJoiningTheirTopic() throws Exception {
        // Every gRPC subscribe logged "DefaultBroadcaster: AtmosphereResource
        // <uuid> is not suspended ... Suspend first": the processor added the
        // channel's resource to the topic without ever suspending it.
        var broadcasterLogger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(org.atmosphere.cpr.DefaultBroadcaster.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        broadcasterLogger.addAppender(appender);
        try {
            // The server-streaming Subscribe a browser reaches over Connect.
            var connectAck = new CountDownLatch(1);
            var connectFrames = new CopyOnWriteArrayList<AtmosphereMessage>();
            AtmosphereServiceGrpc.newStub(clientChannel).subscribe(AtmosphereMessage.newBuilder()
                    .setType(MessageType.SUBSCRIBE)
                    .setTopic("/suspended")
                    .build(), new StreamObserver<>() {
                        @Override
                        public void onNext(AtmosphereMessage message) {
                            connectFrames.add(message);
                            if (message.getType() == MessageType.ACK) {
                                connectAck.countDown();
                            }
                        }

                        @Override
                        public void onError(Throwable t) {
                        }

                        @Override
                        public void onCompleted() {
                        }
                    });
            assertTrue(connectAck.await(5, TimeUnit.SECONDS), "Subscribe must be acknowledged");

            // The bidirectional Stream a native client uses.
            var streamAck = new CountDownLatch(1);
            var requestObserver = AtmosphereServiceGrpc.newStub(clientChannel).stream(new StreamObserver<>() {
                @Override
                public void onNext(AtmosphereMessage message) {
                    if (message.getType() == MessageType.ACK) {
                        streamAck.countDown();
                    }
                }

                @Override
                public void onError(Throwable t) {
                }

                @Override
                public void onCompleted() {
                }
            });
            requestObserver.onNext(AtmosphereMessage.newBuilder()
                    .setType(MessageType.SUBSCRIBE)
                    .setTopic("/suspended")
                    .build());
            assertTrue(streamAck.await(5, TimeUnit.SECONDS), "Stream subscribe must be acknowledged");

            var warnings = appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("is not suspended"))
                    .toList();
            assertEquals(java.util.List.of(), warnings,
                    "no topic may receive a gRPC channel before it is suspended");
            for (var channel : processor.getChannels()) {
                assertTrue(channel.resource().isSuspended(),
                        "channel " + channel.uuid() + " must be suspended once subscribed");
            }

            // Delivery still works: a message on the topic reaches the Connect subscriber.
            requestObserver.onNext(AtmosphereMessage.newBuilder()
                    .setType(MessageType.MESSAGE)
                    .setTopic("/suspended")
                    .setPayload("after-suspend")
                    .build());
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (connectFrames.stream().noneMatch(m -> m.getPayload().contains("after-suspend"))
                    && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(connectFrames.stream().anyMatch(m -> m.getPayload().contains("after-suspend")),
                    "the Connect subscriber must receive the topic broadcast; got: " + connectFrames);
            requestObserver.onCompleted();
        } finally {
            broadcasterLogger.detachAppender(appender);
        }
    }

    // --- the framework's internal channels ---------------------------------

    private static final String CHANNEL = "/__atmosphere/approvals";

    /** What the channel's broadcaster was given, as a relay listens to it. */
    private CopyOnWriteArrayList<Object> channelTraffic() {
        var seen = new CopyOnWriteArrayList<Object>();
        framework.getBroadcasterFactory().lookup(CHANNEL, true)
                .addBroadcasterListener(new org.atmosphere.cpr.BroadcasterListenerAdapter() {
                    @Override
                    public void onMessage(org.atmosphere.cpr.Broadcaster b, org.atmosphere.cpr.Deliver deliver) {
                        seen.add(deliver.getMessage());
                    }
                });
        return seen;
    }

    private static final class Recorder implements StreamObserver<AtmosphereMessage> {
        final CopyOnWriteArrayList<AtmosphereMessage> messages = new CopyOnWriteArrayList<>();
        final java.util.concurrent.CompletableFuture<Throwable> error = new java.util.concurrent.CompletableFuture<>();

        @Override
        public void onNext(AtmosphereMessage message) {
            messages.add(message);
        }

        @Override
        public void onError(Throwable t) {
            error.complete(t);
        }

        @Override
        public void onCompleted() {
            error.complete(null);
        }
    }

    private static AtmosphereMessage message(MessageType type, String topic) {
        return AtmosphereMessage.newBuilder().setType(type).setTopic(topic).setPayload("forged").build();
    }

    @Test
    void aStreamCannotPublishToSubscribeToOrLeaveAnInternalChannel() {
        var traffic = channelTraffic();
        var recorder = new Recorder();
        var request = AtmosphereServiceGrpc.newStub(clientChannel).stream(recorder);

        request.onNext(message(MessageType.MESSAGE, CHANNEL));
        request.onNext(message(MessageType.SUBSCRIBE, CHANNEL));
        request.onNext(message(MessageType.UNSUBSCRIBE, CHANNEL));

        assertEquals(java.util.List.of(), traffic);
        assertTrue(handlerMessages.isEmpty(), "nor is it handed to the application");
        assertTrue(framework.getBroadcasterFactory().lookup(CHANNEL, false).getAtmosphereResources().isEmpty());
        assertEquals(java.util.List.of(MessageType.ERROR, MessageType.ERROR, MessageType.ERROR),
                recorder.messages.stream().map(AtmosphereMessage::getType).toList());
        assertEquals(CHANNEL, recorder.messages.get(0).getTopic());

        request.onNext(message(MessageType.SUBSCRIBE, "/chat"));
        assertEquals(MessageType.ACK, recorder.messages.get(3).getType(), "the stream goes on");
        request.onCompleted();
    }

    @Test
    void aSubscribeCannotCreateAnInternalChannel() {
        var request = AtmosphereServiceGrpc.newStub(clientChannel).stream(new Recorder());
        request.onNext(message(MessageType.SUBSCRIBE, "/__atmosphere/anything"));
        org.junit.jupiter.api.Assertions.assertNull(
                framework.getBroadcasterFactory().lookup("/__atmosphere/anything", false));
        request.onCompleted();
    }

    @Test
    void theSubscribeCallRefusesAnInternalChannel() throws Exception {
        channelTraffic();
        var recorder = new Recorder();
        AtmosphereServiceGrpc.newStub(clientChannel).subscribe(message(MessageType.SUBSCRIBE, CHANNEL), recorder);

        assertEquals(java.util.List.of(), recorder.messages);
        assertEquals(io.grpc.Status.Code.PERMISSION_DENIED,
                io.grpc.Status.fromThrowable(recorder.error.get(5, TimeUnit.SECONDS)).getCode());
        assertTrue(processor.getChannels().isEmpty(), "and leaves no connection behind");
        assertTrue(framework.getBroadcasterFactory().lookup(CHANNEL, false).getAtmosphereResources().isEmpty());
    }

    @Test
    void theSendCallRefusesAnInternalChannel() throws Exception {
        var traffic = channelTraffic();
        var request = AtmosphereServiceGrpc.newStub(clientChannel).stream(new Recorder());
        var recorder = new Recorder();
        AtmosphereServiceGrpc.newStub(clientChannel).send(message(MessageType.MESSAGE, CHANNEL).toBuilder()
                .setTrackingId(openedChannels.get(0).uuid()).build(), recorder);

        assertEquals(java.util.List.of(), traffic);
        assertEquals(java.util.List.of(), recorder.messages, "not acknowledged");
        assertEquals(io.grpc.Status.Code.PERMISSION_DENIED,
                io.grpc.Status.fromThrowable(recorder.error.get(5, TimeUnit.SECONDS)).getCode());
        request.onCompleted();
    }

    /** Topics are matched exactly: a topic that only looks like the channel is another broadcaster. */
    @Test
    void aSpellingVariantReachesAnotherBroadcaster() {
        var traffic = channelTraffic();
        var request = AtmosphereServiceGrpc.newStub(clientChannel).stream(new Recorder());
        for (var topic : java.util.List.of("//__atmosphere/approvals", "/__ATMOSPHERE/approvals",
                "/%5F_atmosphere/approvals", "__atmosphere/approvals", " /__atmosphere/approvals")) {
            request.onNext(message(MessageType.SUBSCRIBE, topic));
            request.onNext(message(MessageType.MESSAGE, topic));
        }
        assertEquals(java.util.List.of(), traffic);
        assertTrue(framework.getBroadcasterFactory().lookup(CHANNEL, false).getAtmosphereResources().isEmpty());
        request.onCompleted();
    }
}
