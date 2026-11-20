import { useEffect, useRef, useState } from "react";
import type { AdminApi } from "./admin-api";

type Page<T> = { items:T[]; nextCursor?:string|null };

/** Reload cancels every older page request, including responses from an earlier draft save. */
export function useCatalog<T>(api:AdminApi,path:string,key:(item:T)=>string) {
  const [data,setData]=useState<Page<T>|null>(null),[dataPath,setDataPath]=useState(path),[error,setError]=useState<unknown>(null),[busy,setBusy]=useState(true);
  const [version,setVersion]=useState(0);
  const current=useRef<AbortController|null>(null),pending=useRef(false),identify=useRef(key);
  const lastPath=useRef(path);
  identify.current=key;
  useEffect(()=>{
    const controller=new AbortController();current.current=controller;pending.current=true;
    const samePath=lastPath.current===path;lastPath.current=path;
    setBusy(true);setError(null);
    if(!samePath){setData(null);setDataPath(path);}
    api<Page<T>>(path,{signal:controller.signal})
      .then(page=>{if(!controller.signal.aborted)setData(page);})
      .catch(reason=>{if(!controller.signal.aborted)setError(reason);})
      .finally(()=>{if(!controller.signal.aborted){pending.current=false;setBusy(false);}});
    return ()=>controller.abort();
  },[api,path,version]);
  function reload(){current.current?.abort();pending.current=true;setBusy(true);setVersion(value=>value+1);}
  async function loadMore(){
    const controller=current.current;
    if(pending.current || !controller || controller.signal.aborted || !data?.nextCursor)return;
    pending.current=true;setBusy(true);setError(null);
    try {
      const page=await api<Page<T>>(`${path}?cursor=${encodeURIComponent(data.nextCursor)}&limit=100`,{signal:controller.signal});
      if(!controller.signal.aborted)setData(old=>({items:[...new Map([...(old?.items||[]),...page.items].map(item=>[identify.current(item),item])).values()],nextCursor:page.nextCursor}));
    }catch(reason){if(!controller.signal.aborted)setError(reason);}
    finally{if(!controller.signal.aborted){pending.current=false;setBusy(false);}}
  }
  return {data:dataPath===path?data:null,error,busy,reload,loadMore};
}
