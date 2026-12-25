#!/usr/bin/env node
import { createHash } from "node:crypto";
import { constants, lstatSync, readFileSync, readdirSync, realpathSync } from "node:fs";
import { dirname, join, posix } from "node:path";
import { fileURLToPath } from "node:url";

const GENERATED_DIRECTORIES = new Set(["build", ".gradle", ".kotlin", ".cxx", "__pycache__"]);
const BINARY_SUFFIXES = new Set([".jar", ".aar", ".so", ".spv", ".class", ".dex", ".apk", ".aab", ".zip"]);
const EDITABLE_MODULE_ROLES = new Set(["production-source", "test-source", "module-build"]);
const MODULE_ROLES = new Set([...EDITABLE_MODULE_ROLES, "consumer-rules", "third-party-license"]);
const ROLES = new Set([...MODULE_ROLES, "release-glue", "sdk-license", "snapshot-properties", "license-resource", "integrity-tool"]);
const HANDLINGS = new Set(["copied-byte-for-byte", "modified-in-prism", "added-in-prism", "new-release-glue", "adapted-release-glue"]);
const SOURCE_FIELDS = ["sourcePath", "sourceSha256", "sourceHeadBlob", "sourceHeadSha256", "sourceState"];
const SHA256 = /^[0-9a-f]{64}$/;
const GIT_BLOB = /^[0-9a-f]{40}$/;
const utf8 = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true });

function require(condition, message) {
  if (!condition) throw new Error(message);
}

function difference(left, right) {
  return [...left].filter(value => !right.has(value)).sort();
}

function sameSet(left, right) {
  return left.size === right.size && difference(left, right).length === 0;
}

function pathParts(relative) {
  require(typeof relative === "string" && relative.length > 0, "Missing manifest path");
  const parts = relative.split("/");
  require(!posix.isAbsolute(relative) && !parts.includes("..") && !/[:\0]/.test(relative), `Unsafe path: ${relative}`);
  require(!relative.includes("\\") && parts.every(part => part !== "" && part !== "."), `Noncanonical path: ${relative}`);
  return parts;
}

function readPayload(root, relative) {
  const parts = pathParts(relative);
  let path = root;
  for (const [index, part] of parts.entries()) {
    path = join(path, part);
    const stat = lstatSync(path);
    require(!stat.isSymbolicLink(), `Symlink is forbidden: ${relative}`);
    require(index === parts.length - 1 ? stat.isFile() : stat.isDirectory(), `Missing regular file: ${relative}`);
  }
  return readFileSync(path, { flag: constants.O_RDONLY | constants.O_NOFOLLOW });
}

function payloadPaths(root) {
  const result = new Set();
  function walk(parent, prefix) {
    for (const entry of readdirSync(parent, { withFileTypes: true })) {
      const relative = prefix + entry.name;
      require(!entry.isSymbolicLink(), `Symlink is forbidden: ${relative}`);
      require(entry.name !== ".git", "Nested Git metadata is forbidden");
      if (entry.isDirectory()) {
        if (!GENERATED_DIRECTORIES.has(entry.name)) walk(join(parent, entry.name), `${relative}/`);
      } else {
        require(entry.isFile(), `Nonregular payload is forbidden: ${relative}`);
        if (relative !== "PROVENANCE.json") result.add(relative);
      }
    }
  }
  walk(root, "");
  return result;
}

function parseProperties(text) {
  const properties = new Map();
  for (const line of text.split(/\r?\n/)) {
    if (!line || line.startsWith("#")) continue;
    const separator = line.indexOf("=");
    require(separator !== -1, `Invalid property: ${line}`);
    properties.set(line.slice(0, separator), line.slice(separator + 1));
  }
  return properties;
}

