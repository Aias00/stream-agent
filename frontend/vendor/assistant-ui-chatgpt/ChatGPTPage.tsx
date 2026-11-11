import type {ReactNode} from "react";
import {ThreadPrimitive} from "@assistant-ui/react";
import {ArrowDown} from "lucide-react";
import "./chatgpt-page.css";

/** Adapted from assistant-ui's ChatGPT and CloneThreadShell examples.
 * The platform supplies durable history, input and authorized action slots;
 * this template only owns page layout, viewport and composer placement.
 * See NOTICE for the pinned upstream source and adaptation boundaries.
 */
export function ChatGPTPage({navigation,header,empty,hasMessages,children,composer,notifications,historyLoader,details,blocked=false}:{
 navigation:ReactNode;header:ReactNode;empty:ReactNode;hasMessages:boolean;
 children:ReactNode;composer:ReactNode;notifications:ReactNode;historyLoader?:ReactNode;details?:ReactNode;blocked?:boolean;
}){
 return <div className="aui-chatgpt-page" data-details={Boolean(details)} data-empty={!hasMessages}>
  {navigation}
  <main className="aui-chatgpt-main main-workspace" inert={blocked}>
   {header}
   <ThreadPrimitive.Root className="aui-chatgpt-thread">
    <div className="aui-chatgpt-scroll">
     <ThreadPrimitive.Viewport id="log" className="aui-chatgpt-viewport" autoScroll={hasMessages} aria-label="对话消息" aria-live="polite">
      <div className="aui-chatgpt-transcript">
       {historyLoader}
       {!hasMessages&&empty}
       <div className="messages">{children}</div>
       {notifications}
      </div>
     </ThreadPrimitive.Viewport>
     {hasMessages&&<div className="aui-chatgpt-scroll-anchor"><ThreadPrimitive.ScrollToBottom className="aui-chatgpt-scroll-latest" aria-label="回到最新消息" behavior="instant" onMouseDown={e=>e.preventDefault()}><ArrowDown size={16}/></ThreadPrimitive.ScrollToBottom></div>}
    </div>
    <div className={`composer-area aui-chatgpt-composer${hasMessages?" has-messages":""}`}>{composer}</div>
   </ThreadPrimitive.Root>
  </main>
  {details}
 </div>;
}
export function ChatGPTWelcome(){return <div className="aui-chatgpt-welcome"><h1>有什么可以帮你？</h1></div>;}
