package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;

/** Worker recovery continues even when the advisory timing wheel is disabled. */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ApplicationScheduleMaintenance implements AutoCloseable {
    private final java.util.concurrent.atomic.AtomicBoolean dispatching=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.ExecutorService dispatch=java.util.concurrent.Executors.newSingleThreadExecutor(Thread.ofVirtual().name("native-schedule-dispatch-",0).factory());
    private final ApplicationSchedules schedules;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<ApplicationScheduleExecutor> executors;

    public ApplicationScheduleMaintenance(ApplicationSchedules schedules) {
        this.schedules = schedules;
    }

    @Scheduled(fixedDelayString = "${agent.schedules.sweep-ms:5000}")
    public void sweep() {
        schedules.sweepExpired(256);
        if(executors!=null && dispatching.compareAndSet(false,true)) {
            try {dispatch.execute(()->{try{executors.orderedStream().forEach(ApplicationScheduleExecutor::executeReady);}finally{dispatching.set(false);}});}
            catch(java.util.concurrent.RejectedExecutionException stopping){dispatching.set(false);}
        }
    }
    @jakarta.annotation.PreDestroy @Override public void close(){dispatch.shutdownNow();}
}
