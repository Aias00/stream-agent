import '@arco-design/web-react/es/_util/react-19-adapter';
import {createContext,useContext,useLayoutEffect,useState,type ReactNode} from 'react';
import {ConfigProvider} from '@arco-design/web-react';
import zhCN from '@arco-design/web-react/es/locale/zh-CN';
import './generated/arco-auth.css';
import './styles.css';
import './product-theme.css';
import './workspace-content.css';
import './workspace-auth.css';
type Appearance='light'|'dark';
const AppearanceContext=createContext({appearance:'light' as Appearance,setAppearance:(_value:Appearance)=>{}});
export const useAppearance=()=>useContext(AppearanceContext);
export function AppProviders({children,initialAppearance}:{children:ReactNode;initialAppearance?:Appearance}){
 const [appearance,setAppearance]=useState<Appearance>(()=>{if(initialAppearance)return initialAppearance;try{return localStorage.getItem('stream-agent.theme')==='dark'?'dark':'light';}catch{return 'light';}});
 useLayoutEffect(()=>{document.body.setAttribute('arco-theme',appearance);document.documentElement.style.colorScheme=appearance;try{localStorage.setItem('stream-agent.theme',appearance);}catch{}},[appearance]);
 return <AppearanceContext.Provider value={{appearance,setAppearance}}><ConfigProvider locale={zhCN}>{children}</ConfigProvider></AppearanceContext.Provider>;
}
