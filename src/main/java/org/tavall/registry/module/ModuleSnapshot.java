package org.tavall.registry.module;

import java.util.Objects;
import java.util.Optional;

/**
 * Immutable public snapshot of module state, configuration, and capabilities.
 * <p>
 * <b>Architectural Role:</b> Decouples the public query surface of {@link IModuleLifecycleRegistry}
 * from mutable internal {@link ModuleEntry} state. Callers inspect module metadata, health,
 * reload epochs, and configuration revisions without access to internal mutation handles.
 *
 * @param id                      unique module identifier; not null
 * @param descriptor              module descriptor; not null
 * @param state                   observed runtime lifecycle state; not null
 * @param desiredState            declarative desired state; not null
 * @param reloadEpoch             positive reload epoch sequence number (subordinate reload fence;
 *                                never an artifact or release identity)
 * @param configurationRevision   subordinate configuration CAS revision fence
 * @param residualPolicy          residual obligation policy; not null
 * @param health                  latest aggregate health status; not null
 * @param lastFailure             last recorded failure; null if healthy
 */
public record ModuleSnapshot(
        ModuleId id,
        ModuleDescriptor descriptor,
        ModuleLifecycleState state,
        ModuleDesiredState desiredState,
        long reloadEpoch,
        long configurationRevision,
        ResidualObligationPolicy residualPolicy,
        ModuleHealth health,
        ModuleFailure lastFailure
) {

    public ModuleSnapshot {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(descriptor, "descriptor must not be null");
        Objects.requireNonNull(state, "state must not be null");
        Objects.requireNonNull(desiredState, "desiredState must not be null");
        Objects.requireNonNull(residualPolicy, "residualPolicy must not be null");
        Objects.requireNonNull(health, "health must not be null");
    }

    /**
     * @deprecated use {@link #reloadEpoch()} instead; retained for Stage A compatibility
     */
    @Deprecated
    public long lifecycleGeneration() {
        return reloadEpoch;
    }

    /**
     * @deprecated use {@link #configurationRevision()} instead; retained for Stage A compatibility
     */
    @Deprecated
    public long configGeneration() {
        return configurationRevision;
    }

    /**
     * Checks if the module is in an active running state ({@link ModuleLifecycleState#ENABLED}).
     *
     * @return true if currently enabled
     */
    public boolean isActive() {
        return state.isActive();
    }

    /**
     * Checks if the module has bound DI dependencies ({@link ModuleLifecycleState#LOADED} or {@link ModuleLifecycleState#ENABLED}).
     *
     * @return true if loaded or enabled
     */
    public boolean isLoaded() {
        return state.isLoaded();
    }

    /**
     * Optional accessor for the last recorded lifecycle failure.
     *
     * @return optional containing the last failure if present
     */
    public Optional<ModuleFailure> failure() {
        return Optional.ofNullable(lastFailure);
    }
}
