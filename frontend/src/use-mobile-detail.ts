import {useEffect,useRef} from "react";

/** Reveal only deliberate selections; polling and refreshed details keep their position. */
export function useMobileDetail(){
 const detailRef=useRef<HTMLElement>(null),listRef=useRef<HTMLDivElement>(null);
 const origin=useRef<{id:string;scroll:number}|null>(null),frame=useRef(0),pending=useRef(false);
 useEffect(()=>()=>cancelAnimationFrame(frame.current),[]);
 function reveal(id:string){
  if(!matchMedia("(max-width:1000px)").matches)return;
  origin.current={id,scroll:window.scrollY};pending.current=true;
  cancelAnimationFrame(frame.current);
  frame.current=requestAnimationFrame(()=>{detailRef.current?.focus({preventScroll:true});detailRef.current?.scrollIntoView({block:"start",behavior:"instant"});});
 }
 function revealReady(){
  if(!pending.current)return;pending.current=false;cancelAnimationFrame(frame.current);
  frame.current=requestAnimationFrame(()=>{detailRef.current?.focus({preventScroll:true});detailRef.current?.scrollIntoView({block:"start",behavior:"instant"});});
 }
 function restore(){
  pending.current=false;cancelAnimationFrame(frame.current);const saved=origin.current;if(!saved)return;
  frame.current=requestAnimationFrame(()=>{listRef.current?.querySelector<HTMLButtonElement>(`[data-work-id="${CSS.escape(saved.id)}"]`)?.focus({preventScroll:true});window.scrollTo({top:saved.scroll,behavior:"instant"});});
 }
 return {detailRef,listRef,reveal,revealReady,restore};
}
