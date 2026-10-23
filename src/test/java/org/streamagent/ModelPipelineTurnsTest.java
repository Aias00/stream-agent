package org.streamagent;

import org.streamagent.worker.model.ModelPipeline;
import org.streamagent.domain.model.Models;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ModelPipelineTurnsTest {
    private Models model(boolean audio) {
        return new Models() {
            public Flux<String> chat(List<Message> messages){return Flux.empty();}
            public Mono<String> transcribe(byte[] pcm){return Mono.empty();}
            public Flux<byte[]> synthesize(String text){return audio?Flux.just(new byte[4800]):Flux.empty();}
            public String mode(){return "test";}
        };
    }
    @Test void audioSequenceAndPlaybackTimeContinueAcrossToolTurns() {
        var pipeline=new ModelPipeline(model(true));
        var first=pipeline.output(Flux.just("Checking."),(step,state)->{}).collectList().block();
        var second=pipeline.output(Flux.just("Answer."),(step,state)->{}).collectList().block();
        var a=first.stream().filter(e->!e.getAudio().isEmpty()).findFirst().orElseThrow();
        var b=second.stream().filter(e->!e.getAudio().isEmpty()).findFirst().orElseThrow();
        assertEquals(0,a.getSegmentSeq());assertEquals(1,b.getSegmentSeq());
        assertEquals(0,a.getPtsMs());assertEquals(100,b.getPtsMs());
    }
    @Test void answerLimitAppliesToTheWholeRunAcrossToolTurns() {
        var pipeline=new ModelPipeline(model(false));
        pipeline.output(Flux.just("x".repeat(8000)),(step,state)->{}).blockLast();
        assertThrows(IllegalStateException.class,()->pipeline.output(Flux.just("x".repeat(8001)),(step,state)->{}).blockLast());
    }
}
