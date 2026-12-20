package org.tavall.registry.module;

import org.tavall.dependency.GenerationOwnedDependencyAccess;
import org.tavall.dependency.maps.interfaces.IDependencyMap;
import org.tavall.dependency.metadata.interfaces.IDependencyMetaData;
import org.tavall.registry.module.instance.ModuleInstanceRegistry;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reload-epoch-scoped execution and dependency context for a loaded module instance.
 * <p>
 * <b>Architectural Role:</b> Bridges the module reload epoch to the single canonical host {@link IDependencyMap}
 * without creating a second or per-feature DI container. Enforces strict reload-epoch metadata ownership
 * and host-serialized mutation (Paper-safe).
 * <p>
 * <b>Host Serialization (Paper-Safe):</b> All mutations (dependency registration, replacement, removal,
 * resource management, quiesce, and teardown) must execute on the owning host lifecycle boundary thread.
 * Bypassing host boundary checks is strictly rejected.
 * <p>
 * <b>Exact Reload-Epoch Ownership:</b> Binds instances directly into the host map. Tracks exact bound instances
 * so that context closure or removal NEVER removes new replacements or unrelated module tokens. Retained handles
 * from this reload epoch fail closed upon unload or replacement via {@link GenerationOwnedDependencyAccess}.
 */
public final class ScopedModuleContext implements IModuleContext {

    private final ModuleDescriptor descriptor;
    private final long reloadEpoch;
    private final IDependencyMap dependencyMap;
    private final Runnable hostBoundaryAssertion;

    // Exact instance tracking for reload-epoch ownership
    private final Map<Class<?>, Object> boundInstancesByToken = new LinkedHashMap<>();
    private final Deque<OwnedResource> resources = new ArrayDeque<>();
    // Bindings that replace the running reload epoch's only once this reload epoch takes over
    private final Map<Class<?>, Object> stagedInstancesByToken = new ConcurrentHashMap<>();
    private final ModuleInstanceRegistry instances = new ModuleInstanceRegistry();

    private ScopedModuleContext predecessor;
    private volatile int resourceCount;
    private volatile boolean closed;
    private volatile boolean quiescing;
    private ResidualObligationPolicy residualPolicy = ResidualObligationPolicy.none();

    /**
     * Constructs a new {@link ScopedModuleContext}.
     *
     * @param descriptor            module descriptor; must not be null
     * @param reloadEpoch           positive reload epoch sequence number
     * @param dependencyMap         host DI container; must not be null
     * @param hostBoundaryAssertion assertion asserting execution on host lifecycle thread; must not be null
     */
    public ScopedModuleContext(
            ModuleDescriptor descriptor,
            long reloadEpoch,
            IDependencyMap dependencyMap,
            Runnable hostBoundaryAssertion
    ) {
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
        if (reloadEpoch <= 0L) {
            throw new IllegalArgumentException("reloadEpoch must be positive: " + reloadEpoch);
        }
        this.reloadEpoch = reloadEpoch;
        this.dependencyMap = Objects.requireNonNull(dependencyMap, "dependencyMap");
        this.hostBoundaryAssertion = Objects.requireNonNull(hostBoundaryAssertion, "hostBoundaryAssertion");
    }

    /**
     * Creates the context of a reload epoch that starts while {@code running} keeps serving. Where it registers a
     * token the running reload epoch holds, the binding is staged and changes hands in {@link #takeOver()}.
     *
     * @param running     context of the reload epoch that keeps serving; must not be null
     * @param descriptor  descriptor of the new reload epoch; must not be null
     * @param reloadEpoch positive reload epoch sequence number
     * @return the new reload epoch's context
     */
    static ScopedModuleContext replacing(ScopedModuleContext running, ModuleDescriptor descriptor, long reloadEpoch) {
        ScopedModuleContext context = new ScopedModuleContext(
                descriptor, reloadEpoch, running.dependencyMap, running.hostBoundaryAssertion);
        context.predecessor = running;
        return context;
    }

    /**
     * Moves every staged binding from the replaced reload epoch to this one. Either all bindings move or none do.
     */
    void takeOver() {
        assertHostBoundary("takeOver");
        requireOpen();
        Map<Class<?>, Object> displaced = new LinkedHashMap<>();
        try {
            for (Map.Entry<Class<?>, Object> staged : stagedInstancesByToken.entrySet()) {
                IDependencyMetaData<?, ?> current = dependencyMap.findMetaData(staged.getKey());
                Object previous = current == null ? null : current.getDependencyInstance();
                boundInstancesByToken.put(staged.getKey(), bind(staged.getKey(), staged.getValue()));
                if (previous != null) {
                    displaced.put(staged.getKey(), previous);
                }
            }
        } catch (RuntimeException failure) {
            displaced.forEach((type, previous) -> {
                boundInstancesByToken.remove(type);
                bind(type, previous);
            });
            throw failure;
        }
        stagedInstancesByToken.clear();
        predecessor = null;
    }

