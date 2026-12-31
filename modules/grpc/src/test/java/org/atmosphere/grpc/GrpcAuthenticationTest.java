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

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.atmosphere.auth.TokenRefresher;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.cpr.FrameworkConfig;
import org.atmosphere.grpc.proto.AtmosphereMessage;
import org.atmosphere.grpc.proto.AtmosphereServiceGrpc;
import org.atmosphere.grpc.proto.MessageType;
import org.atmosphere.interceptor.AuthInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.security.Principal;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The application's {@link AuthInterceptor} decides on gRPC calls, over a real server. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class GrpcAuthenticationTest {

    private static final String TOKEN = "X-Atmosphere-Auth";
    private static final Principal NAMELESS = () -> null;

    private AtmosphereFramework framework;
    private AtmosphereGrpcServer server;
    private ManagedChannel channel;

    @BeforeEach
    void setUp() throws Exception {
        framework = new AtmosphereFramework();
        framework.init();
        start(AtmosphereGrpcServer.builder());
    }

    @AfterEach
    void tearDown() {
        stop();
        framework.destroy();
    }

    private void start(AtmosphereGrpcServer.Builder builder) throws Exception {
        server = builder.framework(framework).port(0).build();
        server.start();
        channel = ManagedChannelBuilder.forAddress("localhost", server.port()).usePlaintext().build();
    }

    private void stop() {
        channel.shutdownNow();
        server.close();
    }

    /** Installed once the server runs, as an application that is still starting does. */
    private AuthInterceptor secure() {
        TokenValidator validator = token -> switch (token) {
            case "alice", "bob" -> new TokenValidator.Valid(token);
            case "expired", "expired-for-good" -> new TokenValidator.Expired();
            case "nothing" -> null;
            case "nobody" -> new TokenValidator.Valid((Principal) null, java.util.Map.of());
            case "nameless" -> new TokenValidator.Valid(NAMELESS, java.util.Map.of());
            case "fails" -> throw new NoClassDefFoundError("a missing library");
            case "throws" -> throw new IllegalStateException("cannot read the token");
            default -> new TokenValidator.Invalid();
        };
        TokenRefresher refresher = token -> token.equals("expired") ? Optional.of("alice") : Optional.empty();
        var auth = new AuthInterceptor(validator, refresher);
        framework.interceptor(auth);
        return auth;
    }

    private Channel as(String header, String value) {
        var metadata = new Metadata();
        metadata.put(Metadata.Key.of(header, Metadata.ASCII_STRING_MARSHALLER), value);
        return ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    private static AtmosphereMessage message(MessageType type, String trackingId) {
        return AtmosphereMessage.newBuilder().setType(type).setTopic("/chat").setPayload("hello")
                .setTrackingId(trackingId).build();
    }

    /** The tracking id of the first answer to a Subscribe, or the status that ended the call. */
    private static String subscribe(Channel channel) {
        try {
            return AtmosphereServiceGrpc.newBlockingStub(channel)
                    .subscribe(message(MessageType.SUBSCRIBE, "")).next().getTrackingId();
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode().name();
        }
    }

    private static String send(Channel channel, String trackingId) {
        try {
            return AtmosphereServiceGrpc.newBlockingStub(channel)
                    .send(message(MessageType.MESSAGE, trackingId)).getType().name();
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode().name();
        }
    }

    private static String stream(Channel channel) throws Exception {
        var answer = new CompletableFuture<String>();
        var requests = AtmosphereServiceGrpc.newStub(channel).stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                answer.complete(message.getType().name());
            }

            @Override
            public void onError(Throwable t) {
                answer.complete(Status.fromThrowable(t).getCode().name());
            }

            @Override
            public void onCompleted() {
                answer.complete("COMPLETED");
            }
        });
        requests.onNext(message(MessageType.SUBSCRIBE, ""));
        return answer.get(10, TimeUnit.SECONDS);
    }

    private void assertRefused(Channel channel) throws Exception {
        assertEquals("UNAUTHENTICATED", stream(channel));
        assertEquals("UNAUTHENTICATED", subscribe(channel));
        assertEquals("UNAUTHENTICATED", send(channel, "any"));
        assertTrue(server.processor().getChannels().isEmpty(), "a refused call opens nothing");
        assertNull(framework.getBroadcasterFactory().lookup("/chat", false), "nor names a broadcaster");
    }

    @Test
    void aCallWithoutATokenIsRefused() throws Exception {
        var auth = secure();
        assertRefused(channel);
        assertEquals(3, auth.totalRejected());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mallory", "expired-for-good", "nothing", "nobody", "throws", "fails", " "})
    void aCallWhoseTokenIsNotAcceptedIsRefused(String token) throws Exception {
        secure();
        assertRefused(as(TOKEN, token));
    }

    @Test
    void anAcceptedTokenIdentifiesTheConnection() throws Exception {
        var auth = secure();
        assertEquals("ACK", stream(as(TOKEN, "alice")));
        var id = subscribe(as("Authorization", "Bearer alice"));

        var request = server.processor().getChannel(id).resource().getRequest();
        assertEquals("alice", ((Principal) request.getAttribute(FrameworkConfig.AUTH_PRINCIPAL)).getName());
        assertEquals(auth.tokenValidator(), request.getAttribute(FrameworkConfig.AUTH_VALIDATOR));
    }

    @Test
    void aClientSendsOnItsOwnConnectionOnly() {
        secure();
        var id = subscribe(as(TOKEN, "alice"));

        assertEquals("ACK", send(as(TOKEN, "alice"), id));
        assertEquals("NOT_FOUND", send(as(TOKEN, "bob"), id));
        assertEquals("UNAUTHENTICATED", send(channel, id));
    }

    @Test
    void anExpiredTokenIsRefreshed() {
        var auth = secure();
        var refreshed = new AtomicReference<String>();
        var id = subscribe(ClientInterceptors.intercept(as(TOKEN, "expired"), new ClientInterceptor() {
            @Override
            public <Q, A> io.grpc.ClientCall<Q, A> interceptCall(MethodDescriptor<Q, A> method, CallOptions options,
                                                                 Channel next) {
                return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, options)) {
                    @Override
                    public void start(Listener<A> listener, Metadata headers) {
                        super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                            @Override
                            public void onHeaders(Metadata answer) {
                                refreshed.set(answer.get(GrpcAuthentication.REFRESHED));
                                super.onHeaders(answer);
                            }
                        }, headers);
                    }
                };
            }
        }));

        assertTrue(server.processor().getChannel(id) != null, id);
        assertEquals("alice", refreshed.get());
        assertEquals(1, auth.totalRefreshed());
    }

    @Test
    void anApplicationWithoutAuthenticationServesEveryone() throws Exception {
        assertEquals("ACK", stream(channel));
        assertEquals("ACK", send(channel, subscribe(channel)));
    }

    @Test
    void aServerMayAuthenticateItsCallsItself() throws Exception {
        secure();
        stop();
        start(AtmosphereGrpcServer.builder().authenticate(false));
        assertEquals("ACK", stream(channel));
    }

    @Test
    void aServiceHostedElsewhereDoesNotSkipTheAuthentication() throws Exception {
        secure();
        var service = new AtmosphereGrpcService(server.processor());
        var bare = ServerBuilder.forPort(0).addService(service).build().start();
        var secured = ServerBuilder.forPort(0).addService(service.definition()).build().start();
        var toBare = ManagedChannelBuilder.forAddress("localhost", bare.getPort()).usePlaintext().build();
        var toSecured = ManagedChannelBuilder.forAddress("localhost", secured.getPort()).usePlaintext().build();
        try {
            assertRefused(toBare);
            var own = ServerBuilder.forPort(0).addService(new AtmosphereGrpcService(server.processor(), false))
                    .build().start();
            var toOwn = ManagedChannelBuilder.forAddress("localhost", own.getPort()).usePlaintext().build();
            try {
                assertEquals("ACK", stream(toOwn), "its server authenticates in another way");
            } finally {
                toOwn.shutdownNow();
                own.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
            for (var open : server.processor().getChannels()) {
                server.processor().close(open);
            }
            framework.getBroadcasterFactory().remove("/chat");
            assertRefused(toSecured);
            var metadata = new Metadata();
            metadata.put(GrpcAuthentication.TOKEN, "alice");
            assertEquals("ACK", stream(ClientInterceptors.intercept(toSecured,
                    MetadataUtils.newAttachHeadersInterceptor(metadata))));
        } finally {
            toBare.shutdownNow();
            toSecured.shutdownNow();
            bare.shutdownNow();
            secured.shutdownNow();
        }
    }

    @Test
    void anotherPrincipalWithoutANameIsNotTheSame() {
        secure();
        var id = subscribe(as(TOKEN, "nameless"));
        assertEquals("ACK", send(as(TOKEN, "nameless"), id));
        assertEquals("NOT_FOUND", send(as(TOKEN, "alice"), id));
    }

    @Test
    void everyAuthInterceptorHasToAcceptTheToken() throws Exception {
        secure();
        framework.interceptor(new AuthInterceptor(token -> new TokenValidator.Invalid()) { });
        assertRefused(as(TOKEN, "alice"));
    }

    @Test
    void anApplicationThatStopsServesNobody() throws Exception {
        secure();
        assertEquals("UNAUTHENTICATED", stream(channel));
        framework.interceptors().clear();
        assertEquals("UNAUTHENTICATED", stream(channel));
        assertEquals("UNAUTHENTICATED", stream(as(TOKEN, "alice")));
    }

    @Test
    void aStreamOpenedBeforeTheAuthenticationWasInstalledIsClosed() throws Exception {
        var answers = new LinkedBlockingQueue<String>();
        var requests = AtmosphereServiceGrpc.newStub(channel).stream(new StreamObserver<>() {
            @Override
            public void onNext(AtmosphereMessage message) {
                answers.add(message.getType().name() + message.getTrackingId());
            }

            @Override
            public void onError(Throwable t) {
                answers.add("ERROR");
            }

            @Override
            public void onCompleted() {
                answers.add("COMPLETED");
            }
        });
        requests.onNext(message(MessageType.SUBSCRIBE, ""));
        var id = answers.poll(10, TimeUnit.SECONDS).substring("ACK".length());

        secure();
        assertEquals("NOT_FOUND", send(as(TOKEN, "bob"), id));
        requests.onNext(message(MessageType.SUBSCRIBE, "").toBuilder().setTopic("/secret").build());

        assertEquals("COMPLETED", answers.poll(10, TimeUnit.SECONDS));
        assertNull(framework.getBroadcasterFactory().lookup("/secret", false));
        assertTrue(server.processor().getChannels().isEmpty());
    }

    @Test
    void aRefreshedTokenIsSentWithACallThatFails() {
        secure();
        var failure = assertThrows(StatusRuntimeException.class, () -> AtmosphereServiceGrpc
                .newBlockingStub(as(TOKEN, "expired")).send(message(MessageType.MESSAGE, "unknown")));
        assertEquals(Status.Code.NOT_FOUND, failure.getStatus().getCode());
        assertEquals("alice", failure.getTrailers().get(GrpcAuthentication.REFRESHED));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailureOfTheApplicationIsNotOneOfItsClient(boolean secured) throws Exception {
        if (secured) {
            secure();
        }
        stop();
        start(AtmosphereGrpcServer.builder().handler(new GrpcHandlerAdapter() {
            @Override
            public void onOpen(GrpcChannel channel) {
                throw Status.RESOURCE_EXHAUSTED.asRuntimeException();
            }
        }));
        assertEquals("RESOURCE_EXHAUSTED", stream(secured ? as(TOKEN, "alice") : channel));
    }

    @Test
    void theRequestOfAConnectionIsSharedByThreads() throws Exception {
        var request = server.processor().getChannel(subscribe(channel)).resource().getRequest();
        try (var threads = Executors.newFixedThreadPool(8)) {
            var tasks = IntStream.range(0, 8).mapToObj(t -> threads.submit(() ->
                    IntStream.range(0, 5_000).forEach(i -> request.setAttribute(t + "-" + i, i)))).toList();
            for (var task : tasks) {
                task.get(20, TimeUnit.SECONDS);
            }
        }
        for (int t = 0; t < 8; t++) {
            for (int i = 0; i < 5_000; i++) {
                assertEquals(i, request.getAttribute(t + "-" + i));
            }
        }
    }

    @Test
    void anApplicationThatStopsBeforeItsFirstCallServesNobody() throws Exception {
        secure();
        stop();
        start(AtmosphereGrpcServer.builder());
        framework.interceptors().clear();
        assertEquals("UNAUTHENTICATED", stream(channel));
    }

    @Test
    void aStoppedApplicationServesNobody() throws Exception {
        secure();
        framework.destroy();
        assertEquals("UNAVAILABLE", stream(channel));
    }

    @Test
    void anAuthInterceptorWithoutAValidatorAcceptsNobody() throws Exception {
        framework.interceptor(new AuthInterceptor());
        assertRefused(as(TOKEN, "alice"));
    }

    /** What LinkedList does when an interceptor is added while it is copied. */
    @Test
    void anInterceptorAddedDuringTheLookupDoesNotFailIt() {
        var copies = new java.util.concurrent.atomic.AtomicInteger();
        var changing = new java.util.LinkedList<org.atmosphere.cpr.AtmosphereInterceptor>() {
            private static final long serialVersionUID = 1L;

            @Override
            public Object[] toArray() {
                if (copies.incrementAndGet() == 1) {
                    throw new ArrayIndexOutOfBoundsException(size());
                }
                return super.toArray();
            }
        };
        changing.add(new AuthInterceptor(token -> new TokenValidator.Invalid()));
        var starting = new AtmosphereFramework() {
            @Override
            public java.util.LinkedList<org.atmosphere.cpr.AtmosphereInterceptor> interceptors() {
                return changing;
            }
        };
        assertTrue(new GrpcAuthentication(starting).required());
        assertEquals(2, copies.get());
    }
}
