package org.tavall.registry.module.instance;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The scoped instances one module generation owns.
 * <p>
 * Each owner gets its own instance, created on first use. The generation closes every instance when it
 * retires, so a reload never leaves an old generation's session or Account state behind. Instances that
 * implement {@link AutoCloseable} are closed, newest first.
 * <p>
 * Safe for concurrent use from request threads. Inspecting the counts never creates an instance.
 */
public interface IModuleInstances {

    /**
     * Returns the owner's instance, creating it on first use. Two concurrent callers get the same instance.
     *
     * @param owner   owner of the instance
     * @param type    instance type; an owner holds at most one instance of each type
     * @param factory creates the instance
     * @param <T>     instance type
     * @return the owner's instance
     * @throws IllegalStateException when the generation has retired
     */
    <T> T instance(ModuleInstanceOwner owner, Class<T> type, Supplier<? extends T> factory);

    /**
     * Returns an existing instance without creating one.
     *
     * @param owner owner of the instance
     * @param type  instance type
     * @param <T>   instance type
     * @return the instance, or empty
     */
    <T> Optional<T> find(ModuleInstanceOwner owner, Class<T> type);

    /**
     * Closes everything one owner holds, for example when a session ends.
     *
     * @param owner owner to release
     * @return how many instances were closed
     */
    int release(ModuleInstanceOwner owner);

    /** @return counts for the scopes that currently hold instances, in scope order */
    List<ModuleInstanceCount> counts();

    /** @return whether the generation has retired and refuses new instances */
    boolean isClosed();
}
