package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.streamagent.domain.model.*;
import reactor.core.publisher.*;
import java.util.List;

/** Select on the owning worker before reactive execution; no thread-local lookup in callbacks. */
public final class RoutingModels implements Models {
    private final Models fallback;private final ModelSettings settings;private final ObjectMapper json;private final ModelObservations observations;private final ModelCapacity capacity;
    public RoutingModels(Models fallback,ModelSettings settings,ObjectMapper json,ModelObservations observations){this(fallback,settings,json,observations,null);}
    public RoutingModels(Models fallback,ModelSettings settings,ObjectMapper json,ModelObservations observations,ModelCapacity capacity){this.fallback=fallback;this.settings=settings;this.json=json;this.observations=observations;this.capacity=capacity;}
    @Override public boolean replaySafeBeforeModelAdmission(){
        var execution=ExecutionSelection.current();
        return execution!=null && execution.model()!=null || fallback.replaySafeBeforeModelAdmission();
    }
    private Models selected(){var execution=ExecutionSelection.current();return execution==null || execution.model()==null?fallback:new CompatibleModels(settings.forBinding(execution.model()),json,observations,capacity);}
    public Flux<String> chat(List<Message> messages){return selected().chat(messages);}
    public Flux<ChatChunk> chat(List<Message> messages,List<ToolSpec> tools){return selected().chat(messages,tools);}
    public Mono<String> transcribe(byte[] pcm){return fallback.transcribe(pcm);}
    public Flux<byte[]> synthesize(String text){return fallback.synthesize(text);}
    public String mode(){var execution=ExecutionSelection.current();return execution==null || execution.model()==null?fallback.mode():"compatible";}
}
