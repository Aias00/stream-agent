import {forwardRef,type ComponentPropsWithoutRef} from "react";
import {Button,TextField,TextArea} from "@radix-ui/themes";
/** Keep native form semantics and existing action handlers; delegate visuals to Radix. */
export type ButtonIntent="primary"|"secondary"|"ghost"|"danger";
type ButtonProps=ComponentPropsWithoutRef<"button">&{intent?:ButtonIntent};
export const UiButton=forwardRef<HTMLButtonElement,ButtonProps>(function UiButton({className="",type="submit",color,intent,...props},ref){
 // Compatibility for existing admin forms; new call sites declare their intent.
 const appearance=intent??(/danger/.test(className)?"danger":/primary|send-button/.test(className)?"primary":/text-action|icon-button|admin-nav|wb-mode|conversation-rename/.test(className)?"ghost":"secondary");
 return <Button {...props} ref={ref} type={type} size="2" variant={appearance==="primary"||appearance==="danger"?"solid":appearance==="ghost"?"ghost":"surface"} highContrast={appearance==="primary"} color={appearance==="danger"?"red":"gray"} data-ui-intent={appearance} className={`${className} ui-control`}/>;
});
/** Chat actions default to the quiet appearance, independently of layout classes. */
export const ChatButton=forwardRef<HTMLButtonElement,ButtonProps>(function ChatButton({intent="ghost",...props},ref){return <UiButton {...props} intent={intent} ref={ref}/>;});
/** Links used as actions share the ghost button, while inline prose links stay native. */
export const UiLink=forwardRef<HTMLAnchorElement,ComponentPropsWithoutRef<"a">&{intent?:ButtonIntent}>(function UiLink({className="",intent="ghost",...props},ref){return <Button asChild size="2" variant={intent==="primary"||intent==="danger"?"solid":intent==="secondary"?"surface":"ghost"} highContrast={intent==="primary"} color={intent==="danger"?"red":"gray"} data-ui-intent={intent} className={`${className} ui-control`}><a {...props} ref={ref}/></Button>;});
export const UiInput=forwardRef<HTMLInputElement,ComponentPropsWithoutRef<"input">>(function UiInput({size,color,type="text",value,defaultValue,...props},ref){
 if(["checkbox","radio","file","range","color","submit","button","reset","image","hidden"].includes(type))return <input {...props} ref={ref} type={type} value={value} defaultValue={defaultValue}/>;
 return <TextField.Root {...props} ref={ref} size="2" type={type as TextField.RootProps["type"]} value={value as string|number|undefined} defaultValue={defaultValue as string|number|undefined}/>;
});
export const UiTextarea=forwardRef<HTMLTextAreaElement,ComponentPropsWithoutRef<"textarea">>(function UiTextarea({color,value,defaultValue,...props},ref){return <TextArea {...props} value={value as string|undefined} defaultValue={defaultValue as string|undefined} ref={ref} size="2"/>;});
