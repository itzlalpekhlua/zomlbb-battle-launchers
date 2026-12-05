import { createHash, randomUUID } from "node:crypto";
import { createReadStream, createWriteStream } from "node:fs";
import { chmod, mkdir, readFile, rename, rm, writeFile } from "node:fs/promises";
import { get, request } from "node:https";
import { homedir } from "node:os";
import { join, resolve } from "node:path";
import { Transform } from "node:stream";
import { pipeline } from "node:stream/promises";
import { spawn } from "node:child_process";

// Paste the one-time setup code here or set ZOMLBB_SETUP_CODE on your host.
const SETUP_CODE = "";
const site = "https://zoml.mizodevelopment.com";
const release = "v1.0.1-quickstart";
const assets = {
  x64: { arch: "amd64", hash: "2bc3bfcbc02d8aeb34ecc5b8355dd9c8ff401132de039a441ea8621c390ddf2d" },
  arm64: { arch: "arm64", hash: "a9125ed5639f9a8eec556f08a18381239ac583b7a7d4c2e2d01119fa226d8b28" },
};
const maxBytes = 24 * 1024 * 1024;

function fetchWorkerFile(path, code) {
  return new Promise((resolve, reject) => {
    const response = incoming => {
      if (incoming.statusCode === 200) resolve(incoming);
      else {
        const status = incoming.statusCode;
        incoming.resume();
        reject(new Error(status === 401 ? "Invalid, expired, or used battle setup code." : `ZOMLBB setup server returned HTTP ${status}.`));
      }
    };
    const options = { timeout: 30000 };
    const req = code
      ? request(site + path, { ...options, method: "POST", headers: { Authorization: `Bearer ${code}`, "Content-Length": "0" } }, response)
      : get(site + path, options, response);
    req.on("timeout", () => req.destroy(new Error("ZOMLBB setup server timed out.")));
    req.on("error", reject);
    if (code) req.end();
  });
}

async function setup(cache, code) {
  const identity = createHash("sha256").update(code).digest("hex");
  const config = join(cache, `worker-${identity}.env`);
  try {
    await readFile(config);
  } catch (error) {
    if (error.code !== "ENOENT") throw error;
    const response = await fetchWorkerFile("/battle/setup", code);
    let received = 0;
    const chunks = [];
    for await (const chunk of response) {
      received += chunk.length;
      if (received > 4096) throw new Error("Setup reply exceeded its size limit.");
      chunks.push(chunk);
    }
    const settings = Buffer.concat(chunks).toString("utf8");
    if (!settings.startsWith("JOY_BATTLE_LOBBY_URL=https://") || !settings.includes("\nJOY_BATTLE_CONTROL_TOKEN=")) {
      throw new Error("Invalid battle worker settings.");
    }
    const temporary = `${config}.${randomUUID()}.tmp`;
    try {
      await writeFile(temporary, settings, { mode: 0o600, flag: "wx" });
      await rename(temporary, config);
    } finally {
      await rm(temporary, { force: true });
    }
  }
  await chmod(config, 0o600);
  return config;
}

async function checksum(path) {
  const hash = createHash("sha256");
  try {
    let count = 0;
    for await (const chunk of createReadStream(path)) {
      count += chunk.length;
      if (count > maxBytes) return "";
      hash.update(chunk);
    }
    return hash.digest("hex");
  } catch (error) {
    if (error.code === "ENOENT") return "";
    throw error;
  }
}

async function main() {
  const code = (process.env.ZOMLBB_SETUP_CODE || SETUP_CODE).trim();
  if (!/^[A-Za-z0-9_-]{32}$/.test(code)) throw new Error("Paste your setup code into SETUP_CODE or set ZOMLBB_SETUP_CODE.");
  const asset = assets[process.arch];
  if (process.platform !== "linux" || !asset) throw new Error("Requires Linux AMD64 or ARM64.");
  const filename = `zomlbb-battle-linux-${asset.arch}`;
  const cache = resolve(process.env.ZOMLBB_CACHE_DIR || join(process.env.XDG_CACHE_HOME || join(homedir(), ".cache"), "zomlbb-battle"));
  await mkdir(cache, { recursive: true, mode: 0o700 });
  const executable = join(cache, `${release}-${filename}`);
  if (await checksum(executable) !== asset.hash) {
    console.log(`Downloading ZOMLBB battle worker for Linux ${asset.arch}…`);
    const temporary = `${executable}.${randomUUID()}.tmp`;
    const hash = createHash("sha256");
    let received = 0;
    const verify = new Transform({
      transform(chunk, _encoding, callback) {
        received += chunk.length;
        if (received > maxBytes) return callback(new Error("GitHub download exceeded the size limit."));
        hash.update(chunk);
        callback(null, chunk);
      },
    });
    try {
      await pipeline(await fetchWorkerFile(`/downloads/battle/${release}/${filename}`), verify, createWriteStream(temporary, { flags: "wx", mode: 0o700 }));
      if (hash.digest("hex") !== asset.hash) throw new Error("Battle worker SHA-256 verification failed.");
      await rename(temporary, executable);
    } finally {
      await rm(temporary, { force: true });
    }
  }
  await chmod(executable, 0o700);
  const config = await setup(cache, code);
  console.log(`Starting ZOMLBB battle worker ${release} (Linux ${asset.arch})…`);
  const env = { ...process.env };
  for (const key of ["ZOMLBB_SETUP_CODE", "JOY_BATTLE_LOBBY_URL", "JOY_BATTLE_CONTROL_TOKEN", "JOY_BATTLE_TUNNEL_TOKEN"]) delete env[key];
  if (typeof process.execve === "function") {
    process.execve(executable, [executable, "worker", config], env);
  } else {
    const child = spawn(executable, ["worker", config], { env, stdio: "inherit" });
    for (const signal of ["SIGINT", "SIGTERM"]) process.on(signal, () => child.kill(signal));
    child.on("error", error => { console.error(error.message); process.exitCode = 1; });
    child.on("exit", code => { process.exitCode = code ?? 1; });
  }
}

main().catch(error => { console.error(error.message); process.exitCode = 1; });
