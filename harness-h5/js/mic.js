/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { growInput } from './input.js';
import { $, api, state } from './state.js';
import { addNote } from './turn.js';

/* ---------------- 语音输入（ASR 后端在 harness-multi-input，页面只负责采集与回填） ---------------- */
const MIC_MAX_MS = 60000;
const mic = { on: false, rec: null, chunks: [], stream: null, actx: null, an: null, raf: 0, t0: 0, peak: 0, timer: 0 };
async function asrStatus() {
  try { return await api('/api/asr-status'); } catch (e) { return null; }
}
function paintMic(st) {
  const b = $('#mic');
  if (!b) return;
  b.classList.toggle('off', !!(st && !st.ready));
  if (!mic.on) b.title = !st ? '语音输入：ASR 状态未知'
    : st.ready ? `语音输入（${st.engine} · ${st.model}）——点击开始/结束`
      : '语音不可用：' + st.reason;
}
async function micToggle() {
  if (mic.on) return micStop();
  const st = await asrStatus();
  paintMic(st);
  if (!st || !st.ready) {
    return addNote('语音输入不可用：' + (st ? st.reason : 'ASR 服务无响应')
      + '（在 config/harness.conf 里配 HARNESS_ASR=qwen 或 whisper）', true);
  }
  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    return addNote('该浏览器不支持 getUserMedia（需 https 或 localhost）', true);
  }
  try {
    mic.stream = await navigator.mediaDevices.getUserMedia({
      audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
    });
  } catch (e) {
    return addNote('麦克风打开失败：' + (e.name || e)
      + '（系统设置→隐私与安全性→麦克风，给浏览器授权后重试）', true);
  }
  const MimeType = ['audio/webm;codecs=opus', 'audio/webm', 'audio/mp4', 'audio/ogg;codecs=opus']
    .find((m) => window.MediaRecorder && MediaRecorder.isTypeSupported(m)) || '';
  try {
    mic.rec = MimeType ? new MediaRecorder(mic.stream, { mimeType: MimeType }) : new MediaRecorder(mic.stream);
  } catch (e) {
    micRelease();
    return addNote('录音器创建失败：' + e.message, true);
  }
  mic.chunks = [];
  mic.peak = 0;
  mic.t0 = Date.now();
  try {                                    // 电平表：顺带暴露「有权限但全是静音」这个坑
    mic.actx = new (window.AudioContext || window.webkitAudioContext)();
    const src = mic.actx.createMediaStreamSource(mic.stream);
    mic.an = mic.actx.createAnalyser();
    mic.an.fftSize = 512;
    src.connect(mic.an);
    const buf = new Uint8Array(mic.an.fftSize);
    const tick = () => {
      if (!mic.on) return;
      mic.an.getByteTimeDomainData(buf);
      let p = 0;
      for (let i = 0; i < buf.length; i++) p = Math.max(p, Math.abs(buf[i] - 128));
      mic.peak = Math.max(mic.peak, p);
      const bar = $('#miclvl');
      if (bar) bar.style.width = Math.min(100, Math.round(p / 96 * 100)) + '%';
      mic.raf = requestAnimationFrame(tick);
    };
    mic.raf = requestAnimationFrame(tick);
  } catch (e) { /* 电平表拿不到就算了，不影响录音 */ }

  mic.rec.ondataavailable = (ev) => { if (ev.data && ev.data.size) mic.chunks.push(ev.data); };
  mic.rec.onstop = micFinish;
  mic.rec.start(250);                      // 分片回传，长录音不至于一次性堆满
  mic.on = true;
  paintMic({ ready: true, engine: '', model: '' });
  const b = $('#mic');
  b.classList.add('rec');
  $('#miclbl').textContent = '●';
  b.title = '正在录音，点击结束';
  $('#inject-hint').textContent = '● 录音中 0s（最长 60s）';
  mic.timer = setInterval(() => {
    const sec = Math.round((Date.now() - mic.t0) / 1000);
    $('#inject-hint').textContent = `● 录音中 ${sec}s（最长 60s）`;
    if (Date.now() - mic.t0 > MIC_MAX_MS) micStop();
  }, 500);
}
function micStop() {
  if (!mic.on) return;
  mic.on = false;
  clearInterval(mic.timer);
  mic.timer = 0;
  $('#inject-hint').textContent = state.running ? '● 任务运行中 —— 直接输入即可注入新指令' : '';
  try { if (mic.rec && mic.rec.state !== 'inactive') mic.rec.stop(); } catch (e) { micRelease(); }
}
function micRelease() {
  if (mic.raf) cancelAnimationFrame(mic.raf);
  mic.raf = 0;
  const bar = $('#miclvl');
  if (bar) bar.style.width = '0';
  const b = $('#mic'), lbl = $('#miclbl');
  if (lbl) lbl.textContent = '🎤';
  if (b) b.classList.remove('rec', 'busy');
  if (mic.stream) mic.stream.getTracks().forEach((t) => t.stop());
  mic.stream = null;
  if (mic.actx) { try { mic.actx.close(); } catch (e) {} }
  mic.actx = null;
}
async function micFinish() {
  const mime = (mic.rec && mic.rec.mimeType) || 'audio/webm';
  const dur = (Date.now() - mic.t0) / 1000;
  const peak = mic.peak;
  const blob = new Blob(mic.chunks, { type: mime.split(';')[0] });
  const rec = mic.rec;
  micRelease();
  if (!blob.size || dur < 0.5) return addNote('录音太短（' + dur.toFixed(1) + 's），没送识别', false);
  if (peak < 2) return addNote('采到的是静音：麦克风可能被系统静音，或该站点未拿到录音权限', true);
  const b = $('#mic'), lbl = $('#miclbl');
  if (b) b.classList.add('busy');
  if (lbl) lbl.textContent = '⋯';
  try {
    const r = await fetch('/api/asr', {
      method: 'POST', headers: { 'Content-Type': mime }, body: blob,
    });
    const j = await r.json();
    if (!r.ok || j.error) addNote('识别失败：' + (j.error || ('HTTP ' + r.status)), true);
    else if (!j.text) addNote('没听清（返回空文本）', false);
    else {
      appendToInput(j.text);
      addNote(`已识别 ${j.text.length} 字 · ${j.engine} · ${j.ms}ms（${dur.toFixed(1)}s 录音）`, false);
    }
  } catch (e) {
    addNote('识别请求失败：' + ((e && e.message) || e), true);
  } finally {
    if (b) b.classList.remove('busy');
  }
  if (rec) rec.stream && rec.stream.getTracks && rec.stream.getTracks().forEach((t) => t.stop());
}
function appendToInput(text) {
  const inp = $('#input');
  const cur = inp.value;
  inp.value = (cur && !/\s$/.test(cur) ? cur + ' ' : cur) + text;
  growInput();
  inp.focus();
}


export { MIC_MAX_MS, appendToInput, asrStatus, mic, micFinish, micRelease, micStop, micToggle, paintMic };
