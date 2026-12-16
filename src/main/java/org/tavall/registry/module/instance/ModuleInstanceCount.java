package org.tavall.registry.module.instance;

import java.util.Objects;

/**
 * How many live instances of one scope a module generation holds. Counts carry no owner identity.
 *
 * @param scope     instance scope
 * @param owners    distinct owners, for example sessions
 * @param instances instances held by those owners
 */
public record ModuleInstanceCount(ModuleInstanceScope scope, int owners, int instances) {
    public ModuleInstanceCount {
        Objects.requireNonNull(scope, "scope");
        if (owners < 0 || instances < 0) {
            throw new IllegalArgumentException("Instance counts cannot be negative");
        }
    }
}
