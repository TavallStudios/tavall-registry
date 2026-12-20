package org.tavall.registry.module;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Mutable state entry tracking one installed module inside {@link ModuleLifecycleRegistry}.
 * <p>
 * <b>Architectural Role:</b> Internal registry record encapsulating module descriptor, active participant,
 * observed lifecycle state, desired state, reload-epoch and configuration-revision fences,
 * health probe, and reload-epoch context.
 * <p>
 * <b>Lifecycle &amp; Concurrency:</b> Access and mutation are serialized on the host lifecycle boundary thread
 * owned by the registry.
 */
public final class ModuleEntry {

    private ModuleDescriptor descriptor;
    private Supplier<IModuleLifecycleParticipant> participantSupplier;
    private IModuleLifecycleParticipant activeParticipant;
    private ModuleLifecycleState state = ModuleLifecycleState.DISCOVERED;
    private ModuleDesiredState desiredState = ModuleDesiredState.ENABLED;
    private long reloadEpoch = 0L;
    private long highestReloadEpoch = 0L;
    private long configurationRevision = 1L;
    private Instant loadedAt;
    private Instant lastTransitionAt = Instant.now();
    private ModuleFailure lastFailure;
    private ScopedModuleContext context;
    private IModuleHealthCheck healthCheck;
    private final Set<Long> retiringReloadEpochs = new TreeSet<>();
    private ModuleFailure retirementFailure;

