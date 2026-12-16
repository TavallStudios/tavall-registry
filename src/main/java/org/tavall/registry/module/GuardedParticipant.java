package org.tavall.registry.module;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Keeps broken module code away from the registry. A participant may throw, return no stage or fail to be
 * created: each of these becomes the failed stage the registry knows how to record, so a caller always gets an
 * answer and the module's resources are always closed.
 */
final class GuardedParticipant implements IModuleLifecycleParticipant {

    private final IModuleLifecycleParticipant module;

    private GuardedParticipant(IModuleLifecycleParticipant module) {
        this.module = Objects.requireNonNull(module, "module");
    }

    /**
     * Creates the participant of one generation.
     *
     * @param supplier what the module registered
     * @return guarded participant, one that fails to load when the supplier threw, or null when it supplied none
     */
    static IModuleLifecycleParticipant create(Supplier<IModuleLifecycleParticipant> supplier) {
        try {
            IModuleLifecycleParticipant module = supplier.get();
            return module == null ? null : new GuardedParticipant(module);
        } catch (Exception | LinkageError | AssertionError failure) {
            return new GuardedParticipant(new IModuleLifecycleParticipant() {
                @Override
                public CompletionStage<Void> onLoadAsync(IModuleContext context) {
                    return CompletableFuture.failedFuture(failure);
                }
            });
        }
    }

    @Override
    public CompletionStage<Void> onLoadAsync(IModuleContext context) {
        return run("onLoadAsync", () -> module.onLoadAsync(context));
    }

    @Override
    public CompletionStage<Void> onStartAsync(IModuleContext context) {
        return run("onStartAsync", () -> module.onStartAsync(context));
    }

    @Override
    public void onActivate(IModuleContext context) {
        try {
            module.onActivate(context);
        } catch (LinkageError | AssertionError failure) {
            throw new IllegalStateException(failure.toString(), failure);
        }
    }

    @Override
    public CompletionStage<Void> onQuiesceAsync(IModuleContext context) {
        return run("onQuiesceAsync", () -> module.onQuiesceAsync(context));
    }

    @Override
    public CompletionStage<Void> onDrainAsync(IModuleContext context) {
        return run("onDrainAsync", () -> module.onDrainAsync(context));
    }

    @Override
    public CompletionStage<Void> onCloseAsync(IModuleContext context) {
        return run("onCloseAsync", () -> module.onCloseAsync(context));
    }

    @Override
    public ResidualObligationPolicy residualObligationPolicy() {
        return module.residualObligationPolicy();
    }

    @Override
    public ModuleReloadOrder reloadOrder() {
        return module.reloadOrder();
    }

    @Override
    public Optional<ModuleArtifact> artifact() {
        return module.artifact();
    }

    private CompletionStage<Void> run(String step, Supplier<CompletionStage<Void>> code) {
        try {
            CompletionStage<Void> stage = code.get();
            return stage != null ? stage : CompletableFuture.failedFuture(
                    new IllegalStateException(module.getClass().getName() + "." + step + " returned nothing"));
        } catch (Exception | LinkageError | AssertionError failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }
}
