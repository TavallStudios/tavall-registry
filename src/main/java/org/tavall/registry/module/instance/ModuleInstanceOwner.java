package org.tavall.registry.module.instance;

import java.util.Objects;

/**
 * The one owner of a set of scoped instances: an endpoint, an Account, a session or a request.
 *
 * @param scope scope of the instances
 * @param id    stable identity of the owner inside that scope; never a credential or a raw session id
 */
public record ModuleInstanceOwner(ModuleInstanceScope scope, String id) {

    /** Owner id of the scopes that have exactly one owner in a process. */
    public static final String SHARED = "shared";

    public ModuleInstanceOwner {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(id, "id");
        id = id.trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("A " + scope + " instance needs an owner");
        }
    }

    public static ModuleInstanceOwner of(ModuleInstanceScope scope, String id) {
        return new ModuleInstanceOwner(scope, id);
    }

    /** @return the single owner of the instances this process shares */
    public static ModuleInstanceOwner runtime() {
        return new ModuleInstanceOwner(ModuleInstanceScope.RUNTIME, SHARED);
    }
}
