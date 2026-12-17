/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { el } from './scroll.js';
import { loadSessions } from './session.js';
import { $, api, state } from './state.js';
import { addNote } from './turn.js';

/* ---------------- 工作目录（当前会话，可反复指定） ---------------- */
function renderWorkdir(wd) {
  state.workdir = wd || '';
  const el = $('#wd');
  const path = $('#wdpath');
  if (!path) return;
  path.textContent = state.workdir || '未设置';
  path.title = state.workdir || '未设置工作目录';
  if (el) el.classList.toggle('set', !!state.workdir);
  const btn = $('#wdset');
  if (btn) btn.disabled = !state.session;   // 运行中的拒绝交给后端 409 + setWorkdir 提示
}
async function loadWorkdir() {
  if (!state.session) { renderWorkdir(''); return; }
  try {
    const r = await api('/api/workdir?session=' + encodeURIComponent(state.session));
    if (r && r.session === state.session) renderWorkdir(r.workdir);
  } catch (e) {}
}
async function setWorkdir() {
  if (!state.session) return addNote('请先选择或新建会话', true);
  if (state.running) return addNote('任务运行中，请先停止再切换工作目录', true);
  const input = window.prompt('指定该会话的工作目录（绝对路径，可反复修改，对后续运行生效）', state.workdir || '');
  if (input === null) return;
  let r = null;
  try { r = await api('/api/workdir', { session: state.session, workdir: input.trim() }); } catch (e) {}
  if (!r || !r.ok) {
    addNote('切换工作目录失败：' + ((r && r.error) || '接口无响应'), true);
    return;
  }
  renderWorkdir(r.workdir);
  addNote('已设置工作目录：' + r.workdir, false);
  loadSessions();
}

/* ---------------- 会话改名（可反复修改，用户指定为准） ---------------- */
async function renameSession(id, current) {
  const input = window.prompt('修改会话名称', current || '');
  if (input === null) return;
  const title = input.trim();
  if (!title) return addNote('名称不能为空', true);
  let r = null;
  try { r = await api('/api/rename', { session: id, title }); } catch (e) {}
  if (!r || !r.ok) {
    addNote('改名失败：' + ((r && r.error) || '接口无响应'), true);
    return;
  }
  if (id === state.session) $('#crumb').textContent = 'session: ' + id;
  loadSessions();
}


export { loadWorkdir, renameSession, renderWorkdir, setWorkdir };
