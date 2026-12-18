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
package org.atmosphere.quarkus.deployment;

import io.quarkus.deployment.builditem.nativeimage.ReflectiveClassBuildItem;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With {@code atmosphere-checkpoint-postgres} on the classpath the deployment
 * registers for native reflection what the durable-runs producer reaches
 * reflectively for {@code journal=postgres}, and every name it registers is a
 * class that exists.
 */
public class PostgresJournalReflectionTest {

    @Test
    public void thePostgresJournalAndWhatItsProducerReachesAreRegisteredForReflection() throws Exception {
        var items = new ArrayList<ReflectiveClassBuildItem>();
        new AtmosphereProcessor().registerPostgresJournalReflection(items::add);
        assertEquals(1, items.size());
        var item = items.get(0);
        assertTrue(item.isConstructors());
        assertTrue(item.isMethods());
        assertEquals(Arrays.asList(AtmosphereProcessor.POSTGRES_JOURNAL_REFLECTIVE_TYPES),
                new ArrayList<>(item.getClassNames()));
        assertTrue(item.getClassNames().contains("org.atmosphere.checkpoint.postgres.PostgresEffectJournal"));
        for (var name : item.getClassNames()) {
            Class.forName(name, false, getClass().getClassLoader());
        }
    }
}
