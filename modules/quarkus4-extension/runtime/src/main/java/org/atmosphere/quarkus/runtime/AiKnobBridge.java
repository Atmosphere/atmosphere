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
package org.atmosphere.quarkus.runtime;

import io.quarkus.arc.Arc;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.spi.Bean;
import jakarta.inject.Singleton;
import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.ai.resume.ParkedRuns;
import org.atmosphere.cpr.AtmosphereFramework;
import org.eclipse.microprofile.config.ConfigProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Creates the application's {@link AiEnvironment} from the
 * {@code atmosphere.ai.*} knobs of the Quarkus configuration
 * ({@link AiConfig#knobProperties()}: generation parameters, planning,
 * filesystem, runtime, ...), so a value set in {@code application.properties}
 * is honoured as it is by the Spring Boot starters. The keys are the ones the
 * AI module documents, without a {@code quarkus.} prefix. A JVM system
 * property or the knob's {@code LLM_*} environment variable still wins
 * ({@link AiEnvironment#knob(String)}).
 *
 * <p>In a running Quarkus application the environment is the
 * {@link AiEnvironment} CDI bean ({@link AtmosphereAiEnvironmentProducer}), so a
 * bean that binds a native client into it binds it for the framework's
 * application.</p>
 *
 * <p>References {@code atmosphere-ai} types, an optional dependency: only
 * {@link AtmosphereBootstrap} calls it, once it found the module on the
 * classpath.</p>
 */
final class AiKnobBridge {

    private static final Logger logger = LoggerFactory.getLogger(AiKnobBridge.class);

    private AiKnobBridge() {
    }

    /**
     * Attaches the application's environment to {@code framework} before the
     * framework initializes. In a running Quarkus application that is the
     * {@link AiEnvironment} CDI bean, created now if no bean injected it yet;
     * once it is attached, it is fired as a synchronous CDI event, so an
     * observer ({@code void bind(@Observes AiEnvironment environment)}) binds
     * its native clients before any {@code @AiEndpoint}, {@code @Agent} or
     * {@code @Coordinator} registers and resolves its runtime, which happens
     * before {@code @Startup} beans are created. The CDI container owns that
     * environment and closes it when it shuts down. Without a CDI container (or
     * without the bean), the environment is created here and closed when the
     * framework is destroyed (Ownership, Correctness Invariant #1).
     *
     * @return the environment
     * @throws IllegalStateException when the {@link AiEnvironment} bean does not
     *                               live as long as the application
     *                               ({@link #requireApplicationLifetime})
     * @throws RuntimeException      what an observer of the environment threw;
     *                               the caller fails the start
     */
    static AiEnvironment install(AtmosphereFramework framework) {
        var existing = AiEnvironment.find(framework.getAtmosphereConfig());
        if (existing.isPresent()) {
            return existing.get();
        }
        var container = Arc.container();
        if (container != null && container.isRunning()) {
            var bean = container.select(AiEnvironment.class);
            if (bean.isResolvable()) {
                // The handle creates the instance only when get() is called.
                var handle = bean.getHandle();
                requireApplicationLifetime(handle.getBean());
                var environment = handle.get();
                environment.attachTo(framework.getAtmosphereConfig());
                container.beanManager().getEvent().select(AiEnvironment.class).fire(environment);
                return environment;
            }
        }
        var config = ConfigProvider.getConfig();
        var environment = AiEnvironment.create(framework.getAtmosphereConfig(),
                key -> config.getOptionalValue(key, String.class).orElse(null));
        framework.getAtmosphereConfig().shutdownHook(environment::close);
        return environment;
    }

    /** The run-time key of the bound on the runs parked on a human's question. */
    static final String MAX_PARKED_RUNS_KEY = "quarkus.atmosphere.ai.human.max-parked-runs";

    /**
     * Sets {@code quarkus.atmosphere.ai.human.max-parked-runs}, when set, as the
     * framework's {@code org.atmosphere.ai.human.maxParkedRuns} init parameter
     * before the framework initializes, so the application's durable runs read
     * it however soon they are created. Unset, the default of
     * {@code atmosphere-ai} applies.
     */
    static void bridgeMaxParkedRuns(AtmosphereFramework framework) {
        ConfigProvider.getConfig().getOptionalValue(MAX_PARKED_RUNS_KEY, Integer.class).ifPresent(bound ->
                framework.addInitParameter(ParkedRuns.MAX_PARKED_RUNS_PROPERTY, String.valueOf(bound)));
    }

    /**
     * Fails the start unless the application's {@link AiEnvironment} bean
     * lives as long as the application. A bean of another scope (a
     * {@code @Dependent} producer, the CDI default) would give the framework,
     * and every injection point, an instance of its own: a client bound into
     * the one a bean injected would never reach the framework's endpoints, and
     * the framework's instance would never be closed.
     *
     * @param bean the resolved {@link AiEnvironment} bean
     * @throws IllegalStateException when the bean is neither {@code @Singleton}
     *                               nor {@code @ApplicationScoped}
     */
    static void requireApplicationLifetime(Bean<?> bean) {
        var scope = bean.getScope();
        if (scope != Singleton.class && scope != ApplicationScoped.class) {
            throw new IllegalStateException("The application's AiEnvironment bean " + bean + " is @"
                    + scope.getSimpleName() + ": it must be @Singleton or @ApplicationScoped, so the Atmosphere"
                    + " framework and every bean that injects it share one environment");
        }
    }

    /**
     * Resolves the {@code AgentRuntime} when {@code atmosphere.ai.runtime}
     * names one, so a name that matches no available runtime fails startup
     * (Correctness Invariant #5), as it does on the Spring Boot starters,
     * rather than the first request. Then names the generation knobs the LLM
     * settings in use do not apply, when they were built before the knobs were
     * installed ({@link AiConfig#reportKnobsNotInEffect()}).
     *
     * @throws IllegalStateException when the name matches no available runtime
     */
    static void verifyRuntimeSelection() {
        verifyRuntimeSelection(AiEnvironment.current());
    }

    /**
     * As {@link #verifyRuntimeSelection()}, for the application of
     * {@code framework}: its environment's runtime knob and settings (the
     * static API's when no environment is attached to it).
     *
     * @throws IllegalStateException when the name matches no available runtime
     */
    static void verifyRuntimeSelection(AtmosphereFramework framework) {
        verifyRuntimeSelection(AiEnvironment.find(framework.getAtmosphereConfig())
                .orElseGet(AiEnvironment::current));
    }

    private static void verifyRuntimeSelection(AiEnvironment environment) {
        environment.knob(AiConfig.RUNTIME_PROPERTY).ifPresent(requested ->
                logger.info("AgentRuntime '{}' selected by {}={}",
                        environment.runtimes().resolve().name(), AiConfig.RUNTIME_PROPERTY, requested));
        environment.reportKnobsNotInEffect();
    }
}
