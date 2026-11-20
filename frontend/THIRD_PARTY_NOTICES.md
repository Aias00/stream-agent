# Stream Agent frontend third-party notices

The Arco Pro Layout/Header/Sider/Menu spacing in `src/WorkspaceShell.tsx` and its CSS is adapted from Aias00/nacos release 3.3.0-arco.1, commit 38950fa048e405962530400d9c0a8270cbd140d4, `console-ui-arco` (Copyright 1999–2026 Alibaba Group Holding Ltd., Apache License 2.0). Its Apache license and notice are retained in `vendor/nacos-arco-reference/`. No Nacos product identity or API implementation is copied.

The underlying Arco Design Pro layout is MIT, Copyright (c) 2021 Bytedance, Inc. and its affiliates. The full MIT text is retained in `vendor/nacos-arco-reference/THIRD_PARTY_NOTICES.md`.

Arco 2.66.18 and @arco-themes/react-arco-pro 0.0.7 retain their MIT licenses. Generated CSS files partition the original CSS selectors without changing declarations; exact package-file SHA-256 values are in `src/generated/arco-style-provenance.json`.

assistant-ui retains chat runtime/Markdown semantics, with its MIT notices in `vendor/assistant-ui-chatgpt/`. OpenSuperAgent role catalog adaptations retain `vendor/opensuperagent/` notices. Historical Multica source snapshots are retained for provenance; production tables use Arco and do not render its logo.

`npm run build` includes the installed production dependency license inventory in `dist/third-party-notices.txt`.
