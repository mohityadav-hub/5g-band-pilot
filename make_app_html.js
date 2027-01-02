#!/usr/bin/env node
/* Builds the APK WebView asset from preview.html: same UI/JS, real-app shell instead of phone mockup. */
const fs = require('fs');
const path = require('path');

const src = path.join(__dirname, 'preview.html');
const out = path.join(__dirname, 'apk', 'assets', 'index.html');
let html = fs.readFileSync(src, 'utf8');

html = html.replace(/<title>[^<]*<\/title>/, '<title>5G Band Pilot</title>');
html = html.replace(/<div class="caption">[\s\S]*?<\/div>\s*/, '');
html = html.replace(/<div class="footnote">[\s\S]*?<\/div>\s*/, '');
html = html.replace(/<!-- PREVIEW_SIM_START -->[\s\S]*?<!-- PREVIEW_SIM_END -->\s*/, '');

const shellCss = `
<style id="appshell">
  html,body{height:100%;min-height:100%;overflow:hidden;background:#f4f6fb;display:block;padding:0;gap:0;align-items:stretch}
  .caption,.footnote,.statusbar{display:none !important}
  .device{width:100%;height:100%;padding:0;border-radius:0;background:#f4f6fb;box-shadow:none}
  .phone{border-radius:0;height:100%;overflow-y:auto;overflow-x:hidden;-webkit-overflow-scrolling:touch;overscroll-behavior:contain}
  .screen{padding-top:10px;padding-bottom:18px}
  .toast{bottom:88px}
</style>
</head>`;
html = html.replace('</head>', shellCss);

if (!html.includes('window.Native') || !html.includes('nativeInit')) {
  throw new Error('preview.html native bridge hooks missing');
}
fs.mkdirSync(path.dirname(out), { recursive: true });
fs.writeFileSync(out, html);
console.log('Wrote', out, '(' + html.length + ' bytes)');
