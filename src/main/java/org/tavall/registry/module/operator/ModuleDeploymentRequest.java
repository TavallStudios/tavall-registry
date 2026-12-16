package org.tavall.registry.module.operator;

import java.util.Objects;

/**
 * An operator's request to run another artifact of one module inside its running runtime.
 *
 * @param moduleId            target module
 * @param zone                release zone the artifact was verified for: {@code dev}, {@code staging} or {@code prod}
 * @param generation          artifact generation to run; 0 lets the runtime take the next one
 * @param artifactReference   where the runtime finds the artifact: a file path or a {@code tavall-storage://} reference
 * @param artifactSha256      expected digest; the runtime refuses other bytes
 * @param evidence            reference to the checks this artifact passed
 * @param drainTimeoutSeconds how long the replaced generation may finish its work; 0 keeps the module's own limit
 */
public record ModuleDeploymentRequest(
        String moduleId,
        String zone,
        long generation,
        String artifactReference,
        String artifactSha256,
        String evidence,
        long drainTimeoutSeconds
) {
    public ModuleDeploymentRequest {
        moduleId = required(moduleId, "moduleId");
        zone = required(zone, "zone");
        artifactReference = required(artifactReference, "artifactReference");
        artifactSha256 = required(artifactSha256, "artifactSha256");
        evidence = Objects.requireNonNullElse(evidence, "").trim();
        if (!artifactSha256.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("artifactSha256 must be a lowercase SHA-256 digest");
        }
        if (generation < 0L || drainTimeoutSeconds < 0L) {
            throw new IllegalArgumentException("generation and drainTimeoutSeconds cannot be negative");
        }
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.trim();
    }
}
