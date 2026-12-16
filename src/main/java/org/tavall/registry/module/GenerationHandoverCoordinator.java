package org.tavall.registry.module;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Replaces a running module generation without an interval in which nobody serves
 * ({@link ModuleReloadOrder#START_THEN_STOP}).
 * <p>
 * The replacement loads and starts beside the running generation. Once it started, it is activated and takes
 * over the running generation's bindings on the host boundary. Only then does the old generation quiesce,
 * drain and close. A replacement that fails at any point is closed, and the running generation never notices.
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
        IModuleLifecycleParticipant replacement;
        try {
            replacement = Objects.requireNonNull(entry.createParticipantInstance(), "The module supplied no replacement");
        } catch (RuntimeException | LinkageError failure) {
            return CompletableFuture.completedFuture(Optional.of(ModuleFailure.from("reload_prepare_failed", failure)));
        }
        ScopedModuleContext replacementContext =
                ScopedModuleContext.replacing(runningContext, entry.descriptor(), entry.reserveGeneration());

        CompletableFuture<Optional<ModuleFailure>> outcome = new CompletableFuture<>();
        attempt(() -> replacement.onLoadAsync(replacementContext))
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

    /** Closes generations that are still finishing, for a runtime that shuts down. Runs on the host boundary. */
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
        } catch (RuntimeException | LinkageError failure) {
            running.onActivate(runningContext);
            return Optional.of(ModuleFailure.from("reload_activation_failed", failure));
        }
        try {
            replacementContext.takeOver();
        } catch (RuntimeException failure) {
            running.onActivate(runningContext);
            return Optional.of(ModuleFailure.from("reload_takeover_failed", failure));
        }
        entry.replaceGeneration(replacement, replacementContext);
        return Optional.empty();
    }

    /**
     * Lets a generation that no longer serves finish and close. Every step runs even when an earlier one
     * failed, so a broken drain still releases the generation's resources.
     */
    private void retire(
            ModuleEntry entry,
            IModuleLifecycleParticipant participant,
            ScopedModuleContext context,
            boolean started
    ) {
        entry.beginRetirement(context.generation());
        context.setQuiescing(true);
        retiring.add(context);

        CompletionStage<Throwable> drained = !started
                ? CompletableFuture.completedFuture(null)
                : failureOf(() -> participant.onQuiesceAsync(context))
                        .thenCompose(quiesceFailure -> failureOf(() -> participant.onDrainAsync(context))
                                .thenApply(drainFailure -> first(quiesceFailure, drainFailure)));
        drained.thenCompose(earlier -> failureOf(() -> participant.onCloseAsync(context))
                        .thenApply(closeFailure -> first(earlier, closeFailure)))
                .whenComplete((failure, unexpected) -> hostBoundary.marshalToHost(() -> {
                    Throwable broken = first(first(failure, unexpected), closeContext(context));
                    retiring.remove(context);
                    entry.finishRetirement(context.generation(),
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

    private static CompletionStage<Throwable> failureOf(Supplier<CompletionStage<Void>> step) {
        return attempt(step).handle((ignored, failure) -> failure);
    }

    private static CompletionStage<Void> attempt(Supplier<CompletionStage<Void>> step) {
        try {
            return step.get();
        } catch (RuntimeException | LinkageError failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private static Throwable unwrap(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }
}
