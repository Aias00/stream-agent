import {WorkspaceState} from './WorkspaceContent';
import {lazy,Suspense} from 'react';
import type {AdminApi} from './admin-api';
const Reviews=lazy(()=>import('./JavaReviewWorkspace'));
export function BusinessWorkspaces({api}:{api:AdminApi}){return <Suspense fallback={<WorkspaceState role="status" kind="loading">正在连接业务工作空间…</WorkspaceState>}><Reviews api={api}/></Suspense>;}
