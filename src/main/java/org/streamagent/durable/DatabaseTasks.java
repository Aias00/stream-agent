package org.streamagent.durable;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import java.util.concurrent.*;

/** HTTP cancellation must not interrupt shared file-database I/O. Admission remains bounded. */
@Component
public class DatabaseTasks {
    private final ExecutorService threads=Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore admission=new Semaphore(64);
    public <T> Mono<T> call(Callable<T> work) {
        return Mono.defer(()-> {
            if(!admission.tryAcquire())return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"database request limit"));
            var result=new CompletableFuture<T>();
            try {threads.execute(()-> {try{result.complete(work.call());}catch(Exception ex){result.completeExceptionally(ex);}finally{admission.release();}});}
            catch(RejectedExecutionException ex){admission.release();return Mono.error(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));}
            return Mono.fromFuture(result,true);
        });
    }
    @PreDestroy public void close(){threads.shutdown();}
}
