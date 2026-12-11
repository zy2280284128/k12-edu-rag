(function () {
  'use strict';

  var form = document.getElementById('loginForm');
  var errBox = document.getElementById('err');
  var btn = document.getElementById('submit');

  function nextUrl() {
    var q = new URLSearchParams(location.search);
    var next = q.get('next') || '';
    // 只允许站内相对路径，防止 next=//evil.com 这类跳转被拿来做钓鱼
    if (!next.startsWith('/') || next.startsWith('//')) return '/index.html';
    return next;
  }

  function show(msg) {
    errBox.textContent = msg || '';
  }

  /**
   * 登录后去哪：显式带了 next 就听它的（页面守卫会再兜一次），
   * 否则按角色的菜单权限挑第一个能进的页面——
   * 访客没有"工作台"，没必要先跳过去再被 303 弹回来。
   */
  function landing() {
    var explicit = new URLSearchParams(location.search).get('next');
    if (explicit) { location.replace(nextUrl()); return; }
    fetch('/api/auth/me', { credentials: 'same-origin' })
      .then(function (r) { return r.json(); })
      .then(function (me) {
        var p = me.perms || [];
        var order = [['menu:console', '/index.html'], ['menu:chat', '/chat.html'],
                     ['menu:cs', '/cs.html'], ['menu:kb', '/knowledge.html'], ['menu:eval', '/ops.html']];
        for (var i = 0; i < order.length; i++) {
          if (p.indexOf(order[i][0]) >= 0) { location.replace(order[i][1]); return; }
        }
        location.replace('/chat.html');
      })
      .catch(function () { location.replace(nextUrl()); });
  }

  form.addEventListener('submit', function (e) {
    e.preventDefault();
    var username = document.getElementById('username').value.trim();
    var password = document.getElementById('password').value;
    if (!username || !password) {
      show('请填写账号和密码');
      return;
    }

    btn.disabled = true;
    btn.textContent = '登录中…';
    show('');

    fetch('/api/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'same-origin',
      body: JSON.stringify({ username: username, password: password })
    }).then(function (res) {
      return res.text().then(function (text) {
        var body = {};
        try { body = text ? JSON.parse(text) : {}; } catch (e) { body = {}; }
        if (res.ok) {
          landing();
          return;
        }
        if (res.status === 401) show('用户名或密码错误');
        else if (res.status === 403) show(body.message || '账号已停用，请联系管理员');
        else if (res.status === 423) show(body.message || '账号已锁定，请稍后再试');
        else show(body.message || ('登录失败（' + res.status + '）'));
        btn.disabled = false;
        btn.textContent = '登 录';
      });
    }).catch(function () {
      show('网络异常，无法连接服务');
      btn.disabled = false;
      btn.textContent = '登 录';
    });
  });
})();