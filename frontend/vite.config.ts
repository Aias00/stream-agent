import { fileURLToPath, URL } from "node:url";
import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";

const server = process.env.AGENT_WEB_BACKEND || "http://127.0.0.1:8080";
export default defineConfig(({ command }) => ({
  root: fileURLToPath(new URL(".", import.meta.url)),
  plugins: [react()],
  // Build keeps this as a Java-served external module. Dev import analysis
  // needs a real source path before browser requests can reach the proxy.
  resolve:
    command === "serve"
      ? {
          alias: {
            "/chat-controller.js": fileURLToPath(
              new URL(
                "../src/main/resources/static/chat-controller.js",
                import.meta.url,
              ),
            ),
          },
        }
      : {},
  build: {
    outDir: "../target/frontend-dist",
    emptyOutDir: true,
    rolldownOptions: { external: ["/chat-controller.js"] },
  },
  server: {
    host: "127.0.0.1",
    proxy: Object.fromEntries(
      [
        "/api",
        "/ws",
        "/chat-controller.js",
        "/durable-client.js",
        "/client-ownership.js",
        "/account-storage.js",
        "/pcm-worklet.js",
      ].map((path) => [path, { target: server, ws: path === "/ws" }]),
    ),
  },
}));
