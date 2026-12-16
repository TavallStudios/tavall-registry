package org.tavall.registry.module.instance;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * The instances of one owner. Creation is serialized per owner, so a slow factory never blocks other owners.
 */
final class ModuleOwnedInstances {

    private final Map<Class<?>, HeldInstance> held = new LinkedHashMap<>();
    private boolean released;

    /** @return the instance, or empty when this owner was released while the caller waited */
    synchronized <T> Optional<T> instance(Class<T> type, Supplier<? extends T> factory, AtomicLong creationOrder) {
        if (released) {
            return Optional.empty();
        }
        HeldInstance existing = held.get(type);
        if (existing != null) {
            return Optional.of(type.cast(existing.value()));
        }
        T created = type.cast(factory.get());
        if (created == null) {
            throw new IllegalStateException("The factory for " + type.getName() + " returned no instance");
        }
        held.put(type, new HeldInstance(created, creationOrder.incrementAndGet()));
        return Optional.of(created);
    }

    synchronized <T> Optional<T> find(Class<T> type) {
        HeldInstance existing = held.get(type);
        return existing == null ? Optional.empty() : Optional.of(type.cast(existing.value()));
    }

    synchronized int size() {
        return held.size();
    }

    /** Stops further creation and hands the instances over for closing, newest first. */
    synchronized List<HeldInstance> drain() {
        released = true;
        List<HeldInstance> instances = new ArrayList<>(held.values());
        held.clear();
        instances.sort(Comparator.comparingLong(HeldInstance::createdAs).reversed());
        return instances;
    }

    record HeldInstance(Object value, long createdAs) {
    }
}
