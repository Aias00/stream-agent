import states from "./contracts/task-lifecycle.json";
export type Lifecycle={state:string;terminal:boolean;waiting_reason?:string};
export function taskLifecycle(phase:string):Lifecycle {
 return (states as Record<string,Lifecycle>)[phase]??{state:"UNKNOWN",terminal:false};
}
