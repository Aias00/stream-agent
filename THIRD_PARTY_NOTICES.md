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
