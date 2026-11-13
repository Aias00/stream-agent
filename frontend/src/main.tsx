import "@douyinfe/semi-ui/react19-adapter";
import {UiButton} from "./ui";
import { Component, StrictMode, Suspense, lazy, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import { App } from "./App";
import {AppProviders} from "./AppProviders";

const MailSettings = lazy(()=>import("./MailSettings"));
const mailPage = /^\/settings\/mail\/?$/.test(location.pathname);
const Admin = lazy(() => import("./Admin"));
const adminPage = /^\/admin\/?$/.test(location.pathname);

class PageBoundary extends Component<
  { children: ReactNode },
  { failed: boolean }
> {
  state = { failed: false };
  static getDerivedStateFromError() {
    return { failed: true };
  }
  render() {
    if (this.state.failed)
      return (
        <main className="page-fallback">
          <h1>页面暂时无法显示</h1>
          <p>已保存的消息仍保留。刷新页面后重新加载工作空间。</p>
          <UiButton className="primary-button" onClick={() => location.reload()}>
            重新加载页面
          </UiButton>
        </main>
      );
    return this.props.children;
  }
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <AppProviders>
    <PageBoundary>
      <Suspense fallback={<main className="page-fallback">正在加载…</main>}>
        {mailPage ? <MailSettings /> : adminPage ? <Admin /> : <App />}
      </Suspense>
    </PageBoundary>
    </AppProviders>
  </StrictMode>,
);
window.addEventListener("pageshow", (event) => {
  if (event.persisted) location.reload();
});
