package org.streamagent.worker.execution;

import org.junit.jupiter.api.Test;
import org.streamagent.proto.ServerEvent;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class OutputBatchingTest {
    static ServerEvent text(String text){return ServerEvent.newBuilder().setType("text.delta").setText(text).build();}
    @Test void mergesBurstButNeverCrossesAudioOrCompletion() {
        var audio=ServerEvent.newBuilder().setType("audio.chunk").build();
        var done=ServerEvent.newBuilder().setType("generation.completed").build();
        assertEquals(List.of(text("ab"),audio,text("cd"),done),OutputBatching.merge(List.of(text("a"),text("b"),audio,text("c"),text("d"),done)));
        assertEquals(List.of(text("a".repeat(3000)),text("b".repeat(3000))),OutputBatching.merge(List.of(text("a".repeat(3000)),text("b".repeat(3000)))));
    }
    @Test void flushesPartialBatchOnCompletionAndPreservesBoundariesUnderDemand() {
        var input=new AtomicInteger();
        var result=OutputBatching.apply(Flux.range(0,35).map(i->text("x")),m->input.incrementAndGet()).limitRate(1).collectList().block(Duration.ofSeconds(3));
        assertNotNull(result);assertEquals(35,input.get());assertEquals("x".repeat(35),result.stream().map(ServerEvent::getText).reduce("",String::concat));assertTrue(result.size()<35);
    }
    @Test void timerFlushesWithoutAnotherInputAndCancellationDiscardsPending() throws Exception {
        var result=new CopyOnWriteArrayList<ServerEvent>();var delivered=new CountDownLatch(1);
        var subscription=OutputBatching.apply(Flux.concat(Flux.just(text("one")),Flux.never()),m->{}).subscribe(e->{result.add(e);delivered.countDown();});
        assertTrue(delivered.await(2,TimeUnit.SECONDS));subscription.dispose();assertEquals(List.of(text("one")),result);
        var source=reactor.core.publisher.Sinks.many().unicast().<ServerEvent>onBackpressureBuffer();
        result.clear();var cancelled=OutputBatching.apply(source.asFlux(),m->{}).subscribe(result::add);
        source.tryEmitNext(text("not committed"));cancelled.dispose();Thread.sleep(75);assertTrue(result.isEmpty());
    }
}
