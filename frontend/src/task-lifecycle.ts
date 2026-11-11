import states from "../../src/main/resources/task-lifecycle.json";
export type Lifecycle={state:string;terminal:boolean;waiting_reason?:string};
export function taskLifecycle(phase:string):Lifecycle {
 return (states as Record<string,Lifecycle>)[phase]??{state:"UNKNOWN",terminal:false};
}
