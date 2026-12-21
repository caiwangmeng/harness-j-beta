/* 前端回归脚本的公共环境解析（零依赖）。
 *
 * 为什么要单独抽出来：这些脚本原先把临时目录写成 `/tmp/...`、把 Chrome 写成
 * `/Applications/Google Chrome.app/...`。在 Linux/Windows 上 /tmp 未必可写、Chrome 也未必在那，
 * 换台机器就整批跑不起来；而且 macOS 的 /tmp 实际是 /private/tmp 的软链，脚本间路径不一致时
 * 会拿不到上一次留下的产物。这里统一走 os.tmpdir() 并做跨平台的浏览器定位。 */
const os = require('os');
const path = require('path');
const fs = require('fs');
const { spawnSync } = require('child_process');

/** 本目录（tools/）与仓库根：一律由 __dirname 推，不写绝对路径。 */
const TOOLS_DIR = __dirname;
const FRONT_DIR = path.resolve(TOOLS_DIR, '..');
const REPO_ROOT = path.resolve(FRONT_DIR, '..');

/** 临时产物根：$HARNESS_TMP_DIR（与后端脚本同源）→ os.tmpdir()。 */
function tmpRoot() {
  const base = process.env.HARNESS_TMP_DIR || os.tmpdir();
  const dir = path.join(base, 'harness', 'h5-tools');
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

/** 某个工具专属的临时子目录（自动建好）。 */
function tmpDir(name) {
  const d = path.join(tmpRoot(), name);
  fs.mkdirSync(d, { recursive: true });
  return d;
}

/** 浏览器 profile 目录（回归脚本要独立 profile，避免污染日常浏览数据）。 */
function profileDir(name) {
  return tmpDir(name);
}

/** 本机 Chrome/Chromium 可执行文件：显式指定 → 平台常见位置 → PATH。找不到返回 null。 */
function chromeBin() {
  const env = process.env.CHROME_BIN || process.env.HARNESS_CHROME;
  if (env && fs.existsSync(env)) return env;
  const home = os.homedir();
  const cands = {
    darwin: [
      '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
      '/Applications/Google Chrome for Testing.app/Contents/MacOS/Google Chrome for Testing',
      '/Applications/Chromium.app/Contents/MacOS/Chromium',
      '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge',
    ],
    linux: [
      '/usr/bin/google-chrome', '/usr/bin/google-chrome-stable', '/usr/bin/chromium',
      '/usr/bin/chromium-browser', '/snap/bin/chromium', '/usr/bin/microsoft-edge',
    ],
    win32: [
      'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
      'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe',
      path.join(home, 'AppData', 'Local', 'Google', 'Chrome', 'Application', 'chrome.exe'),
    ],
  }[process.platform] || [];
  for (const c of cands) if (fs.existsSync(c)) return c;
  for (const n of ['google-chrome', 'chromium', 'chromium-browser', 'chrome']) {
    const w = spawnSync(process.platform === 'win32' ? 'where' : 'which', [n], { encoding: 'utf8' });
    const hit = (w.stdout || '').split(/\r?\n/).map((s) => s.trim()).find(Boolean);
    if (hit && fs.existsSync(hit)) return hit;
  }
  return null;
}

module.exports = { TOOLS_DIR, FRONT_DIR, REPO_ROOT, tmpRoot, tmpDir, profileDir, chromeBin };
