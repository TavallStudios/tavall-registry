package org.tavall.registry.module;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Replaces a running module reload epoch without an interval in which nobody serves
 * ({@link ModuleReloadOrder#START_THEN_STOP}).
 * <p>
 * The replacement loads and starts beside the running reload epoch. Once it started, it is activated and takes
 * over the running reload epoch's bindings on the host boundary. Only then does the old reload epoch quiesce,
 * drain and close. A replacement that fails at any point is closed, and the running reload epoch never notices.
 * <p>
 * The class name is retained in Stage A for compatibility; new code uses reload-epoch terminology.
 */
final class GenerationHandoverCoordinator {

    private final HostLifecycleBoundary hostBoundary;
    private final Set<ScopedModuleContext> retiring = ConcurrentHashMap.newKeySet();

    GenerationHandoverCoordinator(HostLifecycleBoundary hostBoundary) {
        this.hostBoundary = Objects.requireNonNull(hostBoundary, "hostBoundary must not be null");
    }

    /**
     * Starts a replacement for the entry's running generation and lets it take over.
     *
     * @param entry active module entry; must run a participant
     * @return completes on the host boundary: empty when the replacement serves, else why it does not
     */
    CompletionStage<Optional<ModuleFailure>> handOver(ModuleEntry entry) {
        hostBoundary.assertHostBoundary("handOver");
        IModuleLifecycleParticipant running = entry.activeParticipant();
        ScopedModuleContext runningContext = entry.context();
        IModuleLifecycleParticipant replacement = entry.createParticipantInstance();
        if (replacement == null) {
            return CompletableFuture.completedFuture(Optional.of(
                    ModuleFailure.of("reload_prepare_failed", "The module supplied no replacement")));
        }
        ScopedModuleContext replacementContext =
                ScopedModuleContext.replacing(runningContext, entry.descriptor(), entry.reserveReloadEpoch());

        CompletableFuture<Optional<ModuleFailure>> outcome = new CompletableFuture<>();
        replacement.onLoadAsync(replacementContext)
                .thenCompose(loaded -> replacement.onStartAsync(replacementContext))
                .whenComplete((started, startFailure) -> hostBoundary.marshalToHost(() -> {
                    if (startFailure != null) {
                        retire(entry, replacement, replacementContext, false);
                        outcome.complete(Optional.of(ModuleFailure.from("reload_start_failed", unwrap(startFailure))));
                        return;
                    }
                    Optional<ModuleFailure> refused =
                            activate(entry, running, runningContext, replacement, replacementContext);
                    if (refused.isPresent()) {
                        retire(entry, replacement, replacementContext, true);
                    } else {
                        retire(entry, running, runningContext, true);
                    }
                    outcome.complete(refused);
                }, outcome));
        return outcome;
    }

    /** Closes reload epochs that are still finishing, for a runtime that shuts down. Runs on the host boundary. */
    void closeRetiring() {
        hostBoundary.assertHostBoundary("closeRetiring");
        for (ScopedModuleContext context : retiring) {
            closeContext(context);
        }
        retiring.clear();
    }

    private static Optional<ModuleFailure> activate(
            ModuleEntry entry,
            IModuleLifecycleParticipant running,
            ScopedModuleContext runningContext,
            IModuleLifecycleParticipant replacement,
            ScopedModuleContext replacementContext
    ) {
        if (entry.context() != runningContext || entry.state() != ModuleLifecycleState.ENABLED) {
            return Optional.of(ModuleFailure.of("reload_superseded",
                    "The module stopped or changed while its replacement was starting"));
        }
        try {
            replacement.onActivate(replacementContext);
        } catch (RuntimeException failure) {
            running.onActivate(runningContext);
            return Optional.of(ModuleFailure.from("reload_activation_failed", failure));
        }
        try {
            replacementContext.takeOver();
        } catch (RuntimeException failure) {
            running.onActivate(runningContext);
            return Optional.of(ModuleFailure.from("reload_takeover_failed", failure));
        }
        entry.replaceReloadEpoch(replacement, replacementContext);
        return Optional.empty();
    }

    /**
     * Lets a reload epoch that no longer serves finish and close. Every step runs even when an earlier one
     * failed, so a broken drain still releases the reload epoch's resources.
     */
    private void retire(
            ModuleEntry entry,
            IModuleLifecycleParticipant participant,
            ScopedModuleContext context,
            boolean started
    ) {
        entry.beginRetirement(context.reloadEpoch());
        context.setQuiescing(true);
        retiring.add(context);

        CompletionStage<Throwable> drained = !started
                ? CompletableFuture.completedFuture(null)
                : failureOf(participant.onQuiesceAsync(context))
                        .thenCompose(quiesceFailure -> failureOf(participant.onDrainAsync(context))
                                .thenApply(drainFailure -> first(quiesceFailure, drainFailure)));
        drained.thenCompose(earlier -> failureOf(participant.onCloseAsync(context))
                        .thenApply(closeFailure -> first(earlier, closeFailure)))
                .whenComplete((failure, unexpected) -> hostBoundary.marshalToHost(() -> {
                    Throwable broken = first(first(failure, unexpected), closeContext(context));
                    retiring.remove(context);
                    entry.finishRetirement(context.reloadEpoch(),
                            broken == null ? null : ModuleFailure.from("generation_cleanup_failed", unwrap(broken)));
                }, new CompletableFuture<Void>()));
    }

    private static Throwable closeContext(ScopedModuleContext context) {
        try {
            context.close();
            return null;
        } catch (Exception failure) {
            return failure;
        }
    }

    private static Throwable first(Throwable earlier, Throwable later) {
        return earlier == null ? later : earlier;
    }

    private static CompletionStage<Throwable> failureOf(CompletionStage<Void> step) {
        return step.handle((ignored, failure) -> failure);
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }
}
