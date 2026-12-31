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
package org.atmosphere.ai.governance;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;

import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereFramework;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves the declarative {@link GovernancePolicy} chain installed for a
 * framework, merging {@link ServiceLoader} discoveries with the framework-scoped
 * {@link GovernancePolicy#POLICIES_PROPERTY} bag (populated by the
 * {@code AiEndpointProcessor}, Spring / Quarkus auto-config, or programmatic
 * publish). Deduplicates by {@link GovernancePolicy#name()} so repeat wiring
 * (Spring + ServiceLoader + YAML pre-loaded into the property) cannot
 * double-install the same policy.
 *
 * <p>This is the single source of truth so every agent-dispatch entry point —
 * the {@code @AiEndpoint} streaming path, the {@code @Agent}-derived A2A / AG-UI
 * / channel pipelines, and the {@code @Coordinator} pipeline — admits against
 * the same installed policies (Correctness Invariant #7, Mode Parity). Before
 * this helper existed the non-{@code @AiEndpoint} pipelines were constructed
 * with an empty policy list, so governance was silently absent on those
 * surfaces.</p>
 */
public final class GovernancePolicies {

    private static final Logger logger = LoggerFactory.getLogger(GovernancePolicies.class);

    /** Holds the discovered policies of a framework, among its own properties. */
    private static final String DISCOVERED_PROPERTY = GovernancePolicies.class.getName() + ".discovered";

    /** A class path that cannot be read at all fails on every attempt. */
    private static final int MAX_LOAD_FAILURES = 100;

    private GovernancePolicies() {
    }

    /**
     * Merge ServiceLoader-discovered and framework-scoped governance policies,
     * deduplicated by name. Returns an empty list when no policies are installed.
     *
     * <p>A framework keeps the policies it discovered, so every caller gets the
     * same instances: a policy that keeps state (a rate limit, a kill
     * switch) has one, whichever surface evaluates or changes it.</p>
     */
    public static List<GovernancePolicy> installed(AtmosphereFramework framework) {
        var merged = new LinkedHashMap<String, GovernancePolicy>();
        var cfg = framework == null ? null : framework.getAtmosphereConfig();
        for (var p : discovered(cfg)) {
            merged.putIfAbsent(p.name(), p);
        }
        if (cfg != null && cfg.properties().get(GovernancePolicy.POLICIES_PROPERTY) instanceof List<?> list) {
            for (var p : list) {
                if (p instanceof GovernancePolicy policy) {
                    merged.putIfAbsent(policy.name(), policy);
                }
            }
        }
        return List.copyOf(merged.values());
    }

    private static List<GovernancePolicy> discovered(AtmosphereConfig cfg) {
        if (cfg == null) {
            return load(null);
        }
        if (cfg.properties().get(DISCOVERED_PROPERTY) instanceof Discovered known) {
            return known.policies();
        }
        // Not computeIfAbsent: a provider may use the properties while it is created.
        var loaded = new Discovered(load(cfg));
        return cfg.properties().putIfAbsent(DISCOVERED_PROPERTY, loaded) instanceof Discovered first
                ? first.policies() : loaded.policies();
    }

    /**
     * From the application's class loader as well as the thread's: the first lookup
     * may come from a thread that does not see the application.
     */
    private static List<GovernancePolicy> load(AtmosphereConfig cfg) {
        var policies = new LinkedHashMap<Class<?>, GovernancePolicy>();
        var loaders = new LinkedHashSet<ClassLoader>();
        loaders.add(Thread.currentThread().getContextClassLoader());
        loaders.add(applicationLoader(cfg));
        for (var loader : loaders) {
            load(ServiceLoader.load(GovernancePolicy.class, loader).iterator(), policies);
        }
        return List.copyOf(policies.values());
    }

    private static void load(Iterator<GovernancePolicy> providers, Map<Class<?>, GovernancePolicy> policies) {
        int failures = 0;
        while (failures < MAX_LOAD_FAILURES) {
            try {
                if (!providers.hasNext()) {
                    return;
                }
                var policy = providers.next();
                if (policy.name() == null) {
                    throw new IllegalStateException(policy.getClass().getName() + " has no name");
                }
                policies.putIfAbsent(policy.getClass(), policy);
            } catch (ServiceConfigurationError | LinkageError | RuntimeException e) {
                failures++;
                // The iterator goes on with the next provider.
                logger.error("A GovernancePolicy registered in META-INF/services cannot be used and is NOT enforced", e);
            }
        }
    }

    private static ClassLoader applicationLoader(AtmosphereConfig cfg) {
        try {
            var context = cfg == null ? null : cfg.getServletContext();
            if (context != null && context.getClassLoader() != null) {
                return context.getClassLoader();
            }
        } catch (RuntimeException e) {
            logger.trace("No servlet context to load the policies from", e);
        }
        return GovernancePolicies.class.getClassLoader();
    }

    private record Discovered(List<GovernancePolicy> policies) { }
}
