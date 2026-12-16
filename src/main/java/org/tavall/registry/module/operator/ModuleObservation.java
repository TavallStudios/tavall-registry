package org.tavall.registry.module.operator;

import org.tavall.registry.module.ModuleArtifact;
import org.tavall.registry.module.ModuleFailure;
import org.tavall.registry.module.ModuleGenerationReport;
import org.tavall.registry.module.instance.ModuleInstanceCount;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * What an operator sees of one running module: its classification and state, plus the artifact, instances and
 * cleanup progress of the generation that serves. Plain values, so the CLI, a dashboard and an MCP tool show
 * the same facts.
 *
 * @param module              classification, state, generations and relationships
 * @param health              {@code HEALTHY}, {@code DEGRADED}, {@code UNHEALTHY} or {@code UNKNOWN}
 * @param healthSummary       one sentence behind the health
 * @param startedAt           ISO-8601 time the running generation took over, or null when nothing runs
 * @param artifact            artifact the generation runs from, or null when the module is compiled in
 * @param instances           live scoped instances; counts only, never an owner
 * @param resources           closeable resources the generation holds
 * @param retiringGenerations replaced generations that still finish their work
 * @param cleanupFailure      why the last replaced generation did not close cleanly, or null
 */
public record ModuleObservation(
        ModuleOperatorView module,
        String health,
        String healthSummary,
        String startedAt,
        ModuleArtifact artifact,
        List<ModuleInstanceCount> instances,
        int resources,
        List<Long> retiringGenerations,
        String cleanupFailure
) {
    public ModuleObservation {
        Objects.requireNonNull(module, "module");
        health = Objects.requireNonNullElse(health, "UNKNOWN");
        healthSummary = Objects.requireNonNullElse(healthSummary, "");
        instances = instances == null ? List.of() : List.copyOf(instances);
        retiringGenerations = retiringGenerations == null ? List.of() : List.copyOf(retiringGenerations);
    }

    /** The observation of a module whose runtime reports nothing beyond its state. */
    static ModuleObservation of(ModuleOperatorView module) {
        return new ModuleObservation(module, "UNKNOWN", "", null, null, List.of(), 0, List.of(), null);
    }

    static ModuleObservation of(ModuleOperatorView module, ModuleGenerationReport report) {
        return new ModuleObservation(
                module,
                report.health().status().name(),
                report.health().summary(),
                report.startedAt().map(Instant::toString).orElse(null),
                report.artifact().orElse(null),
                report.instances(),
                report.resources(),
                report.retiringGenerations(),
                report.retirementFailure().map(ModuleFailure::message).orElse(null));
    }
}