    /**
     * Constructs a new {@link ModuleEntry} for the given descriptor and participant supplier.
     *
     * @param descriptor          the module descriptor; must not be null
     * @param participantSupplier supplier creating new participant instances per reload epoch; null if none
     * @param healthCheck         health assessment probe; null if none
     */
    public ModuleEntry(
            ModuleDescriptor descriptor,
            Supplier<IModuleLifecycleParticipant> participantSupplier,
            IModuleHealthCheck healthCheck
    ) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        this.participantSupplier = participantSupplier;
        this.healthCheck = healthCheck;
    }

    public synchronized ModuleDescriptor descriptor() {
        return descriptor;
    }

    public synchronized void setDescriptor(ModuleDescriptor descriptor) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
    }

    public synchronized Supplier<IModuleLifecycleParticipant> participantSupplier() {
        return participantSupplier;
    }

    public synchronized void setParticipantSupplier(Supplier<IModuleLifecycleParticipant> participantSupplier) {
        this.participantSupplier = participantSupplier;
    }

    public synchronized IModuleLifecycleParticipant activeParticipant() {
        return activeParticipant;
    }

    public synchronized void setActiveParticipant(IModuleLifecycleParticipant activeParticipant) {
        this.activeParticipant = activeParticipant;
    }

    public synchronized ModuleLifecycleState state() {
        return state;
    }

    public synchronized void transition(ModuleLifecycleState nextState) {
        this.state = Objects.requireNonNull(nextState, "nextState");
        this.lastTransitionAt = Instant.now();
    }

    public synchronized ModuleDesiredState desiredState() {
        return desiredState;
    }

    public synchronized void setDesiredState(ModuleDesiredState desiredState) {
        this.desiredState = Objects.requireNonNull(desiredState, "desiredState");
    }

    public synchronized long reloadEpoch() {
        return reloadEpoch;
    }

    /**
     * @deprecated use {@link #reloadEpoch()} instead; retained for Stage A compatibility
     */
    @Deprecated
    public synchronized long lifecycleGeneration() {
        return reloadEpoch();
    }

    public synchronized void setReloadEpoch(long reloadEpoch) {
        this.reloadEpoch = reloadEpoch;
    }

    /**
     * @deprecated use {@link #setReloadEpoch(long)} instead; retained for Stage A compatibility
     */
    @Deprecated
    public synchronized void setLifecycleGeneration(long lifecycleGeneration) {
        setReloadEpoch(lifecycleGeneration);
    }

    /**
     * Reserves the next reload epoch number. A number is never used twice, not even after a replacement failed.
     *
     * @return the reserved reload epoch
     */
    synchronized long reserveReloadEpoch() {
        highestReloadEpoch = Math.max(highestReloadEpoch, reloadEpoch) + 1L;
        return highestReloadEpoch;
    }

    /**
     * @deprecated use {@link #reserveReloadEpoch()} instead; retained for Stage A compatibility
     */
    @Deprecated
    synchronized long reserveGeneration() {
        return reserveReloadEpoch();
    }

    /** Makes a started replacement the running reload epoch in one step. */
    synchronized void replaceReloadEpoch(IModuleLifecycleParticipant participant, ScopedModuleContext replacement) {
        this.activeParticipant = Objects.requireNonNull(participant, "participant");
        this.context = Objects.requireNonNull(replacement, "replacement");
        this.reloadEpoch = replacement.reloadEpoch();
        this.loadedAt = Instant.now();
        this.lastTransitionAt = this.loadedAt;
        this.lastFailure = null;
    }

    /**
     * @deprecated use {@link #replaceReloadEpoch(IModuleLifecycleParticipant, ScopedModuleContext)} instead;
     *             retained for Stage A compatibility
     */
    @Deprecated
    synchronized void replaceGeneration(IModuleLifecycleParticipant participant, ScopedModuleContext replacement) {
        replaceReloadEpoch(participant, replacement);
    }

    synchronized void beginRetirement(long reloadEpoch) {
        retiringReloadEpochs.add(reloadEpoch);
    }

    /** Records that a replaced reload epoch closed, and the failure if it did not close cleanly. */
    synchronized void finishRetirement(long reloadEpoch, ModuleFailure failure) {
        retiringReloadEpochs.remove(reloadEpoch);
        retirementFailure = failure;
    }

    /** @return replaced reload epochs that still finish their work, oldest first */
    synchronized List<Long> retiringReloadEpochs() {
        return List.copyOf(retiringReloadEpochs);
    }

    /**
     * @deprecated use {@link #retiringReloadEpochs()} instead; retained for Stage A compatibility
     */
    @Deprecated
    synchronized List<Long> retiringGenerations() {
        return retiringReloadEpochs();
    }

    /** @return the failure of the last retirement, or null when it was clean */
    synchronized ModuleFailure retirementFailure() {
        return retirementFailure;
    }

    public synchronized long configurationRevision() {
        return configurationRevision;
    }

    /**
     * @deprecated use {@link #configurationRevision()} instead; retained for Stage A compatibility
     */
    @Deprecated
    public synchronized long configGeneration() {
        return configurationRevision();
    }

    public synchronized void setConfigurationRevision(long configurationRevision) {
        this.configurationRevision = configurationRevision;
    }

    /**
     * @deprecated use {@link #setConfigurationRevision(long)} instead; retained for Stage A compatibility
     */
    @Deprecated
    public synchronized void setConfigGeneration(long configGeneration) {
        setConfigurationRevision(configGeneration);
    }

    public synchronized Instant loadedAt() {
        return loadedAt;
    }

    public synchronized void setLoadedAt(Instant loadedAt) {
        this.loadedAt = loadedAt;
    }

    public synchronized Instant lastTransitionAt() {
        return lastTransitionAt;
    }

    public synchronized ModuleFailure lastFailure() {
        return lastFailure;
    }

    public synchronized void setLastFailure(ModuleFailure lastFailure) {
        this.lastFailure = lastFailure;
    }

    public synchronized ScopedModuleContext context() {
        return context;
    }

    public synchronized void setContext(ScopedModuleContext context) {
        this.context = context;
    }

    public synchronized IModuleHealthCheck healthCheck() {
        return healthCheck;
    }

    public synchronized void setHealthCheck(IModuleHealthCheck healthCheck) {
        this.healthCheck = healthCheck;
    }

    /**
     * Clears all reload-epoch-owned participant and context references.
     */
    public synchronized void clearReloadEpochReferences() {
        this.activeParticipant = null;
        this.context = null;
        this.loadedAt = null;
    }

    /**
     * @deprecated use {@link #clearReloadEpochReferences()} instead; retained for Stage A compatibility
     */
    @Deprecated
    public synchronized void clearGenerationReferences() {
        clearReloadEpochReferences();
    }

    /**
     * Creates a new participant instance from the registered supplier. Never throws: module code that breaks,
     * here or in a later step, answers with a failed stage.
     *
     * @return new participant instance, or null if stateless
     */
    public synchronized IModuleLifecycleParticipant createParticipantInstance() {
        return participantSupplier == null ? null : GuardedParticipant.create(participantSupplier);
    }

    /** Reports what this entry runs, without touching the host boundary or creating anything. */
    synchronized ModuleGenerationReport reportGeneration() {
        boolean loaded = context != null && !context.isClosed();
        return new ModuleGenerationReport(
                descriptor.id(),
                loaded ? context.reloadEpoch() : 0L,
                loaded ? Optional.ofNullable(loadedAt) : Optional.empty(),
                loaded && activeParticipant != null ? activeParticipant.artifact() : Optional.empty(),
                loaded ? context.instances().counts() : List.of(),
                loaded ? context.resourceCount() : 0,
                assessHealth(),
                retiringReloadEpochs(),
                Optional.ofNullable(retirementFailure));
    }

    /**
     * Evaluates the operational health of this module entry.
     *
     * @return current health report
     */
    public synchronized ModuleHealth assessHealth() {
        if (state == ModuleLifecycleState.FAILED) {
            String summary = lastFailure != null
                    ? "Module in FAILED state: " + lastFailure.message()
                    : "Module in FAILED state";
            return ModuleHealth.unhealthy(summary, java.util.Map.of());
        }
        if (healthCheck != null) {
            try {
                return healthCheck.checkHealth();
            } catch (Throwable t) {
                return ModuleHealth.unhealthy("Health probe failed: " + t.getMessage(), java.util.Map.of());
            }
        }
        if (lastFailure != null) {
            return ModuleHealth.degraded("Module failure recorded: " + lastFailure.message(), java.util.Map.of());
        }
        return state.isActive()
                ? ModuleHealth.healthy("Module operational")
                : ModuleHealth.unknown("Module state: " + state);
    }
}
