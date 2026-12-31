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
package org.atmosphere.spring.boot;

import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import org.atmosphere.auth.TokenValidator;
import org.atmosphere.grpc.AtmosphereGrpcServer;
import org.atmosphere.grpc.proto.AtmosphereMessage;
import org.atmosphere.grpc.proto.AtmosphereServiceGrpc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** The application's {@link TokenValidator} bean decides on the calls of its gRPC server too. */
@SpringBootTest(classes = GrpcAuthenticationTest.App.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"atmosphere.grpc.enabled=true", "atmosphere.grpc.port=0"})
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class GrpcAuthenticationTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class App {
        @Bean
        TokenValidator tokenValidator() {
            return token -> token.equals("alice") ? new TokenValidator.Valid(token) : new TokenValidator.Invalid();
        }
    }

    @Autowired
    private AtmosphereGrpcServer server;

    @Test
    void aCallNeedsATokenTheApplicationAccepts() {
        assertThat(subscribe(null)).isEqualTo("UNAUTHENTICATED");
        assertThat(subscribe("mallory")).isEqualTo("UNAUTHENTICATED");
        assertThat(subscribe("alice")).isEqualTo("ACK");
    }

    private String subscribe(String token) {
        var channel = ManagedChannelBuilder.forAddress("localhost", server.port()).usePlaintext().build();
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
