import {WorkspaceState} from './WorkspaceContent';
import {lazy,Suspense} from "react";
// Deployment's first business module. Domain behavior lives with its adapter, not the platform executor.
const Reviews=lazy(()=>import("../../examples/repo-triage/ui/ReviewWorkspace"));
export function BusinessWorkspaces(){return <Suspense fallback={<WorkspaceState role="status">正在连接业务工作空间…</WorkspaceState>}><Reviews/></Suspense>;}
