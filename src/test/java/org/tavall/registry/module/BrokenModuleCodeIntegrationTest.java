package org.tavall.registry.module;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tavall.dependency.maps.DependencyMap;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Module code that throws instead of returning a failed stage. Whichever step breaks, the caller gets an answer,
 * the module says why, its resources are closed, its sibling keeps running, and the next attempt can succeed.
 */
final class BrokenModuleCodeIntegrationTest {

    private static final RuntimeTarget TARGET = RuntimeTarget.of("broken-module-test");
    private static final ModuleId SYSTEM = ModuleId.of("surface-system");
    private static final ModuleId DOCS = ModuleId.of("docs");
    private static final ModuleId TIMES = ModuleId.of("times");

    private final List<String> closed = new ArrayList<>();
    private final Queue<Supplier<IModuleLifecycleParticipant>> generations = new ArrayDeque<>();
    private ModuleLifecycleRegistry registry;

    @BeforeEach
    void start() throws Exception {
        registry = new ModuleLifecycleRegistry(UUID.randomUUID(), TARGET, new DependencyMap(),
                new HostLifecycleBoundary(Runnable::run, thread -> true),
                LifecycleTestPolicies.allowAll(), new InMemoryDesiredStateSnapshotProvider(),
                LifecycleTestPolicies.acceptAllRollbacks());
        registry.whenReady().toCompletableFuture().get(5, TimeUnit.SECONDS);
        registry.registerModule(ModuleDescriptor.builder(SYSTEM, ModulePrimaryType.SYSTEM, TARGET).build(), null);
        registry.registerModule(ModuleDescriptor.builder(DOCS, ModulePrimaryType.FEATURE, TARGET).parentSystemId(SYSTEM)
                .reloadSupported(true).build(), () -> generations.remove().get());
        registry.registerModule(ModuleDescriptor.builder(TIMES, ModulePrimaryType.FEATURE, TARGET).parentSystemId(SYSTEM)
                .build(), null);
    }

    @AfterEach
    void stop() {
        registry.close();
    }

    @Test
    void aModuleThatCannotBeCreatedFailsToLoad() throws Exception {
        generations.add(() -> {
            throw new NoClassDefFoundError("demo/Missing");
        });
        assertFailsToStart("module_load_failed", "demo/Missing");
    }

    @Test
    void aModuleThatThrowsWhileItLoadsFailsToLoad() throws Exception {
        generations.add(() -> new Generation("load", () -> {
            throw new IllegalArgumentException("no entrypoint");
        }));
        assertFailsToStart("module_load_failed", "no entrypoint");
        assertEquals(List.of("load"), closed, "what it registered before it broke is closed");
    }

    @Test
    void aModuleThatThrowsWhileItStartsAnswersTheCaller() throws Exception {
        generations.add(() -> new Generation("start", () -> {
            throw new IllegalStateException("no database");
        }));
        assertFailsToStart("module_start_failed", "no database");
        assertEquals(List.of("start"), closed);
    }

    @Test
    void aStepThatReturnsNothingIsAFailureToo() throws Exception {
        generations.add(() -> new Generation("start", () -> null));
        assertFailsToStart("module_start_failed", "onStartAsync returned nothing");
    }

    @Test
    void aModuleThatThrowsWhileItStopsIsReportedAndClosed() throws Exception {
        generations.add(() -> new Generation("none", null));
        reconcile();
        assertTrue(run(ModuleLifecycleOperation.DISABLE).succeeded());
        assertTrue(run(ModuleLifecycleOperation.UNLOAD).succeeded());
        for (String step : List.of("quiesce", "drain")) {
            generations.add(() -> new Generation(step, () -> {
                throw new AssertionError(step + " broke");
            }));
            assertTrue(run(ModuleLifecycleOperation.ENABLE).succeeded());
            closed.clear();
            ModuleLifecycleResult disabled = run(ModuleLifecycleOperation.DISABLE);
            assertFalse(disabled.succeeded());
            assertEquals("module_drain_failed", disabled.failure().code());
            assertTrue(docs().failure().orElseThrow().message().contains(step + " broke"));
            assertEquals(List.of(step), closed);
            generations.add(() -> new Generation("none", null));
            assertTrue(run(ModuleLifecycleOperation.ENABLE).succeeded());
            assertTrue(run(ModuleLifecycleOperation.DISABLE).succeeded());
            assertTrue(run(ModuleLifecycleOperation.UNLOAD).succeeded());
        }
    }

