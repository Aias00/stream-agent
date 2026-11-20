import "@douyinfe/semi-ui/react19-adapter";
import {createContext, useContext, useLayoutEffect, useState, type ReactNode} from "react";
import {Theme} from "@radix-ui/themes";
import {LocaleProvider} from "@douyinfe/semi-ui";
import zh_CN from "@douyinfe/semi-ui/lib/es/locale/source/zh_CN";
import "@radix-ui/themes/styles.css";
import "./styles.css";
import "./product-theme.css";
import "./workspace-content.css";
import "./workspace-auth.css";

type Appearance = "light" | "dark";
const AppearanceContext = createContext({appearance: "light" as Appearance, setAppearance: (_value: Appearance) => {}});
export const useAppearance = () => useContext(AppearanceContext);

/** Keep body portals, the legacy shell and Semi on the same appearance. */
export function AppProviders({children, initialAppearance = "light"}: {children: ReactNode; initialAppearance?: Appearance}) {
  const [appearance, setAppearance] = useState<Appearance>(initialAppearance);
  useLayoutEffect(() => {
    document.body.classList.add("radix-themes");
    document.body.classList.toggle("dark", appearance === "dark");
    document.body.classList.toggle("light", appearance === "light");
    Object.assign(document.body.dataset, {accentColor:"gray", grayColor:"slate", radius:"medium", scaling:"100%", panelBackground:"solid"});
    if (appearance === "dark") document.body.setAttribute("theme-mode", "dark");
    else document.body.removeAttribute("theme-mode");
  }, [appearance]);
  return <AppearanceContext.Provider value={{appearance, setAppearance}}>
    <LocaleProvider locale={zh_CN}>
      <Theme appearance={appearance} accentColor="gray" grayColor="slate" radius="medium" panelBackground="solid">{children}</Theme>
    </LocaleProvider>
  </AppearanceContext.Provider>;
}
