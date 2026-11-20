import {forwardRef,type ComponentPropsWithoutRef} from 'react';
import {Form} from '@arco-design/web-react';
const classes=(base:string,extra?:string)=>`${base}${extra?' '+extra:''}`;
export const WorkspaceForm=forwardRef<HTMLFormElement,ComponentPropsWithoutRef<'form'>>(function WorkspaceForm({className,onSubmit,onChange,...props},ref){
 return <Form {...props} layout="vertical" onSubmit={undefined} onSubmitCapture={onSubmit} onChangeCapture={onChange} wrapperProps={{ref}} className={classes('workspace-form',className)}/>;
});
export const WorkspaceFieldGroup=forwardRef<HTMLFieldSetElement,ComponentPropsWithoutRef<'fieldset'>>(function WorkspaceFieldGroup({className,...props},ref){
 return <fieldset {...props} ref={ref} className={classes('workspace-field-group',className)}/>;
});

