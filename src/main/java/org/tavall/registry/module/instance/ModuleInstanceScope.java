package org.tavall.registry.module.instance;

/**
 * Who shares one live instance of a module.
 * <p>
 * A scope says nothing about how the instance is created or stored. It tells a reader how many users one
 * instance serves and when it ends, so a module never puts one person's state into an object everybody uses.
 */
public enum ModuleInstanceScope {

    /** One instance for every runtime of the platform, for example a shared contract or design library. */
    PLATFORM(false),

    /** One instance for each running process. It ends with the module generation. */
    RUNTIME(false),

    /** One instance for each endpoint (host) the module serves. It ends with the module generation. */
    ENDPOINT(false),

    /** One instance for each Account. It ends when the Account is released or the generation retires. */
    ACCOUNT(true),

    /** One instance for each signed-in or anonymous session. It ends with the session or the generation. */
    SESSION(true),

    /** One instance for each request. It ends when the request completes. */
    REQUEST(true);

    private final boolean personal;

    ModuleInstanceScope(boolean personal) {
        this.personal = personal;
    }

    /** @return whether an instance belongs to one person and must never be handed to another */
    public boolean isPersonal() {
        return personal;
    }
}
