(function () {
  'use strict';

  var mode = 'audit';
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
    return String(dt).replace('T', ' ').slice(0, 19);
  }

  function status(text, kind) {
    var el = document.getElementById('status');
    el.textContent = text || '';
    el.className = 'status' + (kind ? ' ' + kind : '');
  }

  /** 当前筛选条件 → query string（两个 tab 共用，导出也用同一份） */
  function conditions() {
    var q = [];
    function add(k, v) {
      if (v != null && String(v).trim() !== '') q.push(k + '=' + encodeURIComponent(String(v).trim()));
    }
    add('keyword', document.getElementById('keyword').value);
    add('from', document.getElementById('from').value);
    add('to', document.getElementById('to').value);
    if (mode === 'audit') {
      var act = document.getElementById('actionSel').value;
      // 后端按前缀匹配：user 命中 user.create / user.update，写 "user." 也行
      add('action', act);
      add('result', document.getElementById('resultSel').value);
    } else {
      var res = document.getElementById('resultSel').value;
      if (res === 'SUCCESS') add('result', 'success');
      else if (res === 'FAIL') add('result', 'fail');
    }
    return q;
  }

  function load() {
    var base = mode === 'audit' ? '/api/auth/admin/audit' : '/api/auth/admin/login-logs';
    document.getElementById('title').textContent = mode === 'audit' ? '操作审计' : '登录日志';
    document.getElementById('desc').textContent = mode === 'audit'
      ? '谁在什么时候改了什么，全部落库'
      : '成功与失败都记录：失败原因、来源 IP、耗时';
    document.getElementById('actionSel').disabled = mode !== 'audit';
    document.getElementById('tabAudit').classList.toggle('primary', mode === 'audit');
    document.getElementById('tabLogin').classList.toggle('primary', mode === 'login');

    var qs = conditions().concat(['page=' + page, 'size=' + size]).join('&');
    status('加载中…');

    fetch(base + '?' + qs).then(function (r) {
      if (!r.ok) throw new Error('加载失败 ' + r.status);
      return r.json();
    }).then(function (d) {
      var rows = d.rows || [];
      totalPages = d.pages || 1;
      document.getElementById('pagerInfo').textContent =
        '第 ' + (d.page || 1) + ' / ' + totalPages + ' 页 · 共 ' + (d.total || 0) + ' 条';
      document.getElementById('prev').disabled = (d.page || 1) <= 1;
      document.getElementById('next').disabled = (d.page || 1) >= totalPages;
      status('');

      var wrap = document.getElementById('listWrap');
      if (!rows.length) {
        wrap.innerHTML = '<div class="empty">没有符合条件的记录</div>';
        return;
      }
      var html;
      if (mode === 'audit') {
        html = '<table><thead><tr><th>时间</th><th>操作人</th><th>动作</th><th>对象</th><th>结果</th><th>详情</th><th>IP</th></tr></thead><tbody>';
        rows.forEach(function (r) {
          var res = r.result === 'FAIL'
            ? '<span class="tag red">失败</span>'
            : (r.result ? '<span class="tag green">' + esc(r.result) + '</span>' : '—');
          html += '<tr><td>' + fmt(r.createdAt) + '</td><td>' + esc(r.username || ('#' + r.userId)) + '</td>'
            + '<td class="mono">' + esc(r.action) + '</td>'
            + '<td>' + esc(r.targetType || '') + ' ' + esc(r.targetId || '') + '</td>'
            + '<td>' + res + '</td>'
            + '<td class="wrap mono">' + esc(r.detail || '') + '</td>'
            + '<td>' + esc(r.ip || '') + '</td></tr>';
        });
      } else {
        html = '<table><thead><tr><th>时间</th><th>账号</th><th>结果</th><th>原因</th><th>IP</th><th>耗时</th></tr></thead><tbody>';
        rows.forEach(function (r) {
          var res = r.success === 1 ? '<span class="tag green">成功</span>' : '<span class="tag red">失败</span>';
          html += '<tr><td>' + fmt(r.createdAt) + '</td><td>' + esc(r.username) + '</td>'
            + '<td>' + res + '</td><td>' + esc(r.reason || '') + '</td>'
            + '<td>' + esc(r.ip || '') + '</td><td>' + (r.costMs == null ? '—' : r.costMs + ' ms') + '</td></tr>';
        });
      }
      html += '</tbody></table>';
      wrap.innerHTML = html;
    }).catch(function (e) {
      status(e.message, 'err');
      document.getElementById('listWrap').innerHTML = '<div class="empty">' + esc(e.message) + '</div>';
    });
  }

  function search() {
    page = 1;
    load();
  }

  document.addEventListener('DOMContentLoaded', function () {
    if (window.Auth) {
      window.Auth.ready().then(function (me) {
        document.getElementById('who').textContent = me.displayName + ' · ' + (me.roles || []).join(',');
        load();
      });
    } else {
      load();
    }

    document.getElementById('tabAudit').onclick = function () { mode = 'audit'; search(); };
    document.getElementById('tabLogin').onclick = function () { mode = 'login'; search(); };
    document.getElementById('search').onclick = search;
    document.getElementById('reset').onclick = function () {
      document.getElementById('keyword').value = '';
      document.getElementById('actionSel').value = '';
      document.getElementById('resultSel').value = '';
      document.getElementById('from').value = '';
      document.getElementById('to').value = '';
      search();
    };
    document.getElementById('prev').onclick = function () {
      if (page > 1) { page--; load(); }
    };
    document.getElementById('next').onclick = function () {
      if (page < totalPages) { page++; load(); }
    };
    document.getElementById('pageSize').onchange = function (e) {
      size = parseInt(e.target.value, 10) || 20;
      search();
    };
    document.getElementById('exportBtn').onclick = function () {
      // 导出走同一个条件集，只是不分页：默认取服务端上限 5000 条
      var type = mode === 'audit' ? 'audit' : 'login';
      location.href = '/api/auth/admin/audit/export?type=' + type + '&' + conditions().join('&');
    };
    // 回车即查
    document.getElementById('keyword').addEventListener('keydown', function (e) {
      if (e.key === 'Enter') search();
    });
  });
})();