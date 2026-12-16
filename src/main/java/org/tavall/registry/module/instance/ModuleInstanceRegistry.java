package org.tavall.registry.module.instance;

import org.tavall.registry.AbstractRegistry;
import org.tavall.registry.module.instance.ModuleOwnedInstances.HeldInstance;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * {@link IModuleInstances} of one module generation, keyed by owner.
 * <p>
 * Closing the registry retires it: later requests for an instance fail, and an instance whose creation raced
 * with the close is closed as well. Failures while closing are collected, so one broken instance never keeps
 * the others alive.
 */
public final class ModuleInstanceRegistry extends AbstractRegistry<ModuleInstanceOwner, ModuleOwnedInstances>
        implements IModuleInstances, AutoCloseable {

    private final AtomicLong creationOrder = new AtomicLong();
    private volatile boolean retired;

    @Override
    public <T> T instance(ModuleInstanceOwner owner, Class<T> type, Supplier<? extends T> factory) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(factory, "factory");
        while (true) {
            requireOpen();
            ModuleOwnedInstances owned = computeIfAbsent(owner, created -> new ModuleOwnedInstances());
            Optional<T> instance = owned.instance(type, factory, creationOrder);
            if (instance.isEmpty()) {
                remove(owner, owned);
                continue;
            }
            if (retired) {
                remove(owner, owned);
                closeAll(owned.drain());
                requireOpen();
            }
            return instance.get();
        }
    }

    @Override
    public <T> Optional<T> find(ModuleInstanceOwner owner, Class<T> type) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(type, "type");
        ModuleOwnedInstances owned = get(owner);
        return owned == null ? Optional.empty() : owned.find(type);
    }

    @Override
    public int release(ModuleInstanceOwner owner) {
        Objects.requireNonNull(owner, "owner");
        ModuleOwnedInstances owned = remove(owner);
        if (owned == null) {
            return 0;
        }
        List<HeldInstance> instances = owned.drain();
        closeAll(instances);
        return instances.size();
    }

    @Override
    public List<ModuleInstanceCount> counts() {
        Map<ModuleInstanceScope, Integer> owners = new EnumMap<>(ModuleInstanceScope.class);
        Map<ModuleInstanceScope, Integer> instances = new EnumMap<>(ModuleInstanceScope.class);
        forEach((owner, owned) -> {
            int size = owned.size();
            if (size > 0) {
                owners.merge(owner.scope(), 1, Integer::sum);
                instances.merge(owner.scope(), size, Integer::sum);
            }
        });
        return owners.entrySet().stream()
                .map(entry -> new ModuleInstanceCount(entry.getKey(), entry.getValue(), instances.get(entry.getKey())))
                .toList();
    }

    @Override
    public boolean isClosed() {
        return retired;
    }

    /** Retires the generation's instances, newest first across all owners. */
    @Override
    public void close() {
        retired = true;
        List<HeldInstance> instances = new ArrayList<>();
        for (ModuleInstanceOwner owner : getRegistryKeysAsList()) {
            ModuleOwnedInstances owned = remove(owner);
            if (owned != null) {
                instances.addAll(owned.drain());
            }
        }
        instances.sort(Comparator.comparingLong(HeldInstance::createdAs).reversed());
        closeAll(instances);
    }

    private void requireOpen() {
        if (retired) {
            throw new IllegalStateException("This module generation has retired and creates no new instances");
        }
    }

    private static void closeAll(List<HeldInstance> instances) {
        IllegalStateException failures = null;
        for (HeldInstance instance : instances) {
            if (instance.value() instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception failure) {
                    if (failures == null) {
                        failures = new IllegalStateException("One or more module instances failed to close");
                    }
                    failures.addSuppressed(failure);
                }
            }
        }
        if (failures != null) {
            throw failures;
        }
    }
}
