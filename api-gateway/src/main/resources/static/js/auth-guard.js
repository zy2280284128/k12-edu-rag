/*
 * 登录态守卫：所有页面在业务脚本之前引入。
 * 做四件事：
 *   1) 给所有写请求补 X-CSRF-Token（token 在 Cookie 里，JS 可读那一份）；
 *   2) 任何接口返回 401 直接回登录页，避免"页面在、数据全空"；
 *   3) 拉一次 /api/auth/me，把顶栏用户名换成真名；
 *   4) 按权限点显隐菜单和按钮（data-perm 属性）。
 * 不做服务端验证的替代——真正的拦截在网关，这里只是体验层。
 */
(function () {
  'use strict';

  var CSRF_COOKIE = 'airag_csrf';
  var currentPath = location.pathname + location.search;

  function readCookie(name) {
    var parts = document.cookie ? document.cookie.split('; ') : [];
    for (var i = 0; i < parts.length; i++) {
      var kv = parts[i].split('=');
      if (kv[0] === name) return decodeURIComponent(kv.slice(1).join('='));
    }
    return '';
  }

  function toLogin() {
    if (location.pathname === '/login.html') return;
    location.replace('/login.html?next=' + encodeURIComponent(currentPath));
  }

  var origFetch = window.fetch ? window.fetch.bind(window) : null;
  if (origFetch) {
    window.fetch = function (input, init) {
      init = init || {};
      var url = typeof input === 'string' ? input : (input && input.url) || '';
      var method = (init.method || (input && input.method) || 'GET').toUpperCase();
      var isApi = url.indexOf('/api/') === 0;

      if (isApi && method !== 'GET' && method !== 'HEAD') {
        var headers = new Headers(init.headers || {});
        var token = readCookie(CSRF_COOKIE);
        if (token) headers.set('X-CSRF-Token', token);
        init.headers = headers;
      }
      if (isApi && !init.credentials) init.credentials = 'same-origin';

      return origFetch(input, init).then(function (res) {
        if (res.status === 401 && url.indexOf('/api/auth/') !== 0) toLogin();
        return res;
      });
    };
  }

  // 上传用 XHR（要进度条），fetch 的包装覆盖不到它，单独包一层：open 记方法，send 补头
  if (window.XMLHttpRequest) {
    var origOpen = XMLHttpRequest.prototype.open;
    var origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      this.__method = (method || 'GET').toUpperCase();
      this.__url = url || '';
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      try {
        if (this.__url && this.__url.indexOf('/api/') === 0 &&
            this.__method !== 'GET' && this.__method !== 'HEAD') {
          var t = readCookie(CSRF_COOKIE);
          if (t) this.setRequestHeader('X-CSRF-Token', t);
        }
      } catch (e) { /* 已被其他库占用时忽略，让请求照常发出并由服务端 403 */ }
      return origSend.apply(this, arguments);
    };
  }

  var state = { me: null, perms: [] };

  function can(code) {
    if (!code) return true;
    if (!state.me) return false;
    if (state.perms.indexOf('*') >= 0) return true;
    return state.perms.indexOf(code) >= 0;
  }

  function applyPerms() {
    var nodes = document.querySelectorAll('[data-perm]');
    for (var i = 0; i < nodes.length; i++) {
      var need = nodes[i].getAttribute('data-perm');
      if (!can(need)) nodes[i].style.display = 'none';
    }
    collapseEmptyGroups();
  }

  // 导航项全被藏掉时，分组标题和空 nav 也不该留在左侧（否则只剩一个孤零零的"主导航"）
  function collapseEmptyGroups() {
    document.querySelectorAll('.side-group').forEach(function (g) {
      var nav = g.nextElementSibling;
      if (!nav || !nav.classList || !nav.classList.contains('side-nav')) return;
      var visible = Array.prototype.some.call(nav.querySelectorAll('a'), function (a) {
        return a.style.display !== 'none';
      });
      if (!visible) {
        g.style.display = 'none';
        g.setAttribute('data-collapsed', '1');
        nav.style.display = 'none';
      }
    });
  }

  /*
   * 自助改密对话框。
   * 后端 POST /api/auth/password 早就有了，但页面上从来没有入口，
   * 想让用户改密码只能去数据库改 bcrypt 串——等于没有这个功能。
   * 这里用内联样式临时搭一层，避免为了一个弹窗再去改 8 个页面的 CSS。
   */
  function openPasswordDialog() {
    if (document.getElementById('pwdDlg')) return;

    var mask = document.createElement('div');
    mask.id = 'pwdDlg';
    mask.style.cssText = 'position:fixed;inset:0;z-index:9999;background:rgba(15,23,42,.45);'
      + 'display:flex;align-items:center;justify-content:center;padding:16px';

    var box = document.createElement('div');
    box.style.cssText = 'width:100%;max-width:360px;background:#fff;border-radius:14px;padding:20px;'
      + 'box-shadow:0 20px 50px rgba(15,23,42,.25);font-size:14px;color:#0f172a';
    box.innerHTML = '<div style="font-size:15px;font-weight:600;margin-bottom:4px">修改密码</div>'
      + '<div style="font-size:12px;color:#64748b;margin-bottom:14px">改完会用新密码重新登录</div>'
      + '<label style="display:block;font-size:12px;color:#475569;margin-bottom:4px">当前密码</label>'
      + '<input id="pwdOld" type="password" autocomplete="current-password" style="width:100%;box-sizing:border-box;padding:9px 10px;border:1px solid #d7dee8;border-radius:8px;margin-bottom:10px">'
      + '<label style="display:block;font-size:12px;color:#475569;margin-bottom:4px">新密码（至少 8 位，含字母和数字）</label>'
      + '<input id="pwdNew" type="password" autocomplete="new-password" style="width:100%;box-sizing:border-box;padding:9px 10px;border:1px solid #d7dee8;border-radius:8px;margin-bottom:10px">'
      + '<label style="display:block;font-size:12px;color:#475569;margin-bottom:4px">再输一次</label>'
      + '<input id="pwdNew2" type="password" autocomplete="new-password" style="width:100%;box-sizing:border-box;padding:9px 10px;border:1px solid #d7dee8;border-radius:8px">'
      + '<div id="pwdMsg" style="font-size:12px;color:#dc2626;min-height:18px;margin-top:8px"></div>'
      + '<div style="display:flex;gap:8px;justify-content:flex-end;margin-top:6px">'
      + '<button type="button" id="pwdCancel" style="padding:8px 14px;border:1px solid #d7dee8;background:#fff;border-radius:8px;cursor:pointer">取消</button>'
      + '<button type="button" id="pwdOk" style="padding:8px 14px;border:0;background:#2563eb;color:#fff;border-radius:8px;cursor:pointer">确认修改</button>'
      + '</div>';

    mask.appendChild(box);
    document.body.appendChild(mask);

    var msg = document.getElementById('pwdMsg');
    document.getElementById('pwdCancel').onclick = function () { mask.remove(); };
    mask.addEventListener('click', function (e) { if (e.target === mask) mask.remove(); });

    document.getElementById('pwdOk').onclick = function () {
      var oldPwd = document.getElementById('pwdOld').value;
      var p1 = document.getElementById('pwdNew').value;
      var p2 = document.getElementById('pwdNew2').value;
      if (!oldPwd) { msg.textContent = '请输入当前密码'; return; }
      if (p1.length < 8) { msg.textContent = '新密码至少 8 位'; return; }
      if (p1 !== p2) { msg.textContent = '两次输入的新密码不一致'; return; }
      msg.style.color = '#64748b';
      msg.textContent = '提交中…';
      fetch('/api/auth/password', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ oldPassword: oldPwd, newPassword: p1 })
      }).then(function (r) {
        return r.json().catch(function () { return {}; }).then(function (body) {
          if (!r.ok) throw new Error(body.message || ('修改失败（' + r.status + '）'));
          return body;
        });
      }).then(function () {
        msg.style.color = '#16a34a';
        msg.textContent = '已修改，正在跳转登录页…';
        setTimeout(function () { location.replace('/login.html'); }, 900);
      }).catch(function (e) {
        msg.style.color = '#dc2626';
        msg.textContent = e.message || '修改失败';
      });
    };
  }

  function renderUser(me) {
    var name = me.displayName || me.username;
    var initial = (name || '?').trim().charAt(0).toUpperCase();

    document.querySelectorAll('.who-name').forEach(function (el) { el.textContent = name; });
    document.querySelectorAll('.avatar-chip, .topbar-avatar').forEach(function (el) {
      el.textContent = initial;
      el.title = name + '（' + (me.roles || []).join(',') + '）';
    });

    // 顶栏右上角加"改密 / 退出"
    var host = document.querySelector('.topbar-right');
    if (host && !document.getElementById('logoutBtn')) {
      var pwd = document.createElement('button');
      pwd.id = 'pwdBtn';
      pwd.type = 'button';
      pwd.className = 'icon-btn';
      pwd.title = '修改密码';
      pwd.textContent = '改密';
      pwd.style.fontSize = '12px';
      pwd.onclick = openPasswordDialog;
      host.appendChild(pwd);

      var btn = document.createElement('button');
      btn.id = 'logoutBtn';
      btn.type = 'button';
      btn.className = 'icon-btn';
      btn.title = '退出登录';
      btn.textContent = '退出';
      btn.style.fontSize = '12px';
      btn.onclick = function () {
        fetch('/api/auth/logout', { method: 'POST' }).finally(function () {
          location.replace('/login.html');
        });
      };
      host.appendChild(btn);
    }

    // 左侧导航补"系统管理"分组（只有管理员看得到）
    var nav = document.querySelector('.side-nav');
    if (nav && (can('admin:user:read') || can('admin:role:read') || can('admin:audit:read'))) {
      if (!document.getElementById('adminNav')) {
        var group = document.createElement('div');
        group.className = 'side-group';
        group.id = 'adminNav';
        group.textContent = '系统管理';
        nav.parentNode.insertBefore(group, nav.nextSibling);

        var sub = document.createElement('nav');
        sub.className = 'side-nav';
        var links = [];
        if (can('admin:user:read')) links.push(['/admin/users.html', '用户管理']);
        if (can('admin:role:read')) links.push(['/admin/roles.html', '角色权限']);
        if (can('admin:audit:read')) links.push(['/admin/audit.html', '审计日志']);
        links.forEach(function (kv) {
          var a = document.createElement('a');
          a.href = kv[0];
          a.textContent = kv[1];
          if (location.pathname === kv[0]) a.className = 'active';
          sub.appendChild(a);
        });
        nav.parentNode.insertBefore(sub, group.nextSibling);
      }
    }
    applyPerms();
  }

  window.Auth = {
    can: can,
    get me() { return state.me; },
    /**
     * 页面脚本可以 await Auth.ready() 再渲染，保证权限判断用的是真数据
     */
    ready: function () {
      return fetch('/api/auth/me', { headers: { 'Accept': 'application/json' } })
        .then(function (r) {
          if (!r.ok) throw new Error('unauthorized');
          return r.json();
        })
        .then(function (me) {
          state.me = me;
          state.perms = me.perms || [];
          renderUser(me);
          return me;
        })
        .catch(function () { toLogin(); });
    }
  };

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', function () { window.Auth.ready(); });
  } else {
    window.Auth.ready();
  }
})();