function parseVersions(text) {
  const versions = new Map();
  let section;
  let seenVersions = false;
  for (const line of text.split(/\r?\n/)) {
    if (/^\s*(?:#.*)?$/.test(line)) continue;
    if (/^\s*\[/.test(line)) {
      const header = line.match(/^\s*\[([A-Za-z0-9_-]+)\]\s*(?:#.*)?$/);
      require(header, `Unsupported catalog section: ${line}`);
      section = header[1];
      if (section === "versions") {
        require(!seenVersions, "Duplicate [versions] section");
        seenVersions = true;
      }
    } else if (section === "versions") {
      const entry = line.match(/^\s*([A-Za-z0-9_-]+)\s*=\s*"([^"\\]*)"\s*(?:#.*)?$/);
      require(entry, `Unsupported [versions] entry: ${line}`);
      require(!versions.has(entry[1]), `Duplicate catalog version: ${entry[1]}`);
      versions.set(entry[1], entry[2]);
    }
  }
  require(seenVersions, "Missing [versions] catalog section");
  return versions;
}

function validSize(bytes) {
  return Number.isSafeInteger(bytes) && bytes >= 0;
}

function verifyEntry(entry) {
  const relative = entry.path;
  pathParts(relative);
  require(!BINARY_SUFFIXES.has(posix.extname(relative).toLowerCase()), `Binary payload is forbidden: ${relative}`);
  require(ROLES.has(entry.role) && HANDLINGS.has(entry.handling), `Invalid payload role or handling: ${relative}`);
  require(validSize(entry.bytes) && SHA256.test(entry.sha256), `Invalid payload size or hash: ${relative}`);
  const hasOrigin = ["copied-byte-for-byte", "modified-in-prism", "adapted-release-glue"].includes(entry.handling);
  if (hasOrigin) {
    require(SOURCE_FIELDS.every(field => Object.hasOwn(entry, field)) && entry.sourcePath === `library-teyes/${relative}` && SHA256.test(entry.sourceSha256), `Invalid recorded origin: ${relative}`);
    if (entry.sourceState === "not-in-recorded-head") {
      require(entry.sourceHeadBlob === null && entry.sourceHeadSha256 === null, `Invalid absent HEAD origin: ${relative}`);
    } else {
      require(GIT_BLOB.test(entry.sourceHeadBlob) && SHA256.test(entry.sourceHeadSha256), `Invalid HEAD origin: ${relative}`);
      const state = entry.sourceSha256 === entry.sourceHeadSha256 ? "matches-recorded-head" : "modified-in-local-origin";
      require(entry.sourceState === state, `Inconsistent recorded source state: ${relative}`);
    }
  } else {
    require(SOURCE_FIELDS.every(field => !Object.hasOwn(entry, field)), `Unexpected upstream origin: ${relative}`);
  }
  const repoSource = entry.handling === "modified-in-prism" || entry.handling === "added-in-prism";
  if (repoSource) {
    const kapSource = relative.startsWith("kap/") && EDITABLE_MODULE_ROLES.has(entry.role);
    // VAP 源码在 Prism 内统一了注释排版，因此同样记录为 Prism 内的修改；来源哈希仍保留。
    const vapSource = relative.startsWith("vap/") && EDITABLE_MODULE_ROLES.has(entry.role);
    require(kapSource || vapSource, `Invalid Prism-maintained source role: ${relative}`);
  }
  if (entry.handling === "copied-byte-for-byte") {
    require(entry.sha256 === entry.sourceSha256, `Copied source changed: ${relative}`);
    require(MODULE_ROLES.has(entry.role) || entry.role === "sdk-license", `Invalid exact-copy role: ${relative}`);
  } else if (entry.handling === "modified-in-prism") {
    require(validSize(entry.sourceBytes) && entry.sha256 !== entry.sourceSha256, `Invalid recorded modification: ${relative}`);
  } else if (!repoSource) {
    require(!MODULE_ROLES.has(entry.role) && entry.role !== "sdk-license", `Module or license misclassified as release glue: ${relative}`);
  }
  require(entry.handling === "modified-in-prism" || !Object.hasOwn(entry, "sourceBytes"), `Unexpected origin size: ${relative}`);
}

function verify(root) {
  const manifest = JSON.parse(utf8.decode(readPayload(root, "PROVENANCE.json")));
  require(manifest.schemaVersion === 2, "Unsupported provenance schema");
  const entries = manifest.files;
  const removed = manifest.removedOriginFiles;
  require(Array.isArray(entries) && Array.isArray(removed), "Invalid manifest files");
  const actual = payloadPaths(root);
  const byPath = new Map();
  const payloads = new Map();
  for (const entry of entries) {
    const relative = entry.path;
    verifyEntry(entry);
    require(!byPath.has(relative), `Duplicate manifest entry: ${relative}`);
    require(actual.has(relative), `Missing regular file: ${relative}`);
    const payload = readPayload(root, relative);
    const digest = createHash("sha256").update(payload).digest("hex");
    require(payload.length === entry.bytes, `Size mismatch: ${relative}`);
    require(digest === entry.sha256, `SHA-256 mismatch: ${relative}`);
    byPath.set(relative, entry);
    payloads.set(relative, payload);
  }
  const expected = new Set(byPath.keys());
  require(sameSet(actual, expected), `Payload set mismatch; added=${JSON.stringify(difference(actual, expected))}, missing=${JSON.stringify(difference(expected, actual))}`);
  const removedPaths = new Set();
  for (const entry of removed) {
    verifyEntry(entry);
    require(entry.path.startsWith("kap/") && EDITABLE_MODULE_ROLES.has(entry.role) && entry.handling === "copied-byte-for-byte", `Invalid removed origin record: ${entry.path}`);
    require(!removedPaths.has(entry.path) && !actual.has(entry.path), `Removed origin file is duplicated or present: ${entry.path}`);
    removedPaths.add(entry.path);
  }
  const originModules = [...entries, ...removed].filter(entry => MODULE_ROLES.has(entry.role) && entry.handling !== "added-in-prism");

  function verifiedText(relative) {
    require(payloads.has(relative), `Missing manifest entry: ${relative}`);
    return utf8.decode(payloads.get(relative));
  }
  function verifiedHash(relative) {
    require(byPath.has(relative), `Missing manifest entry: ${relative}`);
    return byPath.get(relative).sha256;
  }

  const legalEntries = entries.filter(entry => entry.role === "license-resource").map(entry => {
    const separator = entry.path.indexOf("/resources/");
    require(separator !== -1, `Invalid legal resource path: ${entry.path}`);
    return entry.path.slice(separator + "/resources/".length);
  });
  require(legalEntries.length === new Set(legalEntries).size, "Legal resource paths collide across SDK modules");
  const originRegion = new Set(originModules.filter(entry =>
    (entry.role === "production-source" || entry.role === "test-source") && entry.sourceState !== "matches-recorded-head"
  ).map(entry => entry.path));
  const regionIndex = manifest.recordedOriginRegionSourceManifest;
  require(Array.isArray(regionIndex) && regionIndex.length === originRegion.size && sameSet(originRegion, new Set(regionIndex)), "Recorded origin Region source index is incomplete");
  require(typeof manifest.release?.group === "string" && typeof manifest.release?.version === "string", "Invalid release coordinates");
  require(manifest.sdks && sameSet(new Set(Object.keys(manifest.sdks)), new Set(["kap", "vap"])), "Wrong SDK closure");
  for (const [sdk, details] of Object.entries(manifest.sdks)) {
    const modules = details.modules;
    require(Array.isArray(modules) && modules.every(module => typeof module === "string" && /^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(module)) && new Set(modules).size === modules.length, `Invalid SDK modules: ${sdk}`);
    const properties = parseProperties(verifiedText(`${sdk}/gradle.properties`));
    require(properties.get("group") === manifest.release.group, `Group mismatch: ${sdk}`);
    require(properties.get("version") === manifest.release.version, `Version mismatch: ${sdk}`);
    const settings = verifiedText(`${sdk}/settings.gradle.kts`);
    require(sameSet(new Set([...settings.matchAll(/":([a-z0-9-]+)"/g)].map(match => match[1])), new Set(modules)), `Wrong included module closure: ${sdk}`);
    const versions = parseVersions(verifiedText(`${sdk}/gradle/libs.versions.toml`));
    require(versions.get("android-min-sdk") === "29", `Wrong minSdk: ${sdk}`);
    require(versions.get("android-compile-sdk") === "37", `Wrong compileSdk: ${sdk}`);
    const accessors = new Set(modules.map(module => {
      const [first, ...rest] = module.split("-");
      return first + rest.map(part => part[0].toUpperCase() + part.slice(1)).join("");
    }));
    for (const module of modules) {
      const build = verifiedText(`${sdk}/${module}/build.gradle.kts`);
      const dependencies = new Set([...build.matchAll(/projects\.([A-Za-z0-9]+)/g)].map(match => match[1]));
      require(difference(dependencies, accessors).length === 0, `Dependency outside release closure: ${module}`);
      const declared = details.projectDependencyAccessors[module];
      require(Array.isArray(declared) && JSON.stringify([...dependencies].sort()) === JSON.stringify(declared), `Wrong dependency closure: ${module}`);
      const sourceSet = sdk === "kap" || module === "vap-vk-android" ? "main" : "commonMain";
      const legal = `${sdk}/${module}/src/${sourceSet}/resources/META-INF/prism-sdk/${sdk}/${module}`;
      for (const name of ["LICENSE", "NOTICE"]) {
        require(verifiedHash(`${legal}/${name}`) === verifiedHash(`${sdk}/${name}`), `License resource mismatch: ${module}/${name}`);
      }
      if (module === "kap-android" || module === "vap-vk-android") {
        require(build.includes('"arm64-v8a", "armeabi-v7a"'), `Both native ABIs are required: ${module}`);
        require(build.includes('version = "3.22.1"'), `Wrong CMake version: ${module}`);
      }
    }
    if (sdk === "kap") {
      require(
        verifiedHash("kap/kap-android/src/main/resources/META-INF/prism-sdk/kap/kap-android/ZSTD-LICENSE") ===
        verifiedHash("kap/kap-android/src/main/cpp/third_party/zstd/LICENSE"),
        "Zstandard binary redistribution license is missing"
      );
    }
    for (const relative of ["settings.gradle.kts", "build.gradle.kts", ...modules.map(module => `${module}/build.gradle.kts`)]) {
      const text = verifiedText(`${sdk}/${relative}`);
      require(!text.includes("includeBuild") && !text.includes("/home/") && !text.includes("../"), `External filesystem dependency: ${sdk}/${relative}`);
    }
    const current = entries.filter(entry => entry.path.startsWith(`${sdk}/`) && MODULE_ROLES.has(entry.role));
    const origin = originModules.filter(entry => entry.path.startsWith(`${sdk}/`));
    require(current.length === details.currentModuleFileCount && current.reduce((sum, entry) => sum + entry.bytes, 0) === details.currentModuleBytes, `Current module file count or size mismatch: ${sdk}`);
    require(origin.length === details.recordedOriginModuleFileCount && origin.reduce((sum, entry) => sum + (entry.sourceBytes ?? entry.bytes), 0) === details.recordedOriginModuleBytes, `Recorded origin module file count or size mismatch: ${sdk}`);
    const count = handling => current.filter(entry => entry.handling === handling).length;
    console.log(`${sdk}: ${modules.length} modules, ${current.length} module/source/rule files verified (${count("copied-byte-for-byte")} exact copies, ${count("modified-in-prism")} modified, ${count("added-in-prism")} added; ${removed.filter(entry => entry.path.startsWith(`${sdk}/`)).length} removed origin files)`);
  }
  console.log(`Snapshot integrity verified: ${entries.length} current payload files; recorded origin metadata checked without upstream checkout or network`);
}

try {
  verify(dirname(realpathSync(fileURLToPath(import.meta.url))));
} catch (error) {
  console.error(`Snapshot integrity failed: ${error.message}`);
  process.exitCode = 1;
}
