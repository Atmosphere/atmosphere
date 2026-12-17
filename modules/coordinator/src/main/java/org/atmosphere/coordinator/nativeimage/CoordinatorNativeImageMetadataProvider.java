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
package org.atmosphere.coordinator.nativeimage;

import org.atmosphere.nativeimage.NativeImageMetadataProvider;

import java.util.Collection;
import java.util.List;

/**
 * What {@code atmosphere-coordinator} needs in a native image: the service
 * interfaces it looks up with {@link java.util.ServiceLoader}, so a Quarkus native
 * build registers their providers (Quarkus does not register them on its own).
 */
public class CoordinatorNativeImageMetadataProvider implements NativeImageMetadataProvider {

    @Override
    public String name() {
        return "atmosphere-coordinator";
    }

    @Override
    public Collection<String> serviceInterfaces() {
        return List.of(
                "org.atmosphere.coordinator.evaluation.ResultEvaluator",
                "org.atmosphere.coordinator.fleet.AgentActivityListener",
                "org.atmosphere.coordinator.journal.CoordinationJournal");
    }
}