    private <T> T bind(Class<T> type, Object instance) {
        T replacement = type.cast(instance);
        return dependencyMap.replaceInstance(type, () -> replacement);
    }

    /** @return whether this reload epoch registered exactly {@code instance} under {@code type} */
    private boolean holds(Class<?> type, Object instance) {
        return boundInstancesByToken.get(type) == instance;
    }

    private void assertHostBoundary(String operation) {
        try {
            hostBoundaryAssertion.run();
        } catch (RuntimeException failure) {
            throw new IllegalStateException(
                    "Host serialization violation during " + operation + " for module " + descriptor.id() + ": " + failure.getMessage(),
                    failure
            );
        }
    }

    @Override
    public ModuleDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public long reloadEpoch() {
        return reloadEpoch;
    }

    /**
     * @deprecated use {@link #reloadEpoch()} instead; retained for Stage A compatibility
     */
    @Deprecated
    @Override
    public long generation() {
        return reloadEpoch();
    }

    @Override
    public IDependencyMap dependencyMap() {
        return dependencyMap;
    }

    @Override
    public <T> T registerDependency(Class<T> type, T instance) {
        assertHostBoundary("registerDependency");
        requireOpen();
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(instance, "instance");

        // Reject token collision with another module's existing registration
        if (dependencyMap.isInstanceRegistered(type)) {
            IDependencyMetaData<?, ?> existingMeta = dependencyMap.findMetaData(type);
            Object existingInstance = existingMeta == null ? null : existingMeta.getDependencyInstance();
            if (existingInstance != null && existingInstance != instance) {
                if (predecessor != null && predecessor.holds(type, existingInstance)) {
                    stagedInstancesByToken.put(type, instance);
                    return instance;
                }
                throw new IllegalStateException(
                        "Registration collision: token " + type.getName() + " is already registered by instance "
                                + existingInstance.getClass().getName() + "; module " + descriptor.id() + " cannot overwrite borrowed token"
                );
            }
        }

        T registered = dependencyMap.registerInstance(type, instance);
        boundInstancesByToken.put(type, registered);
        return registered;
    }

    @Override
    public <T> T replaceDependency(Class<T> type, T replacement) {
        assertHostBoundary("replaceDependency");
        requireOpen();
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(replacement, "replacement");

        if (stagedInstancesByToken.containsKey(type)) {
            stagedInstancesByToken.put(type, replacement);
            return replacement;
        }

        // Reject borrowed token mutations: can only replace what this generation context registered
        if (!boundInstancesByToken.containsKey(type)) {
            throw new IllegalStateException(
                    "Cannot replace dependency token " + type.getName() + " not registered by this generation context for module "
                            + descriptor.id()
            );
        }

        T replaced = dependencyMap.replaceInstance(type, () -> replacement);
        boundInstancesByToken.put(type, replaced);
        return replaced;
    }

    @Override
    public void removeDependency(Class<?> type) {
        assertHostBoundary("removeDependency");
        Objects.requireNonNull(type, "type");

        if (stagedInstancesByToken.remove(type) != null || !boundInstancesByToken.containsKey(type)) {
            return;
        }

        Object ourInstance = boundInstancesByToken.remove(type);
        IDependencyMetaData<?, ?> meta = dependencyMap.findMetaData(type);

        // Exact metadata ownership check: NEVER remove new replacement or unrelated module tokens!
        if (meta != null && meta.getDependencyInstance() == ourInstance) {
            dependencyMap.removeDependency(type);
        } else if (ourInstance instanceof GenerationOwnedDependencyAccess owned
                && owned.isDependencyGenerationOwnedBy(dependencyMap)) {
            owned.unbindDependencyGeneration(dependencyMap);
        }
    }

    @Override
    public <T> T findDependency(Class<T> type) {
        Objects.requireNonNull(type, "type");
        Object staged = stagedInstancesByToken.get(type);
        return staged == null ? dependencyMap.findInstance(type) : type.cast(staged);
    }

    @Override
    public void registerResource(String description, AutoCloseable resource) {
        assertHostBoundary("registerResource");
        requireOpen();
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(resource, "resource");
        if (description.isBlank()) {
            throw new IllegalArgumentException("resource description must not be blank");
        }
        resources.addLast(new OwnedResource(description.trim(), resource));
        resourceCount = resources.size();
    }

