import './generated/arco-auth.css';
import {Children,Fragment,forwardRef,isValidElement,useId,useImperativeHandle,useRef,type ComponentPropsWithoutRef,type ReactNode,type ChangeEvent,type MouseEvent as ReactMouseEvent,type ComponentProps} from 'react';
import {Button} from '@arco-design/web-react';
/** Semantic adapters preserve native handlers. Appearance is always explicit at call sites. */
export type ButtonIntent='primary'|'secondary'|'ghost'|'danger';
type ButtonProps=ComponentPropsWithoutRef<'button'>&{intent:ButtonIntent};
export const UiButton=forwardRef<HTMLButtonElement,ButtonProps>(function UiButton({className='',type='submit',color,intent,onClick,...props},ref){
 return <Button {...props} onClick={e=>onClick?.(e as unknown as ReactMouseEvent<HTMLButtonElement>)} ref={ref} htmlType={type} type={intent==='primary'?'primary':intent==='ghost'?'text':'default'} status={intent==='danger'?'danger':'default'} data-ui-intent={intent} className={`${className} ui-control`}/>;
});
export const ChatButton=forwardRef<HTMLButtonElement,ButtonProps>(function ChatButton({intent,...props},ref){return <UiButton {...props} intent={intent} ref={ref}/>;});
export const UiLink=forwardRef<HTMLAnchorElement,ComponentPropsWithoutRef<'a'>&{intent:ButtonIntent}>(function UiLink({className='',intent,onClick,...props},ref){return <Button {...props} onClick={e=>onClick?.(e as unknown as ReactMouseEvent<HTMLAnchorElement>)} ref={ref} type={intent==='primary'?'primary':intent==='ghost'?'text':'default'} status={intent==='danger'?'danger':'default'} data-ui-intent={intent} className={`${className} ui-control`}/>;});
