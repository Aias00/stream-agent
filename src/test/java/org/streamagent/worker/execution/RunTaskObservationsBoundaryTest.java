package org.streamagent.worker.execution;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.observability.TaskTelemetry;
class RunTaskObservationsBoundaryTest {
 private final DurableStore.Run run=new DurableStore.Run("r","s","c","RUNNING","",null,"",7,"o",123,1,1);
 private final TaskTelemetry.Link link=new TaskTelemetry.Link("",Map.of(),1,1);
 @Test void observationFailureCannotPreventOrReplacePersistence() {
  var telemetry=mock(TaskTelemetry.class);when(telemetry.start(anyString(),any())).thenThrow(new IllegalStateException("observer unavailable"));
  int[] calls={0};var result=RunTaskObservations.persist(telemetry,run,link,"agent.task.complete",()->calls[0]++);
  assertEquals(1,calls[0]);assertNull(result.state());assertFalse(result.rejected());
  var original=new IllegalArgumentException("persistence failure");assertSame(original,assertThrows(IllegalArgumentException.class,()->RunTaskObservations.persist(telemetry,run,link,"agent.task.complete",()->{throw original;})));
 }
 @Test void staleEpochAndInvalidResultRemainDistinctFromSuccessfulCommit() {
  var telemetry=mock(TaskTelemetry.class);when(telemetry.completionState("r",7)).thenReturn(new TaskTelemetry.CompletionState("COMPLETED","",false));
  assertTrue(RunTaskObservations.persist(telemetry,run,link,"agent.task.complete",()->{}).rejected());
  when(telemetry.completionState("r",7)).thenReturn(new TaskTelemetry.CompletionState("COMPLETED","INVALID",true));
  var result=RunTaskObservations.persist(telemetry,run,link,"agent.task.complete",()->{});assertFalse(result.rejected());assertEquals("INVALID",result.state().resultValidation());
 }
}
