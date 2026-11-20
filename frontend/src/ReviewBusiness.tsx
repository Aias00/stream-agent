import {useMemo} from 'react';
import {createAdminApi} from './admin-api';
import {useBrowserSession,refreshBrowserSession} from './browser-session';
import JavaReviewWorkspace from './JavaReviewWorkspace';
export default function ReviewBusiness(){
 const {session}=useBrowserSession();
 const api=useMemo(()=>createAdminApi(session?.csrfToken,()=>void refreshBrowserSession(),'/api/business'),[session?.csrfToken]);
 return <JavaReviewWorkspace key={session?.accountKey} api={api}/>;
}
