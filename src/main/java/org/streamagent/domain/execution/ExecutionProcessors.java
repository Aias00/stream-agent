package org.streamagent.domain.execution;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Typed, explicitly allowlisted handlers. The ordered plan is immutable for the duration of a run.
 */
@Service
public final class ExecutionProcessors {
    public static final String DEFAULT_ALLOWED =
            "context.static@1,model.output-limit@1,tool.deny@1,result.required-fields@1";
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private final Map<String, LifecycleProcessor> handlers;

    public record CatalogEntry(
            String id,
            String version,
            ProcessorPlan.Kind kind,
            String description,
            com.fasterxml.jackson.databind.JsonNode configSchema) {
        public CatalogEntry {
            new LifecycleProcessor.Descriptor(id, version, kind);
            if (description == null || description.length() > 512)
                throw new IllegalArgumentException("invalid processor description");
            if (configSchema != null
                    && (!configSchema.isObject() || configSchema.toString().length() > 16384))
                throw new IllegalArgumentException("invalid processor config schema");
            configSchema = configSchema == null ? null : configSchema.deepCopy();
        }

        @Override
        public com.fasterxml.jackson.databind.JsonNode configSchema() {
            return configSchema == null ? null : configSchema.deepCopy();
        }
    }

    private final List<CatalogEntry> catalog;

    public static final class Rejected extends IllegalStateException {
        public Rejected(String code) {
            super(code);
        }
    }

    public ExecutionProcessors(
            List<LifecycleProcessor> external,
            @Value("${agent.execution.processors.allowed:" + DEFAULT_ALLOWED + "}")
                    String allowed) {
        var permitted = new HashSet<String>();
        if (!allowed.isBlank())
            for (var key : allowed.split(",", -1)) {
                if (!key.matches("[a-z][a-z0-9_.-]{0,63}@[A-Za-z0-9_.-]{1,32}")
                        || !permitted.add(key))
                    throw new IllegalArgumentException("invalid processor allowlist");
            }
        var registered = new LinkedHashMap<String, LifecycleProcessor>();
        var all = new ArrayList<>(BuiltinProcessors.all());
        all.addAll(external);
        for (var processor : all) {
            var descriptor = Objects.requireNonNull(processor.descriptor());
            boolean typed =
                    switch (descriptor.kind()) {
                        case CONTEXT -> processor instanceof LifecycleProcessor.ContextContributor;
                        case MODEL -> processor instanceof LifecycleProcessor.ModelWrapper;
                        case TOOL_POLICY -> processor instanceof LifecycleProcessor.ToolPolicy;
                        case RESULT -> processor instanceof LifecycleProcessor.ResultAcceptance;
                    };
            if (!typed || registered.putIfAbsent(descriptor.key(), processor) != null)
                throw new IllegalArgumentException("invalid or duplicate processor registration");
        }
        // A typo in an operator's allowlist must not silently weaken the intended policy.
        if (!registered.keySet().containsAll(permitted))
            throw new IllegalArgumentException("allowlisted processor is not installed");
        registered.keySet().retainAll(permitted);
        handlers = Map.copyOf(registered);
        // Capture static metadata at registration; directory reads never invoke processor hooks.
        catalog =
                handlers.values().stream()
                        .sorted(Comparator.comparing(processor -> processor.descriptor().key()))
                        .map(
                                processor -> {
                                    var descriptor = processor.descriptor();
                                    return new CatalogEntry(
                                            descriptor.id(),
                                            descriptor.version(),
                                            descriptor.kind(),
                                            processor.description(),
                                            processor.configSchema());
                                })
                        .toList();
    }

    public void validate(ProcessorPlan plan) {
        if (plan == null) return;
        for (var binding : plan.bindings()) handler(binding).validate(binding.config());
    }

    public void validatePublication(ProcessorPlan plan, ProcessorPublication publication) {
        Objects.requireNonNull(publication).requireRuntime();
        validate(plan);
        if (plan != null)
            for (var binding : plan.bindings())
                handler(binding).validatePublication(binding.config(), publication);
    }

    public boolean supports(ProcessorPlan plan) {
        if (plan == null) return true;
        return plan.bindings().stream()
                .allMatch(
                        b ->
                                handlers.containsKey(b.key())
                                        && handlers.get(b.key()).descriptor().kind() == b.kind());
    }

    /**
     * Only these immutable built-ins are known to have no effects before the first model admission.
     */
    public static boolean replaySafeBeforeModelAdmission(ProcessorPlan plan) {
        var pure =
                Set.of(
                        "context.static@1",
                        "model.output-limit@1",
                        "tool.deny@1",
                        "result.required-fields@1");
        return plan == null
                || plan.bindings().stream().allMatch(binding -> pure.contains(binding.key()));
    }

    public List<LifecycleProcessor.Descriptor> descriptors() {
        return handlers.values().stream()
                .map(LifecycleProcessor::descriptor)
                .sorted(Comparator.comparing(LifecycleProcessor.Descriptor::key))
                .toList();
    }

    public List<CatalogEntry> catalog() {
        return catalog;
    }

    private LifecycleProcessor handler(ProcessorPlan.Binding binding) {
        var handler = handlers.get(binding.key());
        if (handler == null || handler.descriptor().kind() != binding.kind())
            throw new IllegalArgumentException("processor version or kind unavailable");
        return handler;
    }

