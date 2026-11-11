package org.streamagent.worker.execution;

import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.execution.AgentRuntime;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.AgentTools;

import java.util.List;

/** Native model/tool loop; no checkpoint, pause, approval or external engine support. */
@Component
@EnabledRole("worker")
public final class NativeAgentRuntime implements AgentRuntime {
    private final AgentTools tools;
    private final DurableStore store;

    public NativeAgentRuntime(AgentTools tools, DurableStore store) {
        this.tools = tools;
        this.store = store;
    }

    public boolean replaySafeBeforeModelAdmission() {
        return tools.replaySafeBeforeModelAdmission();
    }

    @Override
    public Descriptor descriptor() {
        return AgentRuntime.NATIVE_DESCRIPTOR;
    }

    @Override
    public java.util.Set<org.streamagent.domain.execution.ProcessorPlan.Kind>
            supportedProcessorKinds() {
        return java.util.Set.of(org.streamagent.domain.execution.ProcessorPlan.Kind.values());
    }

    @Override
    public Conversation open(ExecutionContext context, List<Models.Message> messages) {
        context.checkActive();
        var run = store.run(context.runId());
        if (run == null
                || !run.sessionId().equals(context.sessionId())
                || run.epoch() != context.epoch()
                || !store.active(run))
            throw new java.util.concurrent.CancellationException("native execution fenced");
        var delegate =
                tools.open(
                        run,
                        messages,
                        context.traceParent(),
                        context.cancellation(),
                        context.deadlineNanos());
        return new Conversation() {
            @Override
            public reactor.core.publisher.Flux<Models.ChatChunk> next() {
                context.checkActive();
                return delegate.next();
            }

            @Override
            public reactor.core.publisher.Flux<Models.ChatChunk> retryNext() {
                context.checkActive();
                return delegate.retryNext();
            }

            @Override
            public boolean recoverFinalAnswer(Throwable failure) {
                context.checkActive();
                return delegate.recoverFinalAnswer(failure);
            }

            @Override
            public boolean continueWith(String content, List<Models.ToolCall> calls) {
                context.checkActive();
                boolean more = delegate.continueWith(content, calls);
                context.checkActive();
                return more;
            }

            @Override
            public List<Models.Message> resultContext() {
                context.checkActive();
                return delegate.resultContext();
            }

            @Override
            public FinalTextMode finalTextMode() {
                return delegate.finalTextMode();
            }
        };
    }
}
