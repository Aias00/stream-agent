import {createContext,useContext,useState,type Dispatch,type SetStateAction,type ReactNode} from "react";
const TenantContext=createContext<[string,Dispatch<SetStateAction<string>>]|null>(null);
/** In-memory only: selection is shared across settings, cleared when the admin session unmounts. */
export function AdminTenantScope({children}:{children:ReactNode}){
 const selection=useState("");return <TenantContext.Provider value={selection}>{children}</TenantContext.Provider>;
}
export function useAdminTenant(){const value=useContext(TenantContext);if(!value)throw Error("Admin tenant scope missing");return value;}