    public Scope open(ExecutionContext context, ProcessorPlan plan) {
        Objects.requireNonNull(context);
        if (CURRENT.get() != null)
            throw new IllegalStateException("nested execution processor scope");
        validate(plan);
        context.checkActive();
        var scope = new Scope(context, plan);
        CURRENT.set(scope);
        return scope;
    }

    public static Scope current() {
        return CURRENT.get();
    }

    public record Contribution(
            String processor, String version, int order, String content, String sha256) {}

    public final class Scope implements AutoCloseable {
        private final ExecutionContext context;
        private final ProcessorPlan plan;
        private final Thread owner = Thread.currentThread();
        private volatile boolean closed;
        private final reactor.core.publisher.Sinks.Empty<Void> stopped =
                reactor.core.publisher.Sinks.empty();

        private Scope(ExecutionContext context, ProcessorPlan plan) {
            this.context = context;
            this.plan = plan;
        }

        public ExecutionContext context() {
            return context;
        }

        public ProcessorPlan plan() {
            return plan;
        }

        private List<ProcessorPlan.Binding> bindings() {
            return plan == null ? List.of() : plan.bindings();
        }

        private void check() {
            if (closed || Thread.currentThread() != owner)
                throw new IllegalStateException("processor scope used outside its worker");
            context.checkActive();
        }

        public List<Contribution> contribute() {
            check();
            var result = new ArrayList<Contribution>();
            int total = 0;
            for (int i = 0; i < bindings().size(); i++) {
                var binding = bindings().get(i);
                if (binding.kind() != ProcessorPlan.Kind.CONTEXT) continue;
                var values =
                        Objects.requireNonNull(
                                ((LifecycleProcessor.ContextContributor) handler(binding))
                                        .contribute(context, binding.config()));
                if (values.size() > 8) throw new Rejected("processor_context_limit");
                for (var text : values) {
                    if (text == null
                            || TextTerms.characters(text) > 4000
                            || (total += TextTerms.characters(text)) > 16000)
                        throw new Rejected("processor_context_limit");
                    result.add(
                            new Contribution(
                                    binding.id(),
                                    binding.version(),
                                    i,
                                    text,
                                    TextTerms.hash(text)));
                }
                check();
            }
            return List.copyOf(result);
        }

        /**
         * Wrap an already constructed model request. No alternate endpoint, tools or retry policy
         * is exposed.
         */
        public Flux<Models.ChatChunk> model(Flux<Models.ChatChunk> source) {
            check();
            var sourceSubscribed = new AtomicBoolean();
            Supplier<Flux<Models.ChatChunk>> chain =
                    () ->
                            Flux.defer(
                                    () ->
                                            closed
                                                    ? Flux.error(
                                                            new Rejected("processor_scope_closed"))
                                                    : sourceSubscribed.compareAndSet(false, true)
                                                            ? source
                                                            : Flux.error(
                                                                    new Rejected(
                                                                            "processor_model_resubscribe")));
            var ordered = bindings();
            for (int i = ordered.size() - 1; i >= 0; i--) {
                var binding = ordered.get(i);
                if (binding.kind() != ProcessorPlan.Kind.MODEL) continue;
                var next = chain;
                var used = new AtomicBoolean();
                var wrapper = (LifecycleProcessor.ModelWrapper) handler(binding);
                chain =
                        () ->
                                Objects.requireNonNull(
                                        wrapper.wrap(
                                                context,
                                                binding.config(),
                                                () -> {
                                                    if (!used.compareAndSet(false, true))
                                                        throw new Rejected(
                                                                "processor_model_reentry");
                                                    return next.get();
                                                }));
            }
            var stream = Objects.requireNonNull(chain.get());
            var subscribed = new AtomicBoolean();
            return context.cancellation()
                    .guard(
                            Flux.defer(
                                            () -> {
                                                if (closed)
                                                    return Flux.error(
                                                            new Rejected("processor_scope_closed"));
                                                context.remainingNanos();
                                                if (!subscribed.compareAndSet(false, true))
                                                    return Flux.error(
                                                            new Rejected(
                                                                    "processor_model_resubscribe"));
                                                return stream;
                                            })
                                    .takeUntilOther(stopped.asMono())
                                    .concatWith(
                                            Flux.defer(
                                                    () ->
                                                            closed
                                                                    ? Flux.error(
                                                                            new Rejected(
                                                                                    "processor_scope_closed"))
                                                                    : Flux.empty())));
        }

        public void beforeTool(String tool, boolean writes) {
            check();
            for (var binding : bindings())
                if (binding.kind() == ProcessorPlan.Kind.TOOL_POLICY) {
                    ((LifecycleProcessor.ToolPolicy) handler(binding))
                            .beforeTool(context, binding.config(), tool, writes);
                    check();
                }
        }

        public void accept(String result) {
            check();
            if (result == null || result.length() > 16000)
                throw new Rejected("processor_result_limit");
            for (var binding : bindings())
                if (binding.kind() == ProcessorPlan.Kind.RESULT) {
                    ((LifecycleProcessor.ResultAcceptance) handler(binding))
                            .accept(context, binding.config(), result);
                    check();
                }
        }

        @Override
        public void close() {
            if (closed) return;
            if (Thread.currentThread() != owner || CURRENT.get() != this)
                throw new IllegalStateException("processor scope owner mismatch");
            closed = true;
            CURRENT.remove();
            stopped.tryEmitEmpty();
        }
    }
}
