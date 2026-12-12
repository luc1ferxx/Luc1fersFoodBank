import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

// The backend sends `script-src 'self'` without nonces or hashes, so any inline
// <script> in index.html is blocked by the browser and the app renders blank.
/**
 * @param {string} html
 * @returns {string[]} the first 80 characters of every inline script body
 */
export const findInlineScripts = (html) => {
  /** @type {string[]} */
  const inlineScripts = [];
  const scriptPattern = /<script\b([^>]*)>([\s\S]*?)<\/script\s*>/gi;
  let match;

  while ((match = scriptPattern.exec(html)) !== null) {
    const attributes = match[1] ?? "";
    const body = match[2] ?? "";
    if (!/\bsrc\s*=/i.test(attributes) && body.trim() !== "") {
      inlineScripts.push(body.trim().slice(0, 80));
    }
  }

  return inlineScripts;
};

// The backend lets browsers keep every file under /static/ for a year as immutable (WebConfig),
// so each needs a content hash in its name, as Vite writes it: name-<8 characters>.ext, where the
// ext may be empty. Vite copies public/static/ as it is, so a file from there has none, whatever
// its name looks like. Only the demo pictures in static/demo/ keep their names; the backend caches
// them for a day. Dotfiles (a Finder .DS_Store) are left out: nothing loads them.
const HASHED_NAME = /-[A-Za-z0-9_-]{8}(\.[A-Za-z0-9]*)+$/;

/**
 * @param {string} dir
 * @returns {string[]} the files under dir, as sorted "/"-separated paths relative to it, without dotfiles
 */
const listFiles = (dir) =>
  fs.existsSync(dir)
    ? fs
        .readdirSync(dir, { recursive: true, encoding: "utf8" })
        .map((file) => file.split(path.sep).join("/"))
        .filter((file) => !path.posix.basename(file).startsWith("."))
        .filter((file) => fs.statSync(path.join(dir, file)).isFile())
        .sort()
    : [];

/**
 * @param {string} buildDir
 * @param {string} publicDir the folder Vite copies into buildDir
 * @returns {string[]} the files under build/static/, outside demo/, without a content hash
 */
export const findUnhashedStaticFiles = (buildDir, publicDir) => {
  const copied = new Set(listFiles(path.join(publicDir, "static")));
  return listFiles(path.join(buildDir, "static")).filter(
    (file) => !file.startsWith("demo/") && (copied.has(file) || !HASHED_NAME.test(file)),
  );
};

/**
 * @param {string} buildDir
 * @param {string} publicDir the folder Vite copies into buildDir
 */
export const verifyBuild = (buildDir, publicDir) => {
  const indexPath = path.join(buildDir, "index.html");
  if (!fs.existsSync(indexPath)) {
    throw new Error(`Frontend build output was not found: ${indexPath}`);
  }

  const inlineScripts = findInlineScripts(fs.readFileSync(indexPath, "utf8"));
  if (inlineScripts.length > 0) {
    throw new Error(
      `${indexPath} contains ${inlineScripts.length} inline script(s) that the backend CSP blocks: ` +
        inlineScripts.map((snippet) => JSON.stringify(snippet)).join(", ") +
        ". Load scripts as external modules from index.html instead of inlining them.",
    );
  }

  const unhashed = findUnhashedStaticFiles(buildDir, publicDir);
  if (unhashed.length > 0) {
    throw new Error(
      `${path.join(buildDir, "static")} holds ${unhashed.length} file(s) without a content hash ` +
        `in the name, which browsers would keep for a year: ${unhashed.join(", ")}. ` +
        "Import such a file from src/ so that Vite hashes it, instead of putting it in public/static/; " +
        "only static/demo/ is exempt.",
    );
  }
};

const scriptPath = fileURLToPath(import.meta.url);

if (process.argv[1] && path.resolve(process.argv[1]) === scriptPath) {
  const frontendDir = path.resolve(path.dirname(scriptPath), "..");
  verifyBuild(path.join(frontendDir, "build"), path.join(frontendDir, "public"));
  console.log(
    "Verified build/index.html has no inline scripts and every file in build/static/ outside demo/ has a content hash.",
  );
}
