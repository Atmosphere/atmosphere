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

import org.atmosphere.coordinator.journal.CoordinationJournal;
import org.atmosphere.coordinator.processor.CoordinatorProcessor;
import org.atmosphere.cpr.AtmosphereFramework;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Auto-configuration that bridges a Spring-managed {@link CoordinationJournal}
 * bean into the {@link CoordinatorProcessor}'s discovery path.
 *
 * <p>The processor's built-in resolution uses {@link java.util.ServiceLoader},
 * which only finds classes registered via {@code META-INF/services/} — Spring
 * beans are invisible to it. Without this bridge, samples like
 * {@code spring-boot-checkpoint-agent} that wire a
 * {@code @Bean CoordinationJournal coordinationJournal(...)} would silently
 * fall through to {@link CoordinationJournal#NOOP}, every {@code AgentCompleted}
 * /{@code AgentFailed} event would be discarded inside
 * {@code DefaultAgentFleet}, and the coordinator-driven path would write zero
 * snapshots to the configured {@code CheckpointStore}.</p>
 *
 * <p>The bridge stashes the journal on
 * {@code framework.getAtmosphereConfig().properties()} under
 * {@link CoordinatorProcessor#COORDINATION_JOURNAL_PROPERTY} <em>before</em>
 * the embedded servlet container calls {@code AtmosphereServlet.init()},
 * so the property is in place when the annotation processor runs and
 * resolves the journal for each {@code @Coordinator} bean.</p>
 *
 * <p>Lifecycle ownership: the journal is Spring-owned. The processor will
 * <strong>not</strong> call {@link CoordinationJournal#start()} or
 * {@link CoordinationJournal#stop()} on a bridged journal — the bean's
 * {@code @Bean(destroyMethod = "stop")} (or equivalent) is responsible.</p>
 *
 * <p>The auto-config is silently skipped when {@code atmosphere-coordinator}
 * is absent from the classpath (it is an optional dependency of
 * {@code atmosphere-spring-boot-starter}), and when no
 * {@link CoordinationJournal} bean is present in the application context.</p>
 *
 * <p>It also bridges the application's plan policy: a
 * {@code org.atmosphere.verifier.policy.Policy} bean is put under
 * {@link CoordinatorProcessor#PLAN_POLICY_PROPERTY}, so the coordinators verify
 * their {@code @Orchestration} plans, and every plan their fleets execute,
 * against it ({@link PlanPolicyBridgeConfiguration}).</p>
 */
@AutoConfiguration(after = AtmosphereAutoConfiguration.class)
@ConditionalOnClass(CoordinatorProcessor.class)
@ConditionalOnBean(AtmosphereFramework.class)
public class AtmosphereCoordinatorAutoConfiguration {

    private static final Logger logger =
            LoggerFactory.getLogger(AtmosphereCoordinatorAutoConfiguration.class);

    /**
     * Bridges the application's {@link CoordinationJournal} bean (if any) into
     * the framework's properties so {@link CoordinatorProcessor} can pick it
     * up during annotation processing.
     *
     * <p>The returned {@link CoordinatorJournalBridge} is a marker bean that
     * exists so Spring's bean graph records the dependency on both
     * {@link AtmosphereFramework} and the journal — that ordering guarantees
     * the property write happens before the embedded servlet container
     * starts and triggers framework initialization.</p>
     */
    @Bean
    @ConditionalOnBean(CoordinationJournal.class)
    @ConditionalOnMissingBean(CoordinatorJournalBridge.class)
    public CoordinatorJournalBridge atmosphereCoordinatorJournalBridge(
            AtmosphereFramework framework, CoordinationJournal journal) {
        framework.getAtmosphereConfig().properties()
                .put(CoordinatorProcessor.COORDINATION_JOURNAL_PROPERTY, journal);
        logger.info("Bridged Spring CoordinationJournal bean {} into "
                + "CoordinatorProcessor (lifecycle: Spring-owned)",
                journal.getClass().getName());
        return new CoordinatorJournalBridge(journal);
    }

    /**
     * Marker bean recording that a Spring-managed journal has been bridged
     * into the processor. The bean carries the journal reference so tests and
     * diagnostics can verify the bridge was wired without poking at framework
     * properties directly.
     *
     * @param journal the Spring-managed journal that was bridged
     */
    public record CoordinatorJournalBridge(CoordinationJournal journal) {
    }

    /**
     * Bridges the application's plan {@link org.atmosphere.verifier.policy.Policy}
     * bean into the framework's properties under
     * {@link CoordinatorProcessor#PLAN_POLICY_PROPERTY}, before the coordinators
     * register: the single {@code Policy} bean (or the primary one), else the
     * one named {@value #ORCHESTRATION_POLICY_BEAN}. With several and none of
     * them primary or so named, nothing is bridged and a warning says so: the
     * plans are then verified against the coordinator's roster alone. Skipped
     * when {@code atmosphere-verifier} is not on the class path.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.atmosphere.verifier.policy.Policy")
    public static class PlanPolicyBridgeConfiguration {

        /** The name of the {@code Policy} bean bridged when there are several. */
        public static final String ORCHESTRATION_POLICY_BEAN = "orchestrationPolicy";

        @Bean
        @ConditionalOnBean(type = "org.atmosphere.verifier.policy.Policy")
        @ConditionalOnMissingBean(CoordinatorPlanPolicyBridge.class)
        public CoordinatorPlanPolicyBridge atmosphereCoordinatorPlanPolicyBridge(
                AtmosphereFramework framework,
                ObjectProvider<org.atmosphere.verifier.policy.Policy> policies,
                org.springframework.beans.factory.ListableBeanFactory beanFactory) {
            var policy = policies.getIfUnique();
            if (policy == null && beanFactory.containsBean(ORCHESTRATION_POLICY_BEAN)
                    && beanFactory.isTypeMatch(ORCHESTRATION_POLICY_BEAN, org.atmosphere.verifier.policy.Policy.class)) {
                policy = beanFactory.getBean(ORCHESTRATION_POLICY_BEAN, org.atmosphere.verifier.policy.Policy.class);
            }
            if (policy == null) {
                logger.warn("Several Policy beans and none is primary or named '{}': no plan policy is "
                        + "bridged, so coordinators verify their plans against their roster alone",
                        ORCHESTRATION_POLICY_BEAN);
                return new CoordinatorPlanPolicyBridge(null);
            }
            framework.getAtmosphereConfig().properties().put(CoordinatorProcessor.PLAN_POLICY_PROPERTY, policy);
            logger.info("Bridged the plan policy '{}' into CoordinatorProcessor", policy.name());
            return new CoordinatorPlanPolicyBridge(policy);
        }
    }

    /**
     * Marker bean recording which plan policy was bridged into the
     * coordinators, {@code null} when several {@code Policy} beans left the
     * choice open.
     *
     * @param policy the bridged policy, or {@code null}
     */
    public record CoordinatorPlanPolicyBridge(org.atmosphere.verifier.policy.Policy policy) {
    }
}
