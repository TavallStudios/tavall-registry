package org.tavall.registry.module;

/**
 * The order in which a reload replaces a module's running generation.
 */
public enum ModuleReloadOrder {

    /**
     * The running generation stops and closes before its replacement starts. Work that arrives in between is
     * refused. This is the default, and it suits modules that cannot run twice at once, such as a game mode.
     */
    STOP_THEN_START,

    /**
     * The replacement loads and starts while the running generation keeps serving. Only a replacement that
     * started takes over; the old generation then finishes its work and closes. A replacement that fails
     * leaves the running generation untouched. This suits modules under constant traffic, such as web pages.
     */
    START_THEN_STOP
}
