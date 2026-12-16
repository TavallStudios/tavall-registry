package org.tavall.registry.module;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tavall.dependency.maps.DependencyMap;
import org.tavall.registry.module.instance.ModuleInstanceOwner;
import org.tavall.registry.module.instance.ModuleInstanceScope;
import org.tavall.registry.module.operator.ModuleObservation;
import org.tavall.registry.module.operator.ModuleOperatorService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A module that hands over ({@link ModuleReloadOrder#START_THEN_STOP}) on a real registry: it serves without a
 * gap, a broken replacement changes nothing, and a replaced generation takes its sessions, resources and
 * bindings with it.
 */
final class ModuleGenerationHandoverIntegrationTest {

    private static final RuntimeTarget TARGET = RuntimeTarget.of("handover-test");
    private static final ModuleId SYSTEM = ModuleId.of("surface-system");
    private static final ModuleId DOCS = ModuleId.of("docs");
    private static final ModuleId TIMES = ModuleId.of("times");
    private static final CapabilityId DOCS_PAGES = CapabilityId.of("docs:pages");

    private final List<String> events = new ArrayList<>();
    private final Queue<Generation> replacements = new ArrayDeque<>();
    private final DependencyMap dependencies = new DependencyMap();
    private ModuleLifecycleRegistry registry;
    private String serving;

    @BeforeEach
    void start() throws Exception {
        registry = new ModuleLifecycleRegistry(UUID.randomUUID(), TARGET, dependencies,
                new HostLifecycleBoundary(Runnable::run, thread -> true),
                LifecycleTestPolicies.allowAll(), new InMemoryDesiredStateSnapshotProvider(),
                LifecycleTestPolicies.acceptAllRollbacks());
        registry.whenReady().toCompletableFuture().get(5, TimeUnit.SECONDS);
        registry.registerModule(ModuleDescriptor.builder(SYSTEM, ModulePrimaryType.SYSTEM, TARGET).build(), null);
        registry.registerModule(ModuleDescriptor.builder(DOCS, ModulePrimaryType.FEATURE, TARGET).parentSystemId(SYSTEM)
                .addProvidedCapability(DOCS_PAGES).reloadSupported(true).build(), replacements::poll);
        registry.registerModule(ModuleDescriptor.builder(TIMES, ModulePrimaryType.FEATURE, TARGET).parentSystemId(SYSTEM)
                .reloadSupported(true).build(), null);
        replacements.add(new Generation("first"));
        registry.reconcileDesiredStatesAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(List.of("first loads", "first starts", "first serves"), events);
        events.clear();
    }

    @AfterEach
    void stop() {
        registry.close();
    }

    @Test
    void theRunningGenerationServesUntilItsReplacementStarted() {
        Generation second = new Generation("second");
        second.start = new CompletableFuture<>();
        replacements.add(second);

        CompletableFuture<ModuleLifecycleResult> reload = reload().toCompletableFuture();

        assertFalse(reload.isDone());
        assertEquals("first", serving);
        assertEquals(ModuleLifecycleState.ENABLED, docs().state());
        assertEquals(1L, docs().lifecycleGeneration());
        assertTrue(registry.isCapabilityAvailable(DOCS_PAGES), "the module never becomes unavailable");
        long siblingGeneration = registry.findModule(TIMES).orElseThrow().lifecycleGeneration();

        second.start.complete(null);

        assertTrue(reload.join().succeeded());
        assertEquals("second", serving);
        assertEquals(2L, docs().lifecycleGeneration());
        assertEquals(List.of("second loads", "second starts", "second serves",
                "first quiesces", "first drains", "first closes"), events);
        assertEquals(siblingGeneration, registry.findModule(TIMES).orElseThrow().lifecycleGeneration(),
                "reloading one module leaves its sibling alone");
    }

    @Test
    void aReplacementThatDoesNotStartChangesNothing() {
        Generation broken = new Generation("broken");
        broken.start = CompletableFuture.failedFuture(new IllegalStateException("no database"));
        replacements.add(broken);

        ModuleLifecycleResult refused = reload().toCompletableFuture().join();

        assertFalse(refused.succeeded());
        assertEquals("reload_start_failed", refused.failure().code());
        assertEquals("first", serving);
        assertEquals(ModuleLifecycleState.ENABLED, docs().state());
        assertEquals(1L, docs().lifecycleGeneration());
        assertEquals(List.of("broken loads", "broken starts", "broken closes"), events);
        assertEquals("reload_start_failed", docs().failure().orElseThrow().code());

        replacements.add(new Generation("third"));
        assertTrue(reload().toCompletableFuture().join().succeeded());
        assertEquals(3L, docs().lifecycleGeneration(), "a failed replacement's number is never reused");
        assertTrue(docs().failure().isEmpty());
    }

    @Test
    void aReplacementThatCannotPublishHandsTrafficBack() {
        Generation conflicting = new Generation("conflicting");
        conflicting.activationFailure = new IllegalStateException("route is owned by another module");
        replacements.add(conflicting);

        ModuleLifecycleResult refused = reload().toCompletableFuture().join();

        assertEquals("reload_activation_failed", refused.failure().code());
        assertEquals("first", serving);
        assertEquals(List.of("conflicting loads", "conflicting starts", "first serves",
                "conflicting quiesces", "conflicting drains", "conflicting closes"), events);
    }

    @Test
    void aModuleThatSuppliesNoReplacementKeepsRunning() {
        ModuleLifecycleResult refused = reload().toCompletableFuture().join();

        assertEquals("reload_prepare_failed", refused.failure().code());
        assertEquals("first", serving);
        assertTrue(events.isEmpty());
    }

    @Test
    void bindingsChangeHandsOnlyWhenTheReplacementTakesOver() {
        Generation second = new Generation("second");
        second.binding = new Clock("second");
        second.start = new CompletableFuture<>();
        Generation first = new Generation("rebound");
        first.binding = new Clock("rebound");
        replacements.add(first);
        assertTrue(reload().toCompletableFuture().join().succeeded());
        replacements.add(second);

        CompletableFuture<ModuleLifecycleResult> reload = reload().toCompletableFuture();

        assertSame(first.binding, dependencies.findInstance(Clock.class), "the host still sees the running binding");
        assertSame(second.binding, second.context.findDependency(Clock.class), "the replacement sees its own");

        second.start.complete(null);

        assertTrue(reload.join().succeeded());
        assertSame(second.binding, dependencies.findInstance(Clock.class), "closing the old generation keeps the new binding");
    }

    @Test
    void eachSessionOwnsItsInstanceAndAReloadClosesThemAll() {
        IModuleContext first = currentContext();
        ModuleInstanceOwner ada = ModuleInstanceOwner.of(ModuleInstanceScope.SESSION, "ada");
        ModuleInstanceOwner lin = ModuleInstanceOwner.of(ModuleInstanceScope.SESSION, "lin");
        ModuleInstanceOwner account = ModuleInstanceOwner.of(ModuleInstanceScope.ACCOUNT, "acme");

        Draft adaDraft = first.instances().instance(ada, Draft.class, () -> new Draft("ada"));
        Draft linDraft = first.instances().instance(lin, Draft.class, () -> new Draft("lin"));
        Draft accountDraft = first.instances().instance(account, Draft.class, () -> new Draft("acme"));

        assertNotSame(adaDraft, linDraft);
        assertSame(adaDraft, first.instances().instance(ada, Draft.class, () -> new Draft("never created")));
        assertEquals("ACCOUNT 1/1, SESSION 2/2", counts());

        assertEquals(1, first.instances().release(lin));
        assertEquals(List.of("lin draft closed"), events);
        assertTrue(first.instances().find(lin, Draft.class).isEmpty());
        assertEquals("ACCOUNT 1/1, SESSION 1/1", counts());
        events.clear();

        replacements.add(new Generation("second"));
        assertTrue(reload().toCompletableFuture().join().succeeded());

        assertTrue(adaDraft.closed && accountDraft.closed);
        assertEquals(List.of("acme draft closed", "ada draft closed"), events.subList(events.size() - 2, events.size()),
                "newest first, after the generation closed");
        assertEquals("", counts(), "the new generation starts empty");
        assertThrows(IllegalStateException.class,
                () -> first.instances().instance(ada, Draft.class, () -> new Draft("late")),
                "a retired generation accepts no new session");
    }

    @Test
    void concurrentRequestsOfOneSessionShareOneInstance() throws Exception {
        IModuleContext running = currentContext();
        ModuleInstanceOwner session = ModuleInstanceOwner.of(ModuleInstanceScope.SESSION, "busy");
        AtomicInteger created = new AtomicInteger();
        try (ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Draft>> drafts = new ArrayList<>();
            for (int request = 0; request < 64; request++) {
                drafts.add(requests.submit(() -> running.instances().instance(session, Draft.class, () -> {
                    created.incrementAndGet();
                    return new Draft("busy");
                })));
            }
            Draft shared = drafts.getFirst().get(5, TimeUnit.SECONDS);
            for (Future<Draft> draft : drafts) {
                assertSame(shared, draft.get(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, created.get());
    }

    @Test
    void operatorsSeeTheArtifactTheCountsAndAnUncleanCleanup() {
        ModuleOperatorService operators = new ModuleOperatorService(registry, id -> true);
        Generation second = new Generation("second");
        second.artifact = new ModuleArtifact("a".repeat(64), "tavall-storage://artifacts/sha256/" + "a".repeat(64),
                "0.2.0", "4f2c1d7", 2L);
        replacements.add(second);
        assertTrue(reload().toCompletableFuture().join().succeeded());

        ModuleObservation running = operators.observe("docs").orElseThrow();
        assertEquals("a".repeat(64), running.artifact().sha256());
        assertEquals("HEALTHY", running.health());
        assertTrue(running.instances().isEmpty(), "observing creates no instance");
        assertEquals(1, running.resources());
        assertEquals(null, running.cleanupFailure());

        second.drain = new CompletableFuture<>();
        replacements.add(new Generation("third"));
        assertTrue(reload().toCompletableFuture().join().succeeded(), "a reload does not wait for the old generation");
        assertEquals(List.of(2L), operators.observe("docs").orElseThrow().retiringGenerations());
        assertFalse(second.resourceClosed);

        second.drain.completeExceptionally(new IllegalStateException("a stream never ended"));

        ModuleObservation after = operators.observe("docs").orElseThrow();
        assertTrue(after.retiringGenerations().isEmpty());
        assertTrue(after.cleanupFailure().contains("a stream never ended"));
        assertTrue(second.resourceClosed, "a failed drain still releases the generation's resources");
        assertTrue(operators.observe("unknown").isEmpty());
    }

    @Test
    void shuttingDownClosesAGenerationThatStillDrains() throws Exception {
        Generation second = new Generation("second");
        second.drain = new CompletableFuture<>();
        replacements.add(second);
        assertTrue(reload().toCompletableFuture().join().succeeded());
        replacements.add(new Generation("third"));
        assertTrue(reload().toCompletableFuture().join().succeeded());

        registry.closeAsync().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertTrue(second.resourceClosed);
    }

    private CompletionStage<ModuleLifecycleResult> reload() {
        ModuleSnapshot docs = docs();
        return registry.reloadAsync(ModuleLifecycleRequest.request(registry.runtimeEpochId(), "operator", DOCS,
                ModuleLifecycleOperation.RELOAD, docs.configGeneration(), docs.lifecycleGeneration()));
    }

    private ModuleSnapshot docs() {
        return registry.findModule(DOCS).orElseThrow();
    }

    private IModuleContext currentContext() {
        Generation probe = new Generation("probe");
        replacements.add(probe);
        assertTrue(reload().toCompletableFuture().join().succeeded());
        events.clear();
        return probe.context;
    }

    private String counts() {
        return String.join(", ", registry.reportGeneration(DOCS).orElseThrow().instances().stream()
                .map(count -> count.scope() + " " + count.owners() + "/" + count.instances()).toList());
    }

    private record Clock(String name) {
    }

    private final class Draft implements AutoCloseable {
        private final String owner;
        private boolean closed;

        private Draft(String owner) {
            this.owner = owner;
        }

        @Override
        public void close() {
            closed = true;
            events.add(owner + " draft closed");
        }
    }

    private final class Generation implements IModuleLifecycleParticipant {
        private final String name;
        private CompletableFuture<Void> start = CompletableFuture.completedFuture(null);
        private CompletableFuture<Void> drain = CompletableFuture.completedFuture(null);
        private RuntimeException activationFailure;
        private Clock binding;
        private ModuleArtifact artifact;
        private IModuleContext context;
        private boolean resourceClosed;

        private Generation(String name) {
            this.name = name;
        }

        @Override
        public ModuleReloadOrder reloadOrder() {
            return ModuleReloadOrder.START_THEN_STOP;
        }

        @Override
        public Optional<ModuleArtifact> artifact() {
            return Optional.ofNullable(artifact);
        }

        @Override
        public CompletionStage<Void> onLoadAsync(IModuleContext loading) {
            events.add(name + " loads");
            context = loading;
            loading.registerResource("connection of " + name, () -> resourceClosed = true);
            if (binding != null) {
                loading.registerDependency(Clock.class, binding);
            }
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> onStartAsync(IModuleContext starting) {
            events.add(name + " starts");
            return start;
        }

        @Override
        public void onActivate(IModuleContext activating) {
            if (activationFailure != null) {
                throw activationFailure;
            }
            events.add(name + " serves");
            serving = name;
        }

        @Override
        public CompletionStage<Void> onQuiesceAsync(IModuleContext quiescing) {
            events.add(name + " quiesces");
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<Void> onDrainAsync(IModuleContext draining) {
            events.add(name + " drains");
            return drain;
        }

        @Override
        public CompletionStage<Void> onCloseAsync(IModuleContext closing) {
            events.add(name + " closes");
            return CompletableFuture.completedFuture(null);
        }
    }
}
