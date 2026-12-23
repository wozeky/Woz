import { existsSync } from "node:fs";
import { mkdir, writeFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import JSZip from "jszip";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const rootDir = path.resolve(__dirname, "..");
const distDir = path.join(rootDir, "dist");
const envOutPath = path.join(distDir, "nuvio.env.js");
const localPropsPath = path.join(rootDir, "local.properties");

const UPSTREAM_WGT_URL =
  process.env.NUVIO_UPSTREAM_WGT_URL ||
  "https://github.com/NuvioMedia/NuvioTVSmart/releases/download/1.8.1/NuvioTV-Tizen-1.8.1.wgt";

function hasNonEmptyEnvValue(source, key) {
  const escapedKey = key.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const pattern = new RegExp(`["']${escapedKey}["']\\s*:\\s*["']([^"']+)["']`);
  const match = pattern.exec(source);
  return Boolean(match && match[1].trim().length > 0);
}

async function main() {
  if (process.env.NUVIO_SKIP_UPSTREAM_ENV === "1") {
    console.log("NUVIO_SKIP_UPSTREAM_ENV=1 set; keeping existing dist/nuvio.env.js.");
    return;
  }

  if (existsSync(localPropsPath)) {
    console.log("local.properties detected; keeping locally generated dist/nuvio.env.js.");
    return;
  }

  console.log("Fetching upstream nuvio.env.js from NuvioTVSmart 1.8.1 release WGT...");
  const response = await fetch(UPSTREAM_WGT_URL, { redirect: "follow" });
  if (!response.ok) {
    throw new Error(`Failed to download upstream WGT (HTTP ${response.status}).`);
  }

  const buffer = Buffer.from(await response.arrayBuffer());
  const zip = await JSZip.loadAsync(buffer);
  const envEntry = zip.file("nuvio.env.js");
  if (!envEntry) {
    throw new Error("Upstream NuvioTVSmart 1.8.1 WGT does not contain nuvio.env.js.");
  }

  const envSource = await envEntry.async("string");
  const hasSupabaseUrl = hasNonEmptyEnvValue(envSource, "NUVIO_SUPABASE_URL");
  const hasSupabaseAnonKey = hasNonEmptyEnvValue(envSource, "NUVIO_SUPABASE_ANON_KEY");
  const hasTvLoginUrl = hasNonEmptyEnvValue(envSource, "TV_LOGIN_WEB_BASE_URL");
  const hasTmdbKey = hasNonEmptyEnvValue(envSource, "TMDB_API_KEY");

  if (!hasSupabaseUrl || !hasSupabaseAnonKey) {
    throw new Error(
      `Upstream nuvio.env.js is missing required auth keys (url=${hasSupabaseUrl}, anonKey=${hasSupabaseAnonKey}).`
    );
  }

  await mkdir(distDir, { recursive: true });
  await writeFile(envOutPath, envSource, "utf8");

  console.log(
    `Synced upstream nuvio.env.js from NuvioTVSmart 1.8.1 (QR auth configured: yes, tvLoginUrl=${hasTvLoginUrl}, tmdbKey=${hasTmdbKey}).`
  );
}

main().catch((error) => {
  console.error(`fetch-upstream-env failed: ${error?.message || error}`);
  process.exit(1);
});
