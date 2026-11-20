import { fileURLToPath, URL } from "node:url";
import {readFileSync} from "node:fs";
import { defineConfig } from "vite";
import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";

const server = process.env.AGENT_WEB_BACKEND || "http://127.0.0.1:8080";
export default defineConfig(() => ({
  root: fileURLToPath(new URL(".", import.meta.url)),
  plugins: [react(), tailwindcss(), {
    name: "workspace-public-compatibility-assets",
    generateBundle() {
      for (const name of ["invite.html", "invite.css", "invite.js"]) {
        this.emitFile({type:"asset",fileName:name,source:readFileSync(fileURLToPath(new URL("../src/main/resources/static/"+name,import.meta.url)))});
      }
    },
  }],
  cacheDir: "../target/vite-cache",
  // Bundle the controller and durable transport together under Vite's content hash.
  resolve: { alias: { "/chat-controller.js": fileURLToPath(new URL("../src/main/resources/static/chat-controller.js", import.meta.url)) } },
  build: {
    outDir: "../target/frontend-dist",
    emptyOutDir: true,
  },
  server: {
    host: "127.0.0.1",
    proxy: Object.fromEntries(
      [
        "/api",
        "/ws",
        "/chat-controller.js",
        "/durable-client.js",
        "/channel-transport.js",
        "/client-ownership.js",
        "/account-storage.js",
        "/pcm-worklet.js",
      ].map((path) => [path, { target: server, ws: path === "/ws" }]),
    ),
  },
}));
