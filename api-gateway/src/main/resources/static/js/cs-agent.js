/* 坐席工作台
   接口：
   GET  /api/cs/stats                 工单量 / 排队 / 满意度分布
   GET  /api/cs/tickets/all           全量工单（分页 + 状态）
   POST /api/cs/tickets/{no}/status   工单流转
   GET  /api/cs/quality?days=7        问答质量（PG 视图）

   权限：网关要求 cs:ticket:handle（工单）与 cs:stats（统计），
   所以 editor / viewer 进来只会看到 403 提示，这是预期行为。 */
(function () {
  'use strict';

  var page = 1;
  var size = 20;
  var totalPages = 1;

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }

  function fmt(dt) {
    if (!dt) return '—';
    return String(dt).replace('T', ' ').slice(0, 16);
  }

  function statusText(s) {
    var map = {
      WAITING: ['排队中', 'red'],
      OFFLINE: ['已登记', 'gray'],
      HANDLING: ['处理中', 'blue'],
      RESOLVED: ['已解决', 'green'],
      CLOSED: ['已关闭', 'gray']
    };
    var v = map[s] || [s || '—', 'gray'];
    return '<span class="tag ' + v[1] + '">' + v[0] + '</span>';
  }

  function setStatus(id, text, kind) {
    var el = document.getElementById(id);
    if (!el) return;
    el.textContent = text || '';
    el.className = 'status' + (kind ? ' ' + kind : '');
  }

  /* ---------------- 概况 ---------------- */

  function loadStats() {
    fetch('/api/cs/stats').then(function (r) {
      if (r.status === 403) throw new Error('没有 cs:stats 权限');
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.json();
    }).then(function (d) {
      setStatus('statsStatus', '');
      var grid = document.getElementById('statGrid');
      grid.innerHTML = ''
        + card('工单总数', d.totalTickets, '单')
        + card('今日新增', d.todayTickets, '单')
        + card('排队中', d.waitingTickets, '单')
        + card('评价条数', d.feedbackCount, '条')
        + card('满意度均分', d.avgScore == null ? '--' : d.avgScore, '分');

      var dist = d.scoreDistribution || {};
      var total = 0;
      Object.keys(dist).forEach(function (k) { total += dist[k] || 0; });
      var html = '';
      Object.keys(dist).forEach(function (k) {
        var n = dist[k] || 0;
        var pct = total ? Math.round((n / total) * 100) : 0;
        html += '<div class="dist-row"><span>' + esc(k) + '</span>'
          + '<i style="width:' + pct + '%"></i><b>' + n + '</b></div>';
      });
      document.getElementById('scoreDist').innerHTML = total ? html : '<div class="empty">还没有评价</div>';
    }).catch(function (e) {
      setStatus('statsStatus', e.message, 'err');
      document.getElementById('statGrid').innerHTML = '<div class="stat"><div class="k">统计不可用</div><div class="v">--</div></div>';
    });
  }

  function card(k, v, unit) {
    return '<div class="stat"><div class="k">' + k + '</div><div class="v">'
      + (v == null ? '--' : v) + '<small>' + (unit || '') + '</small></div></div>';
  }

  /* ---------------- 工单 ---------------- */

  function loadTickets() {
    var st = document.getElementById('statusFilter').value;
    var qs = 'page=' + page + '&size=' + size + (st && st !== 'ALL' ? '&status=' + st : '');
    var wrap = document.getElementById('ticketWrap');

    fetch('/api/cs/tickets/all?' + qs).then(function (r) {
      if (r.status === 403) throw new Error('没有 cs:ticket:handle 权限');
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.json();
    }).then(function (d) {
      totalPages = d.pages || 1;
      document.getElementById('pagerInfo').textContent =
        '第 ' + (d.page || 1) + ' / ' + totalPages + ' 页 · 共 ' + (d.total || 0) + ' 条';
      document.getElementById('prev').disabled = (d.page || 1) <= 1;
      document.getElementById('next').disabled = (d.page || 1) >= totalPages;

      var rows = d.tickets || [];
      if (!rows.length) {
        wrap.innerHTML = '<div class="empty">没有符合条件的工单</div>';
        return;
      }
      var html = '<table><thead><tr>'
        + '<th>工单号</th><th>主题</th><th>联系方式</th><th>描述</th>'
        + '<th style="width:78px">排队</th><th style="width:92px">状态</th>'
        + '<th style="width:120px">创建时间</th><th style="width:120px">流转</th>'
        + '</tr></thead><tbody>';
      rows.forEach(function (t) {
        html += '<tr>'
          + '<td class="mono">' + esc(t.ticketNo) + '</td>'
          + '<td>' + esc(t.topic || '--') + '</td>'
          + '<td class="mono">' + esc(t.phone || '--') + '</td>'
          + '<td class="wrap">' + esc(t.detail || '') + '</td>'
          + '<td>' + (t.queueNo == null ? '—' : t.queueNo) + '</td>'
          + '<td>' + statusText(t.status) + '</td>'
          + '<td class="mono">' + fmt(t.createdAt) + '</td>'
          + '<td><select data-ticket="' + esc(t.ticketNo) + '">'
          + ['WAITING', 'HANDLING', 'RESOLVED', 'CLOSED'].map(function (s) {
              return '<option value="' + s + '"' + (s === t.status ? ' selected' : '') + '>' + s + '</option>';
            }).join('')
          + '</select></td>'
          + '</tr>';
      });
      html += '</tbody></table>';
      wrap.innerHTML = html;
    }).catch(function (e) {
      wrap.innerHTML = '<div class="empty">' + esc(e.message) + '</div>';
    });
  }

  document.addEventListener('change', function (e) {
    var sel = e.target.closest('select[data-ticket]');
    if (!sel) return;
    var no = sel.getAttribute('data-ticket');
    sel.disabled = true;
    fetch('/api/cs/tickets/' + encodeURIComponent(no) + '/status', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ status: sel.value })
    }).then(function (r) {
      return r.json().catch(function () { return {}; }).then(function (d) {
        if (!r.ok) throw new Error(d.message || ('HTTP ' + r.status));
        return d;
      });
    }).then(function () {
      loadTickets();
      loadStats();
    }).catch(function (err) {
      alert('流转失败：' + err.message);
      loadTickets();
    }).finally(function () { sel.disabled = false; });
  });

  /* ---------------- 质量 ---------------- */

  function loadQuality() {
    fetch('/api/cs/quality?days=7').then(function (r) {
      if (r.status === 403) throw new Error('没有 cs:stats 权限');
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.json();
    }).then(function (d) {
      var rows = d.rows || [];
      if (!rows.length) {
        document.getElementById('qualityWrap').innerHTML = '<div class="empty">近 7 天还没有问答记录</div>';
        return;
      }
      var cols = Object.keys(rows[0]);
      var html = '<table><thead><tr>' + cols.map(function (c) {
        return '<th>' + esc(c) + '</th>';
      }).join('') + '</tr></thead><tbody>';
      rows.forEach(function (r) {
        html += '<tr>' + cols.map(function (c) {
          var v = r[c];
          if (typeof v === 'number' && !Number.isInteger(v)) v = Math.round(v * 100) / 100;
          return '<td>' + esc(v) + '</td>';
        }).join('') + '</tr>';
      });
      html += '</tbody></table>';
      document.getElementById('qualityWrap').innerHTML = html;
    }).catch(function (e) {
      document.getElementById('qualityWrap').innerHTML = '<div class="empty">' + esc(e.message) + '</div>';
    });
  }

  document.addEventListener('DOMContentLoaded', function () {
    if (window.Auth) {
      window.Auth.ready().then(function (me) {
        document.getElementById('who').textContent = me.displayName + ' · ' + (me.roles || []).join(',');
      });
    }
    loadStats();
    loadTickets();
    loadQuality();

    document.getElementById('refreshStats').onclick = loadStats;
    document.getElementById('reloadTickets').onclick = function () { page = 1; loadTickets(); };
    document.getElementById('statusFilter').onchange = function () { page = 1; loadTickets(); };
    document.getElementById('prev').onclick = function () { if (page > 1) { page--; loadTickets(); } };
    document.getElementById('next').onclick = function () { if (page < totalPages) { page++; loadTickets(); } };
  });
})();