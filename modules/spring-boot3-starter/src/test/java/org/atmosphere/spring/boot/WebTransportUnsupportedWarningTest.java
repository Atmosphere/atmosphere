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

import java.util.List;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * This starter has no WebTransport server, and Spring binds
 * {@code atmosphere.web-transport.*} to nothing without a word. An application
 * that enables it (samples/spring-boot-chat does, for the Spring Boot 4
 * starter) is told at startup that the setting has no effect here.
 */
class WebTransportUnsupportedWarningTest {

    private final WebApplicationContextRunner contextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AtmosphereAutoConfiguration.class));

    @Test
    void enablingWebTransportWarnsThatItIsIgnored() {
        var warnings = warningsWhileRunning(contextRunner.withPropertyValues(
                "atmosphere.web-transport.enabled=true", "atmosphere.web-transport.port=4443"));

        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0).getFormattedMessage())
                .contains("atmosphere.web-transport.enabled=true is ignored")
                .contains("no WebTransport");
    }

    @Test
    void noWarningWhenWebTransportIsNotEnabled() {
        assertThat(warningsWhileRunning(contextRunner)).isEmpty();
        assertThat(warningsWhileRunning(contextRunner.withPropertyValues(
                "atmosphere.web-transport.enabled=false"))).isEmpty();
    }

    private List<ILoggingEvent> warningsWhileRunning(WebApplicationContextRunner runner) {
        var logger = (Logger) LoggerFactory.getLogger(AtmosphereAutoConfiguration.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            runner.run(context -> assertThat(context).hasNotFailed());
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream()
                .filter(e -> e.getLevel() == Level.WARN
                        && e.getFormattedMessage().contains("web-transport"))
                .toList();
    }
}
