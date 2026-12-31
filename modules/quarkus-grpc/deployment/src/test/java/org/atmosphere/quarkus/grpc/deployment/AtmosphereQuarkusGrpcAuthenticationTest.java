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
package org.atmosphere.quarkus.grpc.deployment;

import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.quarkus.test.QuarkusExtensionTest;

import jakarta.enterprise.inject.spi.CDI;

import org.atmosphere.auth.TokenValidator;
import org.atmosphere.grpc.proto.AtmosphereMessage;
import org.atmosphere.grpc.proto.AtmosphereServiceGrpc;
import org.atmosphere.interceptor.AuthInterceptor;
import org.atmosphere.quarkus.grpc.runtime.AtmosphereQuarkusGrpcLifecycle;
import org.atmosphere.quarkus.runtime.LazyAtmosphereConfigurator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The {@link AuthInterceptor} of a Quarkus application decides on the calls of its gRPC server too. */
class AtmosphereQuarkusGrpcAuthenticationTest {

    @RegisterExtension
    static final QuarkusExtensionTest TEST = new QuarkusExtensionTest()
            .withApplicationRoot(jar -> jar.addClass(AtmosphereQuarkusGrpcAuthenticationTest.class))
            .overrideConfigKey("quarkus.atmosphere.packages", "org.atmosphere.quarkus.grpc.deployment")
            .overrideConfigKey("quarkus.http.test-port", "0")
            .overrideConfigKey("quarkus.atmosphere.grpc.enabled", "true")
            .overrideConfigKey("quarkus.atmosphere.grpc.port", "0");

    @Test
    void aCallNeedsATokenTheApplicationAccepts() {
        assertEquals("ACK", subscribe(null), "without an AuthInterceptor every client is served");

        LazyAtmosphereConfigurator.getFramework().interceptor(new AuthInterceptor(token ->
                token.equals("alice") ? new TokenValidator.Valid(token) : new TokenValidator.Invalid()));

        assertEquals("UNAUTHENTICATED", subscribe(null));
        assertEquals("UNAUTHENTICATED", subscribe("mallory"));
        assertEquals("ACK", subscribe("alice"));
    }

    private static String subscribe(String token) {
        int port = CDI.current().select(AtmosphereQuarkusGrpcLifecycle.class).get().port();
        ManagedChannel channel = NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().build();
        try {
            var metadata = new Metadata();
            if (token != null) {
                metadata.put(Metadata.Key.of("X-Atmosphere-Auth", Metadata.ASCII_STRING_MARSHALLER), token);
            }
            return AtmosphereServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                    .subscribe(AtmosphereMessage.newBuilder().setTopic("/chat").build()).next().getType().name();
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode().name();
        } finally {
            channel.shutdownNow();
        }
    }
}
