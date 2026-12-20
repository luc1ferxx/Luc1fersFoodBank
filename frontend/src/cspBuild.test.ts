// @vitest-environment node
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { build } from "vite";
import { afterAll, describe, expect, it } from "vitest";
import {
  findInlineScripts,
  findUnhashedStaticFiles,
  verifyBuild,
} from "../scripts/verify-csp-build.js";

const frontendRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

describe("postbuild check", () => {
  it("flags an inline script that the backend CSP blocks", () => {
    const html =
      '<html><head><script type="module" src="/static/index.js"></script></head>' +
      '<body><div id="root"></div><script>!function(e){function r(r){}}([])</script></body></html>';

    expect(findInlineScripts(html)).toEqual(["!function(e){function r(r){}}([])"]);
  });

  it("accepts a build that only loads external scripts", () => {
    const html =
      '<html><head><script type="module" crossorigin src="/static/index-abc.js"></script></head>' +
      '<body><div id="root"></div><script src="/static/vendor.js"></script></body></html>';

    expect(findInlineScripts(html)).toEqual([]);
  });

  it("flags a file under static/ without a content hash, except the demo pictures and dotfiles", () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "foodbank-static-names-"));
    const buildDir = path.join(root, "build");
    const publicDir = path.join(root, "public");
    try {
      for (const dir of ["build/static/demo", "build/static/fonts", "public/static/demo"]) {
        fs.mkdirSync(path.join(root, dir), { recursive: true });
      }
      fs.writeFileSync(path.join(buildDir, "index.html"), '<div id="root"></div>');
      for (const file of [
        "index-4gz9LQFk.js",
        "index-BEVnaOdp.css",
        "LICENSE-CQPe7Jy2.",
        "logo.png",
        "fonts/logo.woff2",
        "icon-checkout.svg",
        ".DS_Store",
        "demo/burger.svg",
        "demo/.DS_Store",
      ]) {
        fs.writeFileSync(path.join(buildDir, "static", file), "");
      }
      // Vite copied these from public/: icon-checkout.svg only looks hashed.
      for (const file of ["icon-checkout.svg", ".DS_Store", "demo/burger.svg"]) {
        fs.writeFileSync(path.join(publicDir, "static", file), "");
      }

      expect(findUnhashedStaticFiles(buildDir, publicDir)).toEqual([
        "fonts/logo.woff2",
        "icon-checkout.svg",
        "logo.png",
      ]);
      expect(() => verifyBuild(buildDir, publicDir)).toThrow(/without a content hash/);
    } finally {
      fs.rmSync(root, { recursive: true, force: true });
    }
  });

  describe("the Vite production build", () => {
    const outDir = fs.mkdtempSync(path.join(os.tmpdir(), "foodbank-csp-build-"));

    afterAll(() => {
      fs.rmSync(outDir, { recursive: true, force: true });
    });

    it("emits index.html without inline scripts and only hashed assets under /static", async () => {
      await build({
        root: frontendRoot,
        configFile: path.join(frontendRoot, "vite.config.ts"),
        logLevel: "silent",
        build: { outDir, emptyOutDir: true },
      });

      expect(() => verifyBuild(outDir, path.join(frontendRoot, "public"))).not.toThrow();
      expect(fs.readdirSync(path.join(outDir, "static", "demo")).length).toBeGreaterThan(0);
      const html = fs.readFileSync(path.join(outDir, "index.html"), "utf8");
      expect(html).toMatch(
        /<script type="module" crossorigin src="\/static\/index-[\w-]+\.js"><\/script>/,
      );
      expect(html).toMatch(
        /<link rel="stylesheet" crossorigin href="\/static\/index-[\w-]+\.css">/,
      );
      // React has a chunk of its own, preloaded with the entry. It must not import the entry, whose name changes with
      // every release that changes the app, or its own name would change with it and browsers would fetch it again.
      const vendorChunks = fs
        .readdirSync(path.join(outDir, "static"))
        .filter((name) => /^vendor-[\w-]+\.js$/.test(name));
      expect(vendorChunks).toHaveLength(1);
      for (const chunk of vendorChunks) {
        expect(fs.readFileSync(path.join(outDir, "static", chunk), "utf8")).not.toMatch(
          /\.\/index-/,
        );
        expect(html).toContain(`<link rel="modulepreload" crossorigin href="/static/${chunk}">`);
      }
    }, 60000);
  });
});
