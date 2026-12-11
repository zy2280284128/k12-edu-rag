(function () {
  'use strict';

  var page = 1, size = 20, total = 0;
  var roles = [];
  var editing = null; // null=新建，否则是用户 id
  var canWrite = false;

  function esc(s) {
    return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) {
      return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c];
    });
  }

  function toast(msg) {
    var t = document.getElementById('toast');
    t.textContent = msg;
    t.classList.add('show');
    setTimeout(function () { t.classList.remove('show'); }, 2200);
  }

  function api(url, opt) {
    return fetch(url, opt || {}).then(function (r) {
      return r.text().then(function (text) {
        var body = {};
        try { body = text ? JSON.parse(text) : {}; } catch (e) { body = {}; }
        if (!r.ok) throw new Error(body.message || ('请求失败 ' + r.status));
        return body;
      });
    });
  }

  function fmt(dt) {
    if (!dt) return '—';
    return String(dt).replace('T', ' ').slice(0, 16);
  }

  function render(rows) {
    var wrap = document.getElementById('listWrap');
    if (!rows.length) {
      wrap.innerHTML = '<div class="empty">没有匹配的用户</div>';
      return;
    }
    var html = '<table><thead><tr>'
      + '<th>用户名</th><th>显示名</th><th>角色</th><th>状态</th><th>最近登录</th><th>创建时间</th><th style="width:230px">操作</th>'
      + '</tr></thead><tbody>';
    rows.forEach(function (u) {
      var roleTags = (u.roles || []).map(function (r) { return '<span class="tag">' + esc(r) + '</span>'; }).join('') || '<span class="tag gray">无角色</span>';
      var status = u.status === 1
        ? '<span class="tag green">启用</span>'
        : '<span class="tag red">停用</span>';
      if (u.lockedUntil) status += '<span class="tag red" title="锁定至 ' + esc(u.lockedUntil) + '">锁定</span>';
      var ops = canWrite
        ? '<button class="btn sm" data-act="edit" data-id="' + u.id + '">编辑</button> '
          + '<button class="btn sm" data-act="pwd" data-id="' + u.id + '">重置密码</button> '
          + '<button class="btn sm" data-act="toggle" data-id="' + u.id + '" data-status="' + u.status + '">'
          + (u.status === 1 ? '停用' : '启用') + '</button> '
          + '<button class="btn sm danger" data-act="del" data-id="' + u.id + '" data-name="' + esc(u.username) + '">删除</button>'
        : '<span class="tag gray">只读</span>';
      html += '<tr>'
        + '<td><b>' + esc(u.username) + '</b></td>'
        + '<td>' + esc(u.displayName) + '</td>'
        + '<td>' + roleTags + '</td>'
        + '<td>' + status + '</td>'
        + '<td>' + fmt(u.lastLoginAt) + '</td>'
        + '<td>' + fmt(u.createdAt) + '</td>'
        + '<td>' + ops + '</td>'
        + '</tr>';
    });
    html += '</tbody></table>';
    wrap.innerHTML = html;
  }

  function load() {
    var kw = document.getElementById('kw').value.trim();
    api('/api/auth/admin/users?keyword=' + encodeURIComponent(kw) + '&page=' + page + '&size=' + size)
      .then(function (res) {
        total = res.total || 0;
        render(res.items || []);
        var pages = Math.max(1, Math.ceil(total / size));
        document.getElementById('summary').textContent = '共 ' + total + ' 个账号 · 第 ' + page + '/' + pages + ' 页';
      })
      .catch(function (e) {
        document.getElementById('listWrap').innerHTML = '<div class="empty">' + esc(e.message) + '</div>';
      });
  }

  function openDialog(user) {
    editing = user ? user.id : null;
    // 注意：列表接口不返回角色 id，只有 code，这里用 code 反查 id
    var selected = user ? (user.roles || []) : [];
    document.getElementById('dlgTitle').textContent = user ? ('编辑用户 · ' + user.username) : '新建用户';
    document.getElementById('fUsername').value = user ? user.username : '';
    document.getElementById('fUsername').disabled = !!user;
    document.getElementById('fDisplay').value = user ? user.displayName : '';
    document.getElementById('fEmail').value = user ? (user.email || '') : '';
    document.getElementById('fPhone').value = user ? (user.phone || '') : '';
    document.getElementById('fStatus').value = user ? String(user.status) : '1';
    document.getElementById('pwdRow').style.display = user ? 'none' : 'flex';
    document.getElementById('fPassword').value = '';

    var box = document.getElementById('roleChecks');
    box.innerHTML = roles.map(function (r) {
      var on = selected.indexOf(r.code) >= 0 ? ' checked' : '';
      return '<label style="width:auto"><input type="checkbox" value="' + r.id + '"' + on + ' />' + esc(r.name) + '（' + esc(r.code) + '）</label>';
    }).join('');

    document.getElementById('mask').classList.add('show');
  }

  function closeDialog() {
    document.getElementById('mask').classList.remove('show');
  }

  function save() {
    var selectedRoles = Array.prototype.slice
      .call(document.querySelectorAll('#roleChecks input:checked'))
      .map(function (el) { return Number(el.value); });

    var payload = {
      displayName: document.getElementById('fDisplay').value.trim(),
      email: document.getElementById('fEmail').value.trim(),
      phone: document.getElementById('fPhone').value.trim(),
      status: Number(document.getElementById('fStatus').value),
      roleIds: selectedRoles
    };
    var btn = document.getElementById('dlgSave');
    btn.disabled = true;

    var req;
    if (editing) {
      req = api('/api/auth/admin/users/' + editing, {
        method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload)
      });
    } else {
      payload.username = document.getElementById('fUsername').value.trim();
      payload.password = document.getElementById('fPassword').value;
      req = api('/api/auth/admin/users', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload)
      });
    }

    req.then(function () {
      closeDialog();
      toast(editing ? '已保存' : '用户已创建');
      load();
    }).catch(function (e) {
      toast(e.message);
    }).finally(function () { btn.disabled = false; });
  }

  function onTableClick(e) {
    var btn = e.target.closest('button[data-act]');
    if (!btn) return;
    var id = btn.getAttribute('data-id');
    var act = btn.getAttribute('data-act');

    if (act === 'edit') {
      api('/api/auth/admin/users?keyword=&page=1&size=100').then(function (res) {
        var u = (res.items || []).filter(function (x) { return String(x.id) === id; })[0];
        if (u) openDialog(u);
      });
      return;
    }
    if (act === 'pwd') {
      var pwd = prompt('输入新密码（至少 8 位，含字母和数字）：');
      if (!pwd) return;
      api('/api/auth/admin/users/' + id + '/reset-password', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ newPassword: pwd })
      }).then(function () { toast('已重置，该用户需重新登录'); })
        .catch(function (err) { toast(err.message); });
      return;
    }
    if (act === 'toggle') {
      var status = Number(btn.getAttribute('data-status')) === 1 ? 0 : 1;
      api('/api/auth/admin/users/' + id, {
        method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ status: status })
      }).then(function () { toast(status === 1 ? '已启用' : '已停用，在线会话已失效'); load(); })
        .catch(function (err) { toast(err.message); });
      return;
    }
    if (act === 'del') {
      var name = btn.getAttribute('data-name');
      if (!confirm('确认删除用户「' + name + '」？该操作不可撤销。')) return;
      api('/api/auth/admin/users/' + id, { method: 'DELETE' })
        .then(function () { toast('已删除'); load(); })
        .catch(function (err) { toast(err.message); });
    }
  }

  document.addEventListener('DOMContentLoaded', function () {
    if (window.Auth) {
      window.Auth.ready().then(function (me) {
        document.getElementById('who').textContent = me.displayName + ' · ' + (me.roles || []).join(',');
        canWrite = window.Auth.can('admin:user:write');
        document.getElementById('btnNew').style.display = canWrite ? '' : 'none';
        return api('/api/auth/admin/roles');
      }).then(function (rs) {
        roles = rs || [];
        load();
      });
    }

    document.getElementById('listWrap').addEventListener('click', onTableClick);
    document.getElementById('btnSearch').onclick = function () { page = 1; load(); };
    document.getElementById('kw').addEventListener('keydown', function (e) {
      if (e.key === 'Enter') { page = 1; load(); }
    });
    document.getElementById('btnNew').onclick = function () { openDialog(null); };
    document.getElementById('dlgCancel').onclick = closeDialog;
    document.getElementById('dlgSave').onclick = save;
    document.getElementById('prevPage').onclick = function () {
      if (page > 1) { page--; load(); }
    };
    document.getElementById('nextPage').onclick = function () {
      if (page * size < total) { page++; load(); }
    };
  });
})();