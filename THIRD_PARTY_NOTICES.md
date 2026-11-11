# Third-party notices

The web UI uses [assistant-ui](https://github.com/assistant-ui/assistant-ui), including
`@assistant-ui/react` and `@assistant-ui/react-markdown`. Its external-store runtime
connects our existing durable client to the React message components. The frontend
is maintained in this repository and does not use Assistant Cloud as a service.

assistant-ui is distributed under the following MIT license:

```text
MIT License

Copyright (c) 2026 AgentbaseAI Inc.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

The build also collects the license files of installed runtime dependencies,
including React and Lucide, into `target/frontend-dist/third-party-notices.txt`.
That file is included in the application JAR and available from the page footer at
`/third-party-notices.txt`. Exact dependency versions are recorded in
`package-lock.json`.

The model protocol adapters use [connect](https://github.com/agentic-ai-java/connect),
`io.github.agentic-ai-java:connect:0.1.0`, under the MIT license. Its copyright
notice and license are included in the application JAR at
`META-INF/licenses/connect-LICENSE.txt`. The library uses Gson 2.13.2
(Apache License 2.0), resolved separately through Maven.

## OpenSuperAgent task interaction

`frontend/src/TaskInteractionPanel.tsx` adapts the task detail composer from
[thefullgc/opensuperagent@9041cc3](https://github.com/thefullgc/opensuperagent/blob/9041cc33fab529ec16a6970ee4c4b4f7fceafb43/web/src/components/Details.tsx).
Copyright 2026 OpenSuperAgent contributors. Distributed under Apache-2.0.
The original license and modification notice are retained in
`frontend/vendor/opensuperagent/`; the generated web notices include both.

## OpenSuperAgent role taxonomy reference

The ten generic role presets are inspired by the role taxonomy in
[OpenSuperAgent seed definitions, commit 9041cc3](https://github.com/thefullgc/opensuperagent/tree/9041cc33fab529ec16a6970ee4c4b4f7fceafb43/seed/definitions).
Stream Agent provides its own instructions and maps tools, model selection and
permissions onto its existing APIs. Upstream shell permission flags and skill
registrations are not imported or represented as installed capabilities.


### Radix Themes

Radix Themes (https://github.com/radix-ui/themes), maintained by WorkOS, is used for shared React controls and theme tokens under the MIT license. The exact installed version and dependency license texts are included in the generated frontend third-party notices.


### assistant-ui ChatGPT page template

The conversation page adapts the upstream ChatGPT and CloneThreadShell examples at commit `b98301dff6542283c4ce616e25ea17b43021e8e4`. Source snapshots, license and adaptation notes are retained in `frontend/vendor/assistant-ui-chatgpt`. The platform supplies its own durable transport, history ownership and authorized business actions. The page does not use OpenAI branding.

Routing flow interaction references [yetone/magpie](https://github.com/yetone/magpie) (MIT): active request paths use flowing dashed connectors and terminal paths remain static. Stream Agent implements its own React presentation and durable execution evidence; no Magpie routing engine is bundled.
