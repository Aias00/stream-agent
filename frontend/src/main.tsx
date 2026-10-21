import { Component, StrictMode, Suspense, lazy, type ReactNode } from "react";
import { createRoot } from "react-dom/client";
import { App } from "./App";
import "./styles.css";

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
          <button className="primary-button" onClick={() => location.reload()}>
            重新加载页面
          </button>
        </main>
      );
    return this.props.children;
  }
}

createRoot(document.getElementById("root")!).render(
  <StrictMode>
    <PageBoundary>
      <Suspense fallback={<main className="page-fallback">正在加载…</main>}>
        {adminPage ? <Admin /> : <App />}
      </Suspense>
    </PageBoundary>
  </StrictMode>,
);
window.addEventListener("pageshow", (event) => {
  if (event.persisted) location.reload();
});
