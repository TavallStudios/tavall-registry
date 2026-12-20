package org.tavall.registry.module;

import org.tavall.registry.module.instance.ModuleInstanceCount;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What one module is running right now, for operators. Building the report never creates an instance, loads a
 * class or changes a state.
 *
 * @param moduleId            module identity
 * @param reloadEpoch         running reload epoch, or 0 when nothing is loaded
 *                              (subordinate reload fence; never an artifact or release identity)
 * @param startedAt           when that reload epoch took over; empty when nothing is loaded
 * @param artifact            artifact it runs from; empty for a module compiled into its runtime
 * @param instances           live scoped instances
 * @param resources           closeable resources the reload epoch holds
 * @param health              current health
 * @param retiringReloadEpochs replaced reload epochs that still finish their work
 * @param retirementFailure   the last failure while an old reload epoch closed; empty when cleanup is clean
 */
public record ModuleGenerationReport(
        ModuleId moduleId,
        long reloadEpoch,
        Optional<Instant> startedAt,
        Optional<ModuleArtifact> artifact,
        List<ModuleInstanceCount> instances,
        int resources,
        ModuleHealth health,
        List<Long> retiringReloadEpochs,
        Optional<ModuleFailure> retirementFailure
) {
    public ModuleGenerationReport {
        Objects.requireNonNull(moduleId, "moduleId");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(artifact, "artifact");
        Objects.requireNonNull(health, "health");
        Objects.requireNonNull(retirementFailure, "retirementFailure");
        instances = List.copyOf(instances);
        retiringReloadEpochs = List.copyOf(retiringReloadEpochs);
    }

    /**
     * @deprecated use {@link #reloadEpoch()} instead; retained for Stage A compatibility
     */
    @Deprecated
    public long generation() {
        return reloadEpoch;
    }

    /**
     * @deprecated use {@link #retiringReloadEpochs()} instead; retained for Stage A compatibility
     */
    @Deprecated
    public List<Long> retiringGenerations() {
        return retiringReloadEpochs;
    }
}
