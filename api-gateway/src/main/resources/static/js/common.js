/* 公共脚本：机器人组件、页头插画、侧栏统计、文档表格渲染、错误信息解析
   各页面通过 window.App 使用，避免每个页面各写一份 */

window.App = (function () {
  'use strict';

  /** 所有插入 innerHTML 的动态内容都要过一遍，防止文档里的尖括号破坏结构 */
  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, (ch) =>
      ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[ch]));
  }

  /* ---------- 机器人吉祥物 ----------
     64×64 网格，圆角方头 + 深色面罩 + 发光眼睛 + 天线 + 悬浮底座。
     三态由 CSS 驱动：idle 眨眼 / thinking 眯眼+天线呼吸 / answer 轻跳。
     每处调用给渐变一个唯一 id，避免同页多只机器人抢同一个 defs。 */

  var botSeq = 0;

  function robot(size, state) {
    var gid = 'botG' + (botSeq++);
    var s = size || 40;
    var cls = 'bot ' + (state || 'idle');
    return '<svg class="' + cls + '" viewBox="0 0 64 64" width="' + s + '" height="' + s + '"'
      + ' role="img" aria-hidden="true" focusable="false">'
      + '<defs><linearGradient id="' + gid + '" x1="0" y1="0" x2="1" y2="1">'
      + '<stop offset="0" stop-color="#6c8bff"/><stop offset="1" stop-color="#22d3c5"/>'
      + '</linearGradient></defs>'
      + '<ellipse cx="32" cy="61.5" rx="15" ry="2.6" fill="#4c6fff" opacity=".13"/>'
      + '<g class="bot-body">'
      + '<rect x="4" y="23" width="5" height="14" rx="2.5" fill="#8fa6ff"/>'
      + '<rect x="55" y="23" width="5" height="14" rx="2.5" fill="#8fa6ff"/>'
      + '<rect x="9" y="10" width="46" height="39" rx="15" fill="url(#' + gid + ')"/>'
      + '<rect x="15" y="18" width="34" height="25" rx="10" fill="#0b1020"/>'
      + '<ellipse cx="25.5" cy="30.5" rx="7" ry="8" fill="#22d3c5" opacity=".16"/>'
      + '<ellipse cx="38.5" cy="30.5" rx="7" ry="8" fill="#22d3c5" opacity=".16"/>'
      + '<rect class="bot-eye" x="23" y="26" width="5.5" height="9.5" rx="2.75" fill="#3ee6d6"/>'
      + '<rect class="bot-eye" x="36" y="26" width="5.5" height="9.5" rx="2.75" fill="#3ee6d6"/>'
      + '<line x1="32" y1="10" x2="32" y2="5" stroke="#a8b8ff" stroke-width="1.6" stroke-linecap="round"/>'
      + '<circle class="bot-tip" cx="32" cy="3.8" r="2.4" fill="#3ee6d6"/>'
      + '<rect x="22" y="49" width="20" height="10" rx="5" fill="url(#' + gid + ')"/>'
      + '<rect x="16.5" y="49.5" width="4" height="8" rx="2" fill="#8fa6ff"/>'
      + '<rect x="43.5" y="49.5" width="4" height="8" rx="2" fill="#8fa6ff"/>'
      + '</g></svg>';
  }

  /** 切换机器人状态：只改根节点 class，动画交给 CSS */
  function setBotState(el, state) {
    if (!el) return;
    var svg = el.tagName === 'svg' ? el : el.querySelector('svg');
    if (!svg) return;
    svg.classList.remove('idle', 'thinking', 'answer');
    svg.classList.add(state || 'idle');
  }

  /** 把页面里所有 <span data-robot="40" data-state="idle"> 填成机器人 */
  function mountRobots() {
    document.querySelectorAll('[data-robot]').forEach(function (el) {
      el.innerHTML = robot(parseInt(el.getAttribute('data-robot'), 10) || 40,
        el.getAttribute('data-state') || 'idle');
    });
  }

  /* ---------- 页头插画 ----------
     三页共用一张"城市天际线"，用 SVG 画在代码里：
     不引外部图片（离线可跑），也不用 CSS 拼大楼（拼不出层次）。 */

  var ART = {
    skyline:
      '<svg viewBox="0 0 300 96" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">'
      + '<g opacity=".55" fill="#b8d2f6">'
      + '<rect x="4" y="52" width="26" height="44" rx="2"/>'
      + '<rect x="36" y="40" width="18" height="56" rx="2"/>'
      + '<rect x="60" y="58" width="30" height="38" rx="2"/>'
      + '<rect x="126" y="46" width="22" height="50" rx="2"/>'
      + '<rect x="154" y="60" width="34" height="36" rx="2"/>'
      + '<rect x="194" y="42" width="20" height="54" rx="2"/>'
      + '<rect x="220" y="56" width="30" height="40" rx="2"/>'
      + '<rect x="256" y="48" width="22" height="48" rx="2"/>'
      + '<rect x="282" y="64" width="16" height="32" rx="2"/>'
      + '</g>'
      + '<g fill="#8fb7ee">'
      + '<rect x="18" y="64" width="22" height="32" rx="2"/>'
      + '<rect x="70" y="44" width="26" height="52" rx="2"/>'
      + '<path d="M70 44 L83 28 L96 44 Z"/>'
      + '<rect x="138" y="56" width="26" height="40" rx="2"/>'
      + '<rect x="182" y="66" width="24" height="30" rx="2"/>'
      + '<rect x="234" y="52" width="26" height="44" rx="2"/>'
      + '</g>'
      + '<g fill="#4b83d6" opacity=".9">'
      + '<rect x="0" y="78" width="54" height="18" rx="2"/>'
      + '<rect x="102" y="70" width="30" height="26" rx="2"/>'
      + '<rect x="210" y="74" width="34" height="22" rx="2"/>'
      + '</g>'
      + '<path d="M0 90 Q150 60 300 90" stroke="#5b8fd8" stroke-width="2.2" fill="none" opacity=".55"/>'
      + '<g fill="#fff" opacity=".8">'
      + '<rect x="76" y="50" width="4" height="4" rx="1"/><rect x="84" y="50" width="4" height="4" rx="1"/>'
      + '<rect x="76" y="60" width="4" height="4" rx="1"/><rect x="84" y="60" width="4" height="4" rx="1"/>'
      + '<rect x="144" y="62" width="4" height="4" rx="1"/><rect x="152" y="62" width="4" height="4" rx="1"/>'
      + '<rect x="144" y="72" width="4" height="4" rx="1"/><rect x="152" y="72" width="4" height="4" rx="1"/>'
      + '<rect x="240" y="58" width="4" height="4" rx="1"/><rect x="248" y="58" width="4" height="4" rx="1"/>'
      + '</g>'
      + '</svg>'
  };

  function mountArt() {
    document.querySelectorAll('[data-art]').forEach(function (el) {
      var key = el.getAttribute('data-art');
      if (ART[key]) el.innerHTML = ART[key];
    });
  }

  /** 后端统一返回 {code, message}，优先读 message */
  async function readError(resp) {
    try {
      const j = await resp.json();
      if (j && j.message) return j.message;
    } catch (_) { /* 不是 JSON 的响应 */ }
    return '请求失败（HTTP ' + resp.status + '）';
  }

  function setStatus(el, text, cls) {
    if (!el) return;
    el.textContent = text || '';
    el.className = 'status-msg' + (cls ? ' ' + cls : '');
  }

  /** 拉取索引概览；失败返回 null，由调用方决定怎么提示 */
  async function fetchStats() {
    try {
      const r = await fetch('/api/kb/stats');
      if (!r.ok) return null;
      return await r.json();
    } catch (_) {
      return null;
    }
  }

  /** 文件名后缀 → 小徽标文字 */
  function typeBadge(name) {
    var ext = String(name).split('.').pop().toLowerCase();
    var map = {
      pdf: 'PDF', md: 'MD', markdown: 'MD', doc: 'DOC', docx: 'DOC',
      ppt: 'PPT', pptx: 'PPT', txt: 'TXT', csv: 'CSV', html: 'HTML'
    };
    return map[ext] || 'FILE';
  }

  /**
   * 把 {文件名: 片数} 渲染成表格行（企业后台该用表格，不是一排标签）。
   * opts.delete = true 时出现"移除"按钮，按钮带 .doc-del 与 data-name 供页面绑定；
   * opts.ask = true 时出现"去提问"链接。
   */
  function renderDocTable(tbody, documents, opts) {
    opts = opts || {};
    const entries = Object.entries(documents || {});
    const total = entries.reduce((s, kv) => s + (kv[1] || 0), 0) || 1;

    if (!entries.length) {
      tbody.innerHTML = '<tr><td colspan="5" style="padding:34px 16px;text-align:center">'
        + '<span class="note">索引为空，请先上传一份文档</span></td></tr>';
      return 0;
    }

    tbody.innerHTML = entries.map(([name, n]) => {
      const pct = Math.round((n / total) * 100);
      const action = opts.delete
        ? '<button type="button" class="btn-link danger doc-del" data-name="' + escapeHtml(name)
          + '">移除</button>'
        : (opts.ask ? '<a class="btn-link" href="/chat.html">去提问</a>' : '');
      return '<tr>'
        + '<td class="c-type"><span class="tag tag-gray">' + typeBadge(name) + '</span></td>'
        + '<td class="name">' + escapeHtml(name) + '</td>'
        + '<td class="num">' + n + ' 片</td>'
        + '<td class="c-share"><div class="share"><span class="bar"><i style="width:' + pct + '%"></i></span>'
        + '<span>' + pct + '%</span></div></td>'
        + '<td>' + action + '</td>'
        + '</tr>';
    }).join('');
    return entries.length;
  }

  /* ---------- 侧栏运行状态 ----------
     三页都有侧栏，统计只在这里拉一次，页面不再各写一遍。 */

  async function hydrateSidebar() {
    const chunks = document.getElementById('sbChunks');
    const docs = document.getElementById('sbDocs');
    const live = document.getElementById('sbLive');
    if (!chunks && !docs && !live) return;

    const s = await fetchStats();
    if (!s) {
      if (live) { live.classList.add('down'); live.lastChild.textContent = ' 服务不可用'; }
      return;
    }
    if (chunks) chunks.textContent = s.totalChunks || 0;
    if (docs) docs.textContent = Object.keys(s.documents || {}).length;
  }

  document.addEventListener('DOMContentLoaded', function () {
    mountRobots();
    mountArt();
    hydrateSidebar();
  });

  // 侧栏底部的索引/文档数只在加载时拉一次，页面内删了文档就会失真，
  // 所以把 hydration 暴露出去，谁改了库谁负责刷
  return { escapeHtml, readError, setStatus, fetchStats, renderDocTable, typeBadge, robot, setBotState, hydrateSidebar };
})();