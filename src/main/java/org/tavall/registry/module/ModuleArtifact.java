package org.tavall.registry.module;

import java.util.Objects;

/**
 * The immutable artifact a module generation runs from.
 *
 * @param sha256     lowercase SHA-256 digest of the artifact bytes
 * @param reference  where the artifact is stored, for example {@code tavall-storage://artifacts/sha256/...}
 * @param version    version the module declares
 * @param revision   source revision the artifact was built from, or empty when unknown
 * @param generation generation number that release tooling requested for this artifact
 */
public record ModuleArtifact(String sha256, String reference, String version, String revision, long generation) {
    public ModuleArtifact {
        Objects.requireNonNull(sha256, "sha256");
        if (!sha256.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("An artifact is identified by its lowercase SHA-256 digest");
        }
        reference = Objects.requireNonNullElse(reference, "");
        version = Objects.requireNonNullElse(version, "");
        revision = Objects.requireNonNullElse(revision, "");
        if (generation < 0L) {
            throw new IllegalArgumentException("An artifact generation cannot be negative");
        }
    }
}
