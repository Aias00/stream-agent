import {ChatButton} from "./ui";
import type {ReactNode} from "react";
import {ThreadPrimitive} from "@assistant-ui/react";
import {ArrowDown} from "lucide-react";
import "./conversation-page.css";

/** Page composition adapted from the MIT assistant-ui examples; content participates in
 * the shared workspace while keeping the native conversation runtime. Platform adapters own all data and actions.
 * Upstream license and source snapshots remain in vendor/assistant-ui-chatgpt. */
export function ConversationPage({navigation,header,empty,hasMessages,children,composer,notifications,historyLoader,details,content,blocked=false,sidebarCollapsed=false}:{
 content?:ReactNode;navigation:ReactNode;header:ReactNode;empty:ReactNode;hasMessages:boolean;
 children:ReactNode;composer:ReactNode;notifications:ReactNode;historyLoader?:ReactNode;details?:ReactNode;blocked?:boolean;sidebarCollapsed?:boolean;
}){
 return <div className="conversation-page" data-sidebar-collapsed={sidebarCollapsed} data-details={Boolean(details)} data-empty={!hasMessages}>
  {navigation}
  <main className="conversation-main main-workspace" inert={blocked}>
   {header}
   {content}
   <div hidden={Boolean(content)} style={{display:content?"none":"contents"}}>
   <ThreadPrimitive.Root className="conversation-thread">
    <div className="conversation-scroll">
     <ThreadPrimitive.Viewport id="log" className="conversation-viewport" autoScroll={hasMessages} aria-label="对话消息" aria-live="polite">
      <div className="conversation-transcript">
       {historyLoader}
       {!hasMessages&&empty}
       <div className="messages">{children}</div>
       {notifications}
      </div>
     </ThreadPrimitive.Viewport>
     {hasMessages&&<div className="conversation-scroll-anchor"><ThreadPrimitive.ScrollToBottom asChild behavior="instant"><ChatButton type="button" intent="secondary" className="conversation-scroll-latest" aria-label="回到最新消息" onMouseDown={e=>e.preventDefault()}><ArrowDown size={16}/></ChatButton></ThreadPrimitive.ScrollToBottom></div>}
    </div>
    <div className={`composer-area conversation-composer${hasMessages?" has-messages":""}`}>{composer}</div>
   </ThreadPrimitive.Root></div>
  </main>
  {details}
 </div>;
}
export function ConversationWelcome(){return <div className="conversation-welcome"><h1>有什么可以帮你？</h1></div>;}