    @Test
    void aReloadWhoseNewGenerationThrowsAnswersTheCaller() throws Exception {
        generations.add(() -> new Generation("none", null));
        reconcile();
        for (String step : List.of("load", "start")) {
            generations.add(() -> new Generation(step, () -> {
                throw new IllegalStateException(step + " broke");
            }));
            ModuleLifecycleResult reload = run(ModuleLifecycleOperation.RELOAD);
            assertFalse(reload.succeeded());
            assertEquals("reload_start_failed", reload.failure().code());
            assertTrue(reload.failure().message().contains(step + " broke"));
            assertEquals(ModuleLifecycleState.FAILED, docs().state());
        }
    }

    private void assertFailsToStart(String code, String reason) throws Exception {
        reconcile();
        assertEquals(ModuleLifecycleState.FAILED, docs().state());
        assertEquals(code, docs().failure().orElseThrow().code());
        assertTrue(docs().failure().orElseThrow().message().contains(reason), () -> docs().failure().toString());
        assertEquals(ModuleLifecycleState.ENABLED, registry.findModule(TIMES).orElseThrow().state(), "its sibling runs");

        generations.add(() -> new Generation("none", null));
        reconcile();
        assertEquals(ModuleLifecycleState.ENABLED, docs().state(), "a working generation starts afterwards");
        assertTrue(docs().failure().isEmpty());
    }

    private void reconcile() throws Exception {
        registry.reconcileDesiredStatesAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private ModuleLifecycleResult run(ModuleLifecycleOperation operation) throws Exception {
        ModuleSnapshot docs = docs();
        ModuleLifecycleRequest request = ModuleLifecycleRequest.request(registry.runtimeEpochId(), "operator", DOCS, operation,
                docs.configGeneration(), docs.lifecycleGeneration());
        CompletionStage<ModuleLifecycleResult> result = switch (operation) {
            case ENABLE -> registry.enableAsync(request);
            case DISABLE -> registry.disableAsync(request);
            case RELOAD -> registry.reloadAsync(request);
            case UNLOAD -> registry.unloadAsync(request);
            default -> throw new IllegalArgumentException(operation.name());
        };
        return result.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private ModuleSnapshot docs() {
        return registry.findModule(DOCS).orElseThrow();
    }

    /** A generation that breaks at one step, and owns one resource that records its close. */
    private final class Generation implements IModuleLifecycleParticipant {

        private final String broken;
        private final Supplier<CompletionStage<Void>> step;

        Generation(String broken, Supplier<CompletionStage<Void>> step) {
            this.broken = broken;
            this.step = step;
        }

        @Override
        public CompletionStage<Void> onLoadAsync(IModuleContext context) {
            context.registerResource("resource of " + broken, () -> closed.add(broken));
            return at("load");
        }

        @Override
        public CompletionStage<Void> onStartAsync(IModuleContext context) {
            return at("start");
        }

        @Override
        public CompletionStage<Void> onQuiesceAsync(IModuleContext context) {
            return at("quiesce");
        }

        @Override
        public CompletionStage<Void> onDrainAsync(IModuleContext context) {
            return at("drain");
        }

        private CompletionStage<Void> at(String name) {
            return name.equals(broken) ? step.get() : CompletableFuture.completedFuture(null);
        }
    }
}
