// web_prepare.mjs <folder>
//
// Run by deploy.ps1 (Publish-Folder) on the staging copy of a Flutter web
// build, just before it goes up (the user asked, 2026-12-01). Two things:
//
// 1. Versions: the app's own code is asked for as main.dart.wasm?v=<hash>
//    (and main.dart.mjs, main.dart.js), and the page asks for
//    flutter_bootstrap.js?v=<hash>. A new build is a new address, so a
//    browser downloads it at once; the same build is the same address, so
//    serverws lets a browser keep it (PublicFiles: ?v= is kept a year).
//    index.html itself is never kept (no-cache), so it always names the
//    newest.
//
// 2. Compressed copies: best Brotli (<file>.br) and gzip (<file>.gz) beside
//    each big file, made once here instead of on every request; serverws
//    sends the copy a browser takes (PublicFiles.UsePreCompressed).
//
// Node's own zlib only: nothing to install.

import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import zlib from 'node:zlib';

const folder = process.argv[2];
if (!folder || !fs.existsSync(folder)) {
  console.error('web_prepare: give the web build folder');
  process.exit(1);
}

const hashOf = (file) =>
  crypto.createHash('md5').update(fs.readFileSync(file)).digest('hex').slice(0, 12);

// ---------------------------------------------------------------- versions

const bootstrap = path.join(folder, 'flutter_bootstrap.js');
if (fs.existsSync(bootstrap)) {
  let js = fs.readFileSync(bootstrap, 'utf8');
  // "mainWasmPath":"main.dart.wasm", "jsSupportRuntimePath":"main.dart.mjs",
  // "mainJsPath":"main.dart.js" in _flutter.buildConfig; a ?v= already there
  // (published twice) is replaced.
  js = js.replace(
    /"(mainWasmPath|jsSupportRuntimePath|mainJsPath)":"([^"?]+)(\?v=[^"]*)?"/g,
    (all, key, name) => {
      const file = path.join(folder, name);
      return fs.existsSync(file) ? `"${key}":"${name}?v=${hashOf(file)}"` : all;
    },
  );
  fs.writeFileSync(bootstrap, js);
  const page = path.join(folder, 'index.html');
  if (fs.existsSync(page)) {
    const v = hashOf(bootstrap);
    const html = fs.readFileSync(page, 'utf8').replace(
      /(src="flutter_bootstrap\.js)(\?v=[^"]*)?"/,
      `$1?v=${v}"`,
    );
    fs.writeFileSync(page, html);
  }
  console.log('   versions: main.dart.* and flutter_bootstrap.js carry ?v=<hash>');
}

// ------------------------------------------------------- compressed copies

const types = new Set(['.wasm', '.js', '.mjs', '.json', '.otf', '.ttf', '.bin', '.frag']);
const smallest = 1024; // smaller is not worth a copy
const largest = 20 * 1048576; // a model this big: left as it is
// Made once per file's content, kept between publishes (the engine's files
// and most assets are the same every time): best Brotli takes about a
// second per MB.
const cacheDir = path.join(path.dirname(new URL(import.meta.url).pathname.replace(/^\/([A-Za-z]:)/, '$1')), '.web_prepare_cache');
fs.mkdirSync(cacheDir, { recursive: true });
let made = 0;
let cached = 0;
let before = 0;
let after = 0;

const compressed = (raw, kind) => {
  const key = crypto.createHash('sha256').update(raw).digest('hex');
  const file = path.join(cacheDir, `${key}.${kind}`);
  if (fs.existsSync(file)) {
    cached++;
    return fs.readFileSync(file);
  }
  const out = kind === 'br'
    ? zlib.brotliCompressSync(raw, {
      params: {
        [zlib.constants.BROTLI_PARAM_QUALITY]: 11,
        [zlib.constants.BROTLI_PARAM_SIZE_HINT]: raw.length,
      },
    })
    : zlib.gzipSync(raw, { level: 9 });
  fs.writeFileSync(file, out);
  return out;
};

const walk = (dir) => {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walk(full);
      continue;
    }
    if (!types.has(path.extname(entry.name).toLowerCase())) continue;
    const size = fs.statSync(full).size;
    if (size < smallest || size > largest) continue;
    const raw = fs.readFileSync(full);
    const br = compressed(raw, 'br');
    const gz = compressed(raw, 'gz');
    // Only where it saves something.
    if (br.length < raw.length) fs.writeFileSync(full + '.br', br);
    if (gz.length < raw.length) fs.writeFileSync(full + '.gz', gz);
    made++;
    before += raw.length;
    after += Math.min(br.length, raw.length);
  }
};
walk(folder);
const mb = (n) => (n / 1048576).toFixed(1);
console.log(`   compressed copies: ${made} files (${cached} of ${made * 2} copies from the cache), ${mb(before)} MB -> ${mb(after)} MB with Brotli`);