    /** @return how many closeable resources the generation holds; safe from any thread */
    int resourceCount() {
        return resourceCount;
    }

    @Override
    public ModuleInstanceRegistry instances() {
        return instances;
    }

    @Override
    public List<String> registeredResourceDescriptions() {
        assertHostBoundary("registeredResourceDescriptions");
        List<String> list = new ArrayList<>(resources.size());
        for (OwnedResource res : resources) {
            list.add(res.description());
        }
        return List.copyOf(list);
    }

    @Override
    public boolean isClosed() {
        return closed;
    }

    @Override
    public boolean isQuiescing() {
        return quiescing;
    }

    /**
     * Updates the quiescing state under host serialization.
     *
     * @param quiescing true if entering quiescing phase
     */
    public void setQuiescing(boolean quiescing) {
        assertHostBoundary("setQuiescing");
        this.quiescing = quiescing;
    }

    /**
     * Sets the active residual obligation policy under host serialization.
     *
     * @param residualPolicy the policy to apply during quiescing and disabled states
     */
    public void setResidualPolicy(ResidualObligationPolicy residualPolicy) {
        assertHostBoundary("setResidualPolicy");
        this.residualPolicy = Objects.requireNonNull(residualPolicy, "residualPolicy");
    }

    @Override
    public boolean allowsCapability(CapabilityId capabilityId) {
        Objects.requireNonNull(capabilityId, "capabilityId");
        if (closed) {
            return false;
        }
        if (quiescing) {
            return residualPolicy.allowsResidualCapability(capabilityId);
        }
        return descriptor.providedCapabilities().contains(capabilityId);
    }

    @Override
    public void close() throws Exception {
        assertHostBoundary("close");
        if (closed) {
            return;
        }
        closed = true;
        predecessor = null;
        stagedInstancesByToken.clear();
        Exception aggregateFailure = null;

        // 1. Close what endpoints, Accounts, sessions and requests still hold; they may use the resources below
        try {
            instances.close();
        } catch (RuntimeException ex) {
            aggregateFailure = new Exception("Failed to close one or more resources for module " + descriptor.id());
            aggregateFailure.addSuppressed(ex);
        }

        // 2. Release owned resources in LIFO order
        while (!resources.isEmpty()) {
            OwnedResource resource = resources.removeLast();
            try {
                resource.closeable().close();
            } catch (Exception ex) {
                if (aggregateFailure == null) {
                    aggregateFailure = new Exception("Failed to close one or more resources for module " + descriptor.id());
                }
                aggregateFailure.addSuppressed(new IllegalStateException("Resource cleanup failed: " + resource.description(), ex));
            }
        }

        resourceCount = 0;

        // 3. Detach our exact registered instances from host dependency map
        List<Map.Entry<Class<?>, Object>> entries = new ArrayList<>(boundInstancesByToken.entrySet());
        boundInstancesByToken.clear();

        for (Map.Entry<Class<?>, Object> entry : entries) {
            Class<?> type = entry.getKey();
            Object ourInstance = entry.getValue();

            IDependencyMetaData<?, ?> meta = dependencyMap.findMetaData(type);
            // Invariant: ONLY remove from host map if the map still holds our exact instance!
            // If already replaced by a newer generation or owned by another module, do NOT touch map!
            if (meta != null && meta.getDependencyInstance() == ourInstance) {
                try {
                    dependencyMap.removeDependency(type);
                } catch (RuntimeException ex) {
                    if (aggregateFailure == null) {
                        aggregateFailure = new Exception("Failed to remove dependency " + type.getName() + " for module " + descriptor.id());
                    }
                    aggregateFailure.addSuppressed(ex);
                }
            } else if (ourInstance instanceof GenerationOwnedDependencyAccess owned
                    && owned.isDependencyGenerationOwnedBy(dependencyMap)) {
                // Ensure detached even if displaced
                try {
                    owned.unbindDependencyGeneration(dependencyMap);
                } catch (RuntimeException ex) {
                    if (aggregateFailure == null) {
                        aggregateFailure = new Exception("Failed to unbind generation for " + type.getName(), ex);
                    }
                    aggregateFailure.addSuppressed(ex);
                }
            }
        }

        if (aggregateFailure != null) {
            throw aggregateFailure;
        }
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Module context is closed for module " + descriptor.id());
        }
    }

    private record OwnedResource(String description, AutoCloseable closeable) {
    }
}
