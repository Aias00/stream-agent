# 前端体系与本机部署拓扑

更新：2026-11-19。当前前端是独立 `frontend/` 工程，React19、Arco Design2.66.18、react-arco-pro主题；assistant-ui承担对话组件职责。Semi迁移分支属于历史，不是当前UI路线。`package-lock.json`约束依赖；不能据node_modules传递依赖推断另有产品组件体系。

现有Nginx在18080独立提供静态资源，并将既有API请求交给loopback Gateway18090。Runtime是私有网络的runtime-worker，不直接作为公开浏览器入口。既有域名由原Cloudflare连接提供访问，Tailscale HTTP来源通过原安全来源策略控制。本次没有修改Nginx、Cloudflare、DNS或登录配置。

```mermaid
flowchart LR
    B[浏览器] --> N[Nginx 18080: 独立前端]
    N --> G[Gateway 127.0.0.1:18090]
    G --> R[私有 Runtime worker]
    R --> P[Pi ACP 单活池槽 / 逐Run session]
    G --> DB[(SQL权威账本)]
    R --> DB
```

旧Python web/executor、WeChat和两层旧代理保持停用；不能为了源码基线重新启动。后端JAR仍含历史静态资源，这是被精确重建和分类的兼容包内容，不代表当前浏览器改由后端渲染页面。

页面级样式负责布局和assistant-ui组合；按钮、表单、列表、抽屉等基础交互优先复用Arco。移除重复CSS前需检查调用、优先级、键盘及窄屏行为；不能只按类名相似删除。历史嵌入资源源码位于build/legacy-frontends，仅用于重建既有角色产物，不是新的活跃UI入口。

源码验证使用isolated/offline浏览器夹具，不触发PR/model/外部发布。源码维护提交不是上线回执，已部署基线tag与后续重构提交必须区分。
