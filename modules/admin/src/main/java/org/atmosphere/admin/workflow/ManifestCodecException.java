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
package org.atmosphere.admin.workflow;

/**
 * A workflow that {@link ManifestCodec} cannot translate: a manifest the plan
 * IR cannot express, or a plan a manifest cannot express. It names the
 * offending node (the manifest node id, or the plan step label) and why.
 *
 * <p>It is an {@link IllegalArgumentException}: the admin HTTP layers answer
 * it with {@code 400}.</p>
 */
public final class ManifestCodecException extends IllegalArgumentException {

    private final String nodeId;
    private final String reason;

    /**
     * @param nodeId the offending manifest node id or plan step label, or
     *               {@code null} when the whole workflow is at fault
     * @param reason why it cannot be translated
     */
    public ManifestCodecException(String nodeId, String reason) {
        this(nodeId, reason, describe(nodeId, reason));
    }

    private ManifestCodecException(String nodeId, String reason, String message) {
        super(message);
        this.nodeId = nodeId;
        this.reason = reason;
    }

    /** The offending manifest node id or plan step label, or {@code null}. */
    public String nodeId() {
        return nodeId;
    }

    /** Why the node cannot be translated. */
    public String reason() {
        return reason;
    }

    /** This refusal with {@code message} in place of its own, same node and reason. */
    ManifestCodecException withMessage(String message) {
        return new ManifestCodecException(nodeId, reason, message);
    }

    private static String describe(String nodeId, String reason) {
        return nodeId != null ? "node '" + nodeId + "': " + reason : reason;
    }
}
