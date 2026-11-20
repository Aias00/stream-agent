import type {ReactNode} from 'react';
/** One heading/action hierarchy across pages, editors and dialogs. */
export function WorkspacePageHeader({title,description,actions,compact=false,level=2}:{title:ReactNode;description?:ReactNode;actions?:ReactNode;compact?:boolean;level?:1|2|3}) {
 const Heading=level===1?'h1':level===3?'h3':'h2';
 return <header className={`workspace-page-heading${compact?' workspace-heading-compact':''}`}><div className="workspace-page-heading-copy"><Heading>{title}</Heading>{description&&<p>{description}</p>}</div>{actions&&<div className="workspace-page-heading-actions">{actions}</div>}</header>;
}
