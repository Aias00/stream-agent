import {AppProviders} from "../../src/AppProviders";
import React,{useMemo,useState} from "react";
import {AgentSettings} from "../../src/Admin";
import {createRoot} from "react-dom/client";
import {App} from "../../src/App";
import {CapabilityGapProcessing} from "../../src/CapabilityGapProcessing";
import {createAdminApi} from "../../src/admin-api";
import {createChatController} from "/chat-controller.js";
import "../../src/styles.css";

const sid="11111111-1111-4111-8111-111111111111";
const state={credentials:{session_id:sid,agent_id:"default",resume_token:"test-only",client_stream_id:"test"},next_seq:1,cursor:0,pending:[],runs:[],audio_pending:[],rejection:null};
let callbacks,client;
const createController=()=>{
 const controller=createChatController({createClient:handlers=>{
  callbacks=handlers;
  client={state,historyEnabled:true,channelMode:true,authRequired:true,ready:true,identityToken:"fixture-only",agents:[{id:"default",name:"默认助手"},{id:"reviewer",name:"审查助手"}],conversations:[],
   canResolveRejected:()=>false,canDiscardRejected:()=>false,async discardAudio(){},
   async start(){handlers.onConfig({mode:"fake",server_tts:false,account_channels:true,capability_gaps_enabled:true});handlers.onAccount({tenant:"tenant",user:"alice",accountKey:"tenant-alice",expiresAt:Date.now()+3600000});handlers.onState(state);handlers.onStatus("已连接");return new Promise(()=>{});},
   stop(){this.stopped=true;},validateCommand(type,fields){if(type==="text.submit"&&!fields.text.trim())throw new Error("请输入消息");},
   async loadAgents(){const r=await fetch("/mock/agents");this.agents=(await r.json()).items;handlers.onAgents();},
   async newConversation({agentId,automatic}){const r=await fetch("/mock/sessions",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({agentId,automatic})});if(!r.ok)throw new Error("创建失败，输入已保留");state.credentials={...state.credentials,...await r.json()};state.runs=[];handlers.onState(state);},
   async switchConversation(id){state.credentials={...state.credentials,session_id:id};handlers.onState(state);},
   async enqueue(type,fields){
    const command={type,...fields,command_id:crypto.randomUUID(),client_seq:state.next_seq++};
    state.pending.push(command);handlers.onState(state);
    const r=await fetch("/mock/commands",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(command)});
    // An unavailable transport leaves the durable command pending; acceptance is never guessed.
    if(!r.ok)return;
    state.pending=state.pending.filter(p=>p.command_id!==command.command_id);handlers.onState(state);
   },
  };return client;
 }});
 window.fixture={controller,client,state};return controller;
};
function AdminFixture(){
 const [draft,setDraft]=useState(),[configuring,setConfiguring]=useState(false);
 const api=useMemo(()=>createAdminApi("fixture-csrf"),[]);
 const overview={authenticationEnabled:true,provider:{mode:"fake",chatModel:"fixture-model",asrModel:"",ttsModel:"",ttsEnabled:false,apiKeyConfigured:false},deploymentTools:{enabled:true,allowWrites:false,allowed:["clock_now"]},counts:{tenants:1,users:1,sessions:1,activeRuns:0},permissions:[]};
 return configuring?<><button onClick={()=>setConfiguring(false)}>返回能力需求</button><AgentSettings api={api} overview={overview} gap={draft} onGapConfigured={agent=>{setDraft(old=>({...old,agentId:agent.id}));setConfiguring(false);}}/></>:
 <CapabilityGapProcessing api={api} id="aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa" initialDraft={draft} onChanged={()=>{}} onConfigure={next=>{window.configDraft=next;setDraft(next);if(new URLSearchParams(location.search).get("full"))setConfiguring(true);}}/>;
}
const params=new URLSearchParams(location.search);
createRoot(document.getElementById("root")!).render(<AppProviders>{params.get("screen")==="admin"?
 <AdminFixture/>:
 <App createController={createController}/>}</AppProviders>);
