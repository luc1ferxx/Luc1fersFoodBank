/// <reference types="vitest/config" />
import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";
import { API_PROXY_PATTERN } from "./src/api/proxyPaths.ts";

// Backend that `npm start` and `npm run preview` forward API calls to.
const backendTarget = process.env.DEV_PROXY_TARGET || "http://localhost:8080";

export default defineConfig({
  plugins: [react()],
  build: {
    // Gradle (buildFrontend/syncFrontendBuild) reads frontend/build and embeds it in the jar.
    outDir: "build",
    emptyOutDir: true,
    // The backend only permits anonymous GETs for /static/** among hashed assets.
    assetsDir: "static",
    rolldownOptions: {
      output: {
        // React and the other packages in a chunk of their own, whose hashed name changes only when they do: browsers
        // keep /static/ files for a year, so a release that changes only the app's code does not send React again.
        codeSplitting: { groups: [{ name: "vendor", test: /node_modules/ }] },
      },
    },
  },
  server: {
    port: 3000,
    strictPort: true,
    proxy: {
      [API_PROXY_PATTERN]: {
        target: backendTarget,
        changeOrigin: true,
      },
    },
  },
  test: {
    environment: "jsdom",
    setupFiles: ["./src/setupTests.ts"],
    css: false,
    restoreMocks: true,
    unstubGlobals: true,
    // Behind UTC, so a backend timestamp (UTC without an offset) read as local time is
    // hours off and fails the tests; src/lib/format.test.ts checks the zone took effect.
    env: { TZ: "America/New_York" },
  },
});
