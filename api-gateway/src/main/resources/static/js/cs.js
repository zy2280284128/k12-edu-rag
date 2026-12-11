/* 学务客服端脚本：首屏配置 / 流式问答 / 学员档案 / 转人工 / 评价 / 会话记录。
 *
 * 数据分工（改之前先看这段）：
 *   - 问答：直接打 chat-service 的 /api/chat/stream，多传 categoryId 把范围收敛到「客服语料」。
 *     客服流程归 customer-service，生成归 chat-service，中间不再包一层。
 *   - 首屏（服务入口 / 常见问题 / 课程分类 / 信任条）：/api/cs/bootstrap，后端一份配置说了算。
 *   - 学员档案：/api/cs/student，读 MySQL 的 edu_* 四张表。
 *   - 会话记录：/api/cs/turn 回写，正文进 Redis（7 天过期）。
 *   - 工单 / 评价：/api/cs/transfer、/api/cs/feedback，进 PostgreSQL。
 *   四个来源任何一个挂了都要「局部降级」，不能整页白屏。
 *
 * 安全：服务端/模型返回的内容一律 textContent 写入，不拼 innerHTML。
 */
(function () {
  'use strict';

  var state = {
    bootstrap: null,
    categoryId: null,
    conversationId: null,
    sessions: [],
    tickets: [],
    student: null,
    faqTab: '全部',
    streaming: false,
    healthTimer: null
  };

  // ---------------------------------------------------------------- 工具

  function $(id) { return document.getElementById(id); }

  function el(tag, cls, text) {
    var n = document.createElement(tag);
    if (cls) n.className = cls;
    if (text !== undefined && text !== null) n.textContent = text;
    return n;
  }

  function svg(path, size) {
    var s = size || 15;
    var wrap = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    wrap.setAttribute('width', s);
    wrap.setAttribute('height', s);
    wrap.setAttribute('viewBox', '0 0 24 24');
    wrap.setAttribute('fill', 'none');
    wrap.setAttribute('stroke', 'currentColor');
    wrap.setAttribute('stroke-width', '2');
    wrap.innerHTML = path;   // 静态图标常量，不含外部数据
    return wrap;
  }

  var ICONS = {
    enroll: '<path d="M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8z"/>',
    course: '<rect x="3" y="3" width="18" height="18" rx="2"/><path d="M8 9h8M8 13h5"/>',
    trial: '<rect x="3" y="4" width="18" height="18" rx="2"/><path d="M16 2v4M8 2v4M3 10h18"/>',
    refund: '<path d="M3 7a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/><path d="M8 11h8M8 15h5"/>',
    progress: '<path d="M3 3v18h18"/><path d="M7 15l4-6 4 3 5-8"/>',
    account: '<rect x="3" y="11" width="18" height="11" rx="2"/><path d="M7 11V7a5 5 0 0 1 10 0v4"/>',
    material: '<path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20V2H6.5A2.5 2.5 0 0 0 4 4.5z"/>',
    feedback: '<path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/>'
  };

  // 客服头像：带耳麦的客服图标（全部头像共用，避免不同位置画得不一样）
  var HEADSET = '<path d="M4 13v-2a8 8 0 0 1 16 0v2"/>'
    + '<rect x="2" y="12.5" width="4.5" height="7" rx="2.25"/>'
    + '<rect x="17.5" y="12.5" width="4.5" height="7" rx="2.25"/>'
    + '<path d="M19.75 19.5v1a3 3 0 0 1-3 3H13"/>';

  function nowTime() {
    var d = new Date();
    return String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
  }

  function timeOf(d) {
    if (!d) return nowTime();
    return String(d.getHours()).padStart(2, '0') + ':' + String(d.getMinutes()).padStart(2, '0');
  }

  function shortTime(ms) {
    if (!ms) return '';
    var d = new Date(ms), now = new Date();
    if (d.toDateString() === now.toDateString()) return '今天 ' + timeOf(d);
    return (d.getMonth() + 1) + '-' + String(d.getDate()).padStart(2, '0') + ' ' + timeOf(d);
  }

  function toast(msg) {
    var t = $('toast');
    t.textContent = msg;
    t.classList.add('show');
    clearTimeout(t._timer);
    t._timer = setTimeout(function () { t.classList.remove('show'); }, 2200);
  }

  function newConversationId() {
    return 'c' + Date.now().toString(36) + Math.random().toString(36).slice(2, 7);
  }

  function postJson(url, body) {
    return fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    }).then(function (r) {
      if (!r.ok) throw new Error('HTTP ' + r.status);
      return r.json();
    });
  }

  function scrollToBottom() {
    var s = $('chatScroll');
    s.scrollTop = s.scrollHeight;
  }

  function clear(node) {
    while (node.firstChild) node.removeChild(node.firstChild);
    return node;
  }

  // ---------------------------------------------------------------- 首屏配置

  function loadBootstrap() {
    return fetch('/api/cs/bootstrap')
      .then(function (r) { return r.json(); })
      .then(function (b) {
        state.bootstrap = b;
        state.categoryId = b.categoryId || null;

        $('brandName').textContent = b.brand ? b.brand + ' · 学员服务中心' : '学员服务中心';
        $('brandSub').textContent = '7×24 智能学务顾问 · 人工 ' + (b.serviceHours || '09:00-21:00');
        $('agentName').textContent = b.agentName || '学务顾问 小禾';
        $('agentMeta').textContent = b.agentMeta || '平均响应 30 秒';

        var online = !!b.online;
        $('agentStatus').classList.toggle('offline', !online);
        $('agentStatusText').textContent = online ? '在线 · 智能应答中' : '非人工时段 · 可留言';
        $('onlineBox').classList.toggle('offline', !online);
        $('onlineText').textContent = online ? '服务在线' : '留言中';

        var kb = b.kb || {};
        var chunks = (kb.chunks === undefined || kb.chunks === null) ? -1 : kb.chunks;
        $('txtKb').textContent = chunks >= 0 ? chunks + ' 片' : '未就绪';
        $('chatSub').textContent = (chunks >= 0 ? '已接入 ' + chunks + ' 条学务知识' : '学务知识未就绪')
          + ' · 当前范围：' + (b.categoryId ? (b.categoryName || '客服语料') : '全库');
        if (b.notice) {
          $('noticeText').textContent = b.notice;
          $('scopeHint').textContent = '答复均标注学务依据';
        }

        renderServices(b.services || []);
        renderPromise(b.promise || []);
        renderCourseCats(b.courseCategories || []);
        renderFaqTabs(b.faqTabs || ['全部']);
        renderFaqList();
        renderWelcome(b);
      })
      .catch(function () {
        $('chatSub').textContent = '学务服务未响应，请稍后重试';
        clear($('svcGrid')).appendChild(el('div', 'empty-hint', '自助服务加载失败'));
        clear($('promiseList')).appendChild(el('div', 'empty-hint', ''));
      });
  }

  function renderWelcome(b) {
    var inner = clear($('chatInner'));

    var trust = b.trust || [];
    if (trust.length) {
      var bar = el('div', 'trust-bar');
      trust.forEach(function (t) {
        var item = el('div', 'trust-item');
        var num = el('span', 'trust-num', t.num || '');
        if (t.unit) num.appendChild(el('small', null, ' ' + t.unit));
        item.appendChild(num);
        item.appendChild(el('span', 'trust-label', t.label || ''));
        bar.appendChild(item);
      });
      inner.appendChild(bar);
    }

    var card = el('div', 'welcome');
    card.appendChild(el('h3', null, (b.welcome && b.welcome[0]) || ('您好，我是' + (b.agentName || '学务顾问'))));
    card.appendChild(el('p', null, (b.welcome && b.welcome[1])
      || '可为您解答课程报名、选课试听、退费发票、学习进度与账号问题。'));

    var chips = el('div', 'welcome-chips');
    (b.welcomeChips || []).forEach(function (c) {
      var btn = el('button', 'chip', c.label || c.q || '');
      btn.type = 'button';
      btn.title = c.q || '';
      btn.addEventListener('click', function () { ask(c.q || c.label); });
      chips.appendChild(btn);
    });
    if (chips.childNodes.length) card.appendChild(chips);
    inner.appendChild(card);
  }

  function renderServices(list) {
    var box = clear($('svcGrid'));
    if (!list.length) {
      box.appendChild(el('div', 'empty-hint', '暂无自助服务'));
      return;
    }
    list.forEach(function (s) {
      var btn = el('button', 'svc-item');
      btn.type = 'button';
      var ico = el('div', 'svc-icon');
      ico.appendChild(svg(ICONS[s.icon] || ICONS.enroll, 19));
      btn.appendChild(ico);
      btn.appendChild(el('span', null, s.label || ''));
      btn.title = s.q || s.label || '';
      btn.addEventListener('click', function () { ask(s.q || s.label); });
      box.appendChild(btn);
    });
  }

  function renderPromise(list) {
    var box = clear($('promiseList'));
    list.forEach(function (text) {
      var row = el('div', 'promise-item');
      row.appendChild(svg('<path d="M20 6 9 17l-5-5"/>', 15));
      row.appendChild(el('span', null, text));
      box.appendChild(row);
    });
  }

  function renderCourseCats(groups) {
    var box = clear($('catBlock'));
    if (!groups.length) {
      box.appendChild(el('div', 'empty-hint', '暂无课程分类'));
      return;
    }
    groups.forEach(function (g) {
      var wrap = el('div', 'cat-group');
      wrap.appendChild(el('div', 'cat-name', g.name || ''));
      var chips = el('div', 'cat-chips');
      (g.items || []).forEach(function (it) {
        var btn = el('button', 'cat-chip', it.label || '');
        btn.type = 'button';
        btn.title = it.q || '';
        btn.addEventListener('click', function () { ask(it.q || it.label); });
        chips.appendChild(btn);
      });
      wrap.appendChild(chips);
      box.appendChild(wrap);
    });
  }

  function renderFaqTabs(tabs) {
    var box = clear($('faqTabs'));
    tabs.forEach(function (name) {
      var btn = el('button', 'faq-tab' + (name === state.faqTab ? ' active' : ''), name);
      btn.type = 'button';
      btn.addEventListener('click', function () {
        state.faqTab = name;
        Array.prototype.forEach.call(box.children, function (b) {
          b.classList.toggle('active', b.textContent === name);
        });
        renderFaqList();
      });
      box.appendChild(btn);
    });
  }

  function renderFaqList() {
    var box = clear($('faqList'));
    var all = (state.bootstrap && state.bootstrap.faq) || [];
    var list = state.faqTab === '全部' ? all : all.filter(function (f) { return f.tag === state.faqTab; });
    if (!list.length) {
      box.appendChild(el('div', 'empty-hint', '该分类下暂无问题'));
      return;
    }
    list.slice(0, 8).forEach(function (f, i) {
      var btn = el('button', 'faq-item');
      btn.type = 'button';
      btn.appendChild(el('span', 'faq-num', String(i + 1)));
      var q = el('span', 'q', f.q || '');
      if (f.isNew) q.appendChild(el('span', 'new-tag', '新'));
      btn.appendChild(q);
      btn.addEventListener('click', function () { ask(f.q); });
      box.appendChild(btn);
    });
  }

  // ---------------------------------------------------------------- 学员档案（MySQL）

  function looksLikeKey(text) {
    return /^1[3-9]\d{9}$/.test(text) || /^QH\d{6,}$/i.test(text);
  }

  function queryStudent(keyword) {
    keyword = (keyword || '').trim();
    var body = $('stuBody');
    if (!keyword) {
      clear(body).appendChild(el('div', 'empty-hint', '请输入学员号或手机号'));
      return Promise.resolve(null);
    }
    clear(body).appendChild(el('div', 'empty-hint', '查询中…'));

    return fetch('/api/cs/student?keyword=' + encodeURIComponent(keyword))
      .then(function (r) { return r.json(); })
      .then(function (d) {
        clear(body);
        if (!d || !d.found) {
          state.student = null;
          $('stuName').textContent = '未查到学员';
          $('stuTag').textContent = (d && d.reason) || '换个学员号或手机号试试';
          $('stuAvatar').textContent = '学';
          $('vipBadge').style.display = 'none';
          body.appendChild(el('div', 'empty-hint', '可以确认一下号码，或直接问我要报名流程。'));
          return null;
        }

        state.student = d;
        $('stuName').textContent = d.name || d.studentNo || '学员';
        $('stuTag').textContent = (d.level || '学员') + (d.memberUntil ? ' · 有效期至 ' + String(d.memberUntil).replace(/-/g, '.') : '');
        $('stuAvatar').textContent = (d.name || '学').charAt(0);
        // 顶部徽标只在查到学员后出现，不写死任何环境说明
        if (d.level) {
          $('vipBadge').textContent = d.level;
          $('vipBadge').style.display = '';
        } else {
          $('vipBadge').style.display = 'none';
        }

        body.appendChild(row('学员号', d.studentNo || '-'));
        body.appendChild(row('手机号', d.phone || '-'));
        body.appendChild(row('剩余课时', (d.remainingLessons || 0) + ' 节'));
        body.appendChild(row('在学课程', (d.activeCount || 0) + ' 门'));
        if (d.lastOrder) {
          var o = d.lastOrder;
          var ord = el('div', 'p-order');
          ord.appendChild(el('span', null, '最近缴费 '));
          ord.appendChild(el('b', null, (o.amount || 0) + ' 元'));
          ord.appendChild(el('span', null, ' · ' + (o.paidAt ? String(o.paidAt).replace('T', ' ').slice(0, 10) : '')
            + ' · 发票' + (o.invoice === 'ISSUED' ? '已开' : '未开')));
          body.appendChild(ord);
        }

        var courses = d.courses || [];
        if (courses.length) {
          var wrap = el('div', 'p-courses');
          courses.slice(0, 3).forEach(function (c) {
            var card = el('div', 'p-course');
            var top = el('div', 'pc-top');
            top.appendChild(el('b', null, c.name || ''));
            top.appendChild(el('span', 'pc-tag' + (c.status === 'FINISHED' ? ' done' : ''),
              c.status === 'FINISHED' ? '已结课' : c.remaining + ' 节'));
            card.appendChild(top);

            var bar = el('div', 'pc-bar');
            var fill = el('i');
            fill.style.width = Math.max(2, Math.min(100, Number(c.progress) || 0)) + '%';
            bar.appendChild(fill);
            card.appendChild(bar);

            var meta = el('div', 'pc-meta');
            meta.appendChild(el('span', null, '进度 ' + (c.progress || 0) + '%'));
            if (c.teacher) meta.appendChild(el('span', null, c.teacher));
            card.appendChild(meta);
            wrap.appendChild(card);
          });
          body.appendChild(wrap);
        }

        if (d.insight) body.appendChild(el('div', 'p-insight', d.insight));

        var askBtn = el('button', 'link-btn', '就我的课时安排问一下 →');
        askBtn.type = 'button';
        askBtn.addEventListener('click', function () { askStudentContext(); });
        body.appendChild(askBtn);
        return d;
      })
      .catch(function () {
        clear(body).appendChild(el('div', 'empty-hint', '查询失败：学员库（MySQL）暂不可用'));
        return null;
      });
  }

  function row(label, value) {
    var line = el('div', 'p-line');
    line.appendChild(el('span', null, label));
    line.appendChild(el('b', null, value));
    return line;
  }

  /** 把学员卡里的真实数字带进提问，模型才能结合学务规则给建议 */
  function askStudentContext() {
    var d = state.student;
    if (!d) { ask('我的学习进度怎么查看？'); return; }
    var active = (d.courses || []).filter(function (c) { return c.status !== 'FINISHED'; });
    var names = active.map(function (c) { return c.name + '剩余 ' + c.remaining + ' 节'; }).join('，');
    ask('我是' + d.studentNo + '（' + d.name + '），' + (d.level || '学员')
      + '，目前' + (names ? names : '暂无在学课程') + '。请问接下来怎么安排学习和补课比较合适？');
  }

  // ---------------------------------------------------------------- 会话列表（Redis）

  function loadSessions() {
    return fetch('/api/cs/sessions?limit=20')
      .then(function (r) { return r.json(); })
      .then(function (d) {
        state.sessions = d.sessions || [];
        renderSessions();
      })
      .catch(function () { /* Redis 挂了：会话记录空着，不影响问答 */ });
  }

  function renderSessions() {
    var box = clear($('historyList'));
    if (!state.sessions.length) {
      box.appendChild(el('div', 'empty-hint', '还没有会话'));
      return;
    }
    state.sessions.forEach(function (s) {
      var item = el('button', 'history-item' + (s.id === state.conversationId ? ' active' : ''));
      item.type = 'button';
      item.appendChild(el('span', 'h-title', s.title || '新会话'));
      item.appendChild(el('span', 'h-time', shortTime(s.updatedAt)));
      item.addEventListener('click', function () { openSession(s.id); });
      box.appendChild(item);
    });
  }

  function openSession(id) {
    if (state.streaming) { toast('正在回答，稍等一下'); return; }
    fetch('/api/cs/sessions/' + encodeURIComponent(id))
      .then(function (r) { return r.json(); })
      .then(function (d) {
        state.conversationId = id;
        var inner = clear($('chatInner'));
        (d.messages || []).forEach(function (m) {
          if (m.role === 'user') {
            appendUser(m.text, m.ts ? new Date(m.ts) : null);
          } else {
            var msg = appendAi('');
            msg.finalText = m.text || '';      // finishAi 会清空气泡再重写，历史消息必须先落原文
            finishAi(msg, m.citations || [], !!m.fallback, m.latencyMs || 0);
          }
        });
        if (!inner.childNodes.length) renderWelcome(state.bootstrap || {});
        scrollToBottom();
        renderSessions();
        loadTickets();
      })
      .catch(function () { toast('会话读取失败'); });
  }

  function deleteCurrentSession() {
    var id = state.conversationId;
    if (!id) { renderWelcome(state.bootstrap || {}); return; }
    fetch('/api/cs/sessions/' + encodeURIComponent(id), { method: 'DELETE' })
      .then(function () {
        toast('已清空当前会话');
        state.conversationId = newConversationId();
        renderWelcome(state.bootstrap || {});
        loadSessions();
        renderTickets([]);
      })
      .catch(function () { toast('清空失败：会话服务不可用'); });
  }

  // ---------------------------------------------------------------- 消息渲染

  function appendUser(text, when) {
    var wrap = el('div', 'msg msg-user');
    wrap.appendChild(el('div', 'bubble-user', text));
    wrap.appendChild(el('div', 'msg-meta', timeOf(when) + ' · 已读'));
    $('chatInner').appendChild(wrap);
    scrollToBottom();
  }

  /** 建一条 AI 消息骨架，返回可继续填充的节点集合 */
  function appendAi(text) {
    var wrap = el('div', 'msg msg-ai');
    var avatar = el('div', 'ai-avatar');
    avatar.appendChild(svg(HEADSET, 19));
    var main = el('div', 'ai-main');
    var head = el('div', 'ai-head');
    head.appendChild(el('span', 'ai-name',
      ((state.bootstrap && state.bootstrap.agentName) || '学务顾问 小禾')));
    var time = el('span', 'ai-time', nowTime());
    head.appendChild(time);

    var bubble = el('div', 'bubble-ai');
    var body = el('div', 'ai-text');
    if (text) {
      body.textContent = text;
    } else {
      var dots = el('span', 'typing');
      dots.appendChild(el('i')); dots.appendChild(el('i')); dots.appendChild(el('i'));
      body.appendChild(dots);
    }
    bubble.appendChild(body);

    main.appendChild(head);
    main.appendChild(bubble);
    wrap.appendChild(avatar);
    wrap.appendChild(main);
    $('chatInner').appendChild(wrap);
    scrollToBottom();

    return { wrap: wrap, bubble: bubble, body: body, time: time, started: Date.now() };
  }

  /** 收尾：正文定稿 + 引用 + 操作按钮 + 兜底卡 */
  function finishAi(msg, citations, fallback, latencyMs) {
    var body = msg.body;
    body.className = 'ai-text';
    clear(body);
    msg.finalText = String(msg.finalText || '').replace(/^\s+/, '').replace(/\s+$/, '');
    body.textContent = msg.finalText;
    msg.time.textContent = nowTime() + (latencyMs ? ' · ' + (latencyMs / 1000).toFixed(1) + 's' : '');

    if (citations && citations.length) {
      var cite = el('div', 'cite');
      var toggle = el('button', 'cite-toggle');
      toggle.type = 'button';
      toggle.appendChild(svg('<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/>', 13));
      toggle.appendChild(el('span', null, '依据 ' + citations.length + ' 条'));
      var caret = el('span', 'caret', '⌄');
      toggle.appendChild(caret);

      var list = el('ul', 'cite-list');
      citations.forEach(function (c) {
        var li = document.createElement('li');
        li.appendChild(el('b', null, c.source || c.title || '知识片段'));
        if (c.similarity) li.appendChild(el('span', null, ' · 相关度 ' + Number(c.similarity).toFixed(2)));
        if (c.text) {
          var t = String(c.text).replace(/\s+/g, ' ');
          li.appendChild(document.createElement('br'));
          li.appendChild(el('span', null, t.length > 110 ? t.slice(0, 110) + '…' : t));
        }
        list.appendChild(li);
      });

      toggle.addEventListener('click', function () {
        list.classList.toggle('open');
        caret.textContent = list.classList.contains('open') ? '⌃' : '⌄';
      });
      cite.appendChild(toggle);
      cite.appendChild(list);
      msg.bubble.appendChild(cite);
    }

    var actions = el('div', 'msg-actions');

    var up = el('button', 'act-btn');
    up.type = 'button';
    up.appendChild(svg('<path d="M7 10v12M15 5.88 14 10h5.83a2 2 0 0 1 1.92 2.56l-2.33 8A2 2 0 0 1 17.5 22H4a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2h2.76a2 2 0 0 0 1.79-1.11L12 2a3.13 3.13 0 0 1 3 3.88z"/>', 14));
    up.appendChild(el('span', null, '有帮助'));

    var down = el('button', 'act-btn');
    down.type = 'button';
    down.appendChild(svg('<path d="M17 14V2M9 18.12 10 14H4.17a2 2 0 0 1-1.92-2.56l2.33-8A2 2 0 0 1 6.5 2H20a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-2.76a2 2 0 0 0-1.79 1.11L12 22a3.13 3.13 0 0 1-3-3.88z"/>', 14));
    down.appendChild(el('span', null, '需改进'));

    var copy = el('button', 'act-btn');
    copy.type = 'button';
    copy.appendChild(svg('<rect x="9" y="9" width="13" height="13" rx="2"/><path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"/>', 14));
    var copyText = el('span', null, '复制');
    copy.appendChild(copyText);

    up.addEventListener('click', function () { vote(up, down, true); });
    down.addEventListener('click', function () {
      vote(down, up, false);
      openRate(2, ['没解决问题']);
    });
    copy.addEventListener('click', function () {
      var text = msg.finalText || '';
      if (navigator.clipboard) {
        navigator.clipboard.writeText(text).then(function () {
          copyText.textContent = '已复制';
          setTimeout(function () { copyText.textContent = '复制'; }, 1500);
        }).catch(function () { toast('复制失败，请手动选中'); });
      }
    });

    actions.appendChild(up);
    actions.appendChild(down);
    actions.appendChild(copy);
    msg.bubble.appendChild(actions);

    if (fallback) {
      var fb = el('div', 'fallback');
      fb.appendChild(el('div', 'fallback-title', '这条回答没找到学务依据'));
      fb.appendChild(el('p', null, '知识库里还没覆盖到这个问题。为避免编造，建议转人工核实，或换个说法再问一次。'));
      var btn = el('button', 'btn-warn', '转人工核实');
      btn.type = 'button';
      btn.addEventListener('click', function () { openTransfer(); });
      fb.appendChild(btn);
      msg.bubble.appendChild(fb);
    }

    scrollToBottom();
  }

  function vote(btn, other, good) {
    other.classList.remove('voted');
    btn.classList.toggle('voted');
    if (good) toast('已记录：有帮助');
  }

  // ---------------------------------------------------------------- 提问（流式）

  function ask(question) {
    question = (question || '').trim();
    if (!question) { $('inputBox').focus(); return; }
    if (state.streaming) { toast('正在回答，稍等一下'); return; }

    if (!state.conversationId) state.conversationId = newConversationId();

    // 问题里带完整手机号/学员号时顺手查一次学籍，学员卡与回答就能对上
    if (looksLikeKey(question)) {
      var hit = question.match(/QH\d{6,}|1[3-9]\d{9}/i);
      if (hit) {
        $('stuInput').value = hit[0];
        queryStudent(hit[0]);
      }
    }

    var welcome = document.querySelector('.welcome');
    if (welcome) welcome.remove();

    appendUser(question);
    $('inputBox').value = '';
    autoGrow();

    state.streaming = true;
    $('sendBtn').disabled = true;

    var msg = appendAi('');
    var started = Date.now();
    var citations = [];
    var text = '';

    fetch('/api/chat/stream', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        question: question,
        categoryId: state.categoryId,
        conversationId: state.conversationId
      })
    }).then(function (res) {
      if (!res.ok || !res.body) throw new Error('HTTP ' + res.status);
      var reader = res.body.getReader();
      var decoder = new TextDecoder('utf-8');
      var buf = '';

      function pump() {
        return reader.read().then(function (r) {
          if (r.done) return finish();
          buf += decoder.decode(r.value, { stream: true });
          var idx;
          while ((idx = buf.indexOf('\n\n')) >= 0) {
            var block = buf.slice(0, idx);
            buf = buf.slice(idx + 2);
            handleBlock(block);
          }
          return pump();
        });
      }

      // SSE：一个块里可能有多行 data，按规范用 \n 拼回来，正文里的换行才不会丢
      function handleBlock(block) {
        var event = 'message', data = [];
        block.split('\n').forEach(function (line) {
          if (line.indexOf('event:') === 0) event = line.slice(6).trim();
          else if (line.indexOf('data:') === 0) data.push(line.slice(5).replace(/^ /, ''));
        });
        var payload = data.join('\n');

        if (event === 'citations') {
          try {
            citations = (JSON.parse(payload).citations) || [];
          } catch (e) { /* 解析失败就当没有引用，正文照样显示 */ }
        } else if (event === 'token') {
          text += payload;
          // 模型开头常吐两个空行，直接渲染会在气泡顶部留一块空白，这里顺手掐掉
          msg.body.textContent = text.replace(/^\s+/, '');
          scrollToBottom();
        } else if (event === 'error') {
          if (!text) msg.body.textContent = '回答中断：服务暂时不可用，请稍后重试或转人工。';
        }
      }

      function finish() {
        state.streaming = false;
        $('sendBtn').disabled = false;
        if (!text) text = '这次没有生成有效回答，请换个说法再试，或直接转人工顾问。';

        var latency = Date.now() - started;
        var fallback = citations.length === 0;
        msg.finalText = text;
        finishAi(msg, citations, fallback, latency);

        postJson('/api/cs/turn', {
          conversationId: state.conversationId,
          question: question,
          answer: text,
          citations: citations.map(function (c) { return c.source || c.title || ''; }),
          fallback: fallback,
          latencyMs: latency
        }).then(function () { loadSessions(); }).catch(function () { /* Redis/PG 不可用时静默 */ });
      }

      return pump();
    }).catch(function () {
      state.streaming = false;
      $('sendBtn').disabled = false;
      msg.body.textContent = '暂时连不上问答服务（chat-service）。可以先查右侧学员信息，或转人工。';
      msg.finalText = msg.body.textContent;   // 走 finishAi 之前先存原文，否则会被清空
      finishAi(msg, [], true, Date.now() - started);
    });
  }

  // ---------------------------------------------------------------- 工单

  function loadTickets() {
    if (!state.conversationId) return;
    fetch('/api/cs/tickets?conversationId=' + encodeURIComponent(state.conversationId))
      .then(function (r) { return r.json(); })
      .then(function (d) { renderTickets(d.tickets || []); })
      .catch(function () { renderTickets([]); });
  }

  function renderTickets(list) {
    state.tickets = list;
    $('ticketCard').style.display = list.length ? '' : 'none';
    var box = clear($('ticketList'));
    list.slice(0, 5).forEach(function (t) {
      var row = el('div', 'ticket-row');
      row.appendChild(el('span', 't-no', t.ticketNo || ''));
      row.appendChild(el('span', 't-status' + (t.status === 'OFFLINE' ? ' offline' : ''),
        t.status === 'OFFLINE' ? '已登记' : '排队中'));
      box.appendChild(row);
    });
  }

  function openTransfer() {
    $('tDetail').value = '';
    $('transferTip').textContent = '';
    $('transferMask').classList.add('open');
    setTimeout(function () { $('tDetail').focus(); }, 50);
  }

  function submitTransfer() {
    var detail = $('tDetail').value.trim();
    if (detail.length < 5) {
      $('transferTip').textContent = '请把问题描述清楚一些（至少 5 个字）';
      return;
    }
    var phone = $('tPhone').value.trim();
    if (phone && !/^1[3-9]\d{9}$/.test(phone)) {
      $('transferTip').textContent = '手机号格式不正确';
      return;
    }
    $('transferTip').textContent = '提交中…';

    postJson('/api/cs/transfer', {
      conversationId: state.conversationId || newConversationId(),
      topic: $('tTopic').value,
      phone: phone || null,
      detail: detail
    }).then(function (d) {
      $('transferMask').classList.remove('open');
      toast('已提交工单 ' + (d.ticketNo || ''));

      var wrap = el('div', 'msg msg-ai');
      var tAvatar = el('div', 'ai-avatar');
      tAvatar.appendChild(svg(HEADSET, 19));
      wrap.appendChild(tAvatar);
      var main = el('div', 'ai-main');
      var card = el('div', 'ticket-result');
      card.appendChild(el('div', 'tr-title', '已为您转接人工学务顾问'));
      card.appendChild(el('div', 'tr-body', d.message || '工单已登记'));
      var no = el('div', 'tr-body');
      no.appendChild(el('span', null, '工单号 '));
      no.appendChild(el('span', 'tr-no', d.ticketNo || '-'));
      card.appendChild(no);
      if (d.queueNo) card.appendChild(el('div', 'tr-body', '当前排队第 ' + d.queueNo + ' 位'));
      main.appendChild(card);
      wrap.appendChild(main);
      $('chatInner').appendChild(wrap);
      scrollToBottom();
      loadTickets();
    }).catch(function () {
      $('transferTip').textContent = '提交失败：工单服务不可用';
    });
  }

  // ---------------------------------------------------------------- 满意度

  var rateState = { score: 0, tags: [] };

  function openRate(score, tags) {
    rateState.score = score || 0;
    rateState.tags = tags ? tags.slice() : [];
    $('rateTip').textContent = '';
    $('rateComment').value = '';
    paintRate();
    $('rateMask').classList.add('open');
  }

  function paintRate() {
    Array.prototype.forEach.call($('stars').children, function (b) {
      b.classList.toggle('on', Number(b.dataset.score) <= rateState.score);
    });
    Array.prototype.forEach.call($('rateTags').children, function (b) {
      b.classList.toggle('on', rateState.tags.indexOf(b.dataset.tag) >= 0);
    });
  }

  function submitRate() {
    if (!rateState.score) {
      $('rateTip').textContent = '先选个星级吧';
      return;
    }
    postJson('/api/cs/feedback', {
      conversationId: state.conversationId,
      score: rateState.score,
      tags: rateState.tags,
      comment: $('rateComment').value.trim()
    }).then(function (d) {
      $('rateMask').classList.remove('open');
      toast(d.message || '感谢评价');
    }).catch(function () {
      $('rateTip').textContent = '提交失败：评价服务不可用';
    });
  }

  // ---------------------------------------------------------------- 三库健康

  function loadHealth() {
    fetch('/api/cs/health3')
      .then(function (r) { return r.json(); })
      .then(function (h) {
        paintDot('dotPg', 'txtPg', h.postgres);
        paintDot('dotMy', 'txtMy', h.mysql);
        paintDot('dotRd', 'txtRd', h.redis);
      })
      .catch(function () {
        paintDot('dotPg', 'txtPg', 'DOWN');
        paintDot('dotMy', 'txtMy', 'DOWN');
        paintDot('dotRd', 'txtRd', 'DOWN');
      });
  }

  function paintDot(dotId, txtId, status) {
    var up = status === 'UP';
    $(dotId).classList.toggle('up', up);
    $(dotId).classList.toggle('down', !up);
    $(txtId).textContent = up ? '正常' : '异常';
  }

  // ---------------------------------------------------------------- 输入区

  function autoGrow() {
    var box = $('inputBox');
    box.style.height = 'auto';
    box.style.height = Math.min(box.scrollHeight, 120) + 'px';
  }

  // ---------------------------------------------------------------- 绑定

  function bind() {
    $('inputBox').addEventListener('input', autoGrow);
    $('inputBox').addEventListener('keydown', function (e) {
      if (e.key === 'Enter' && !e.shiftKey) {
        e.preventDefault();
        ask($('inputBox').value);
      }
    });
    $('sendBtn').addEventListener('click', function () { ask($('inputBox').value); });

    $('newSession').addEventListener('click', function () {
      if (state.streaming) { toast('正在回答，稍等一下'); return; }
      state.conversationId = newConversationId();
      renderWelcome(state.bootstrap || {});
      renderSessions();
      renderTickets([]);
    });

    $('toolTransfer').addEventListener('click', openTransfer);
    $('transferSubmit').addEventListener('click', submitTransfer);

    $('toolTrial').addEventListener('click', function () { ask('怎么预约免费试听课？'); });

    $('toolClear').addEventListener('click', function () {
      if (confirm('清空当前会话？只删会话记录（Redis），工单和评价会保留。')) deleteCurrentSession();
    });

    $('endBtn').addEventListener('click', function () { openRate(5, []); });
    $('rateBtn').addEventListener('click', function () { openRate(5, []); });
    $('rateSubmit').addEventListener('click', submitRate);

    Array.prototype.forEach.call($('stars').children, function (b) {
      b.addEventListener('click', function () {
        rateState.score = Number(b.dataset.score);
        paintRate();
      });
    });
    Array.prototype.forEach.call($('rateTags').children, function (b) {
      b.addEventListener('click', function () {
        var tag = b.dataset.tag;
        var i = rateState.tags.indexOf(tag);
        if (i >= 0) rateState.tags.splice(i, 1); else rateState.tags.push(tag);
        paintRate();
      });
    });

    document.querySelectorAll('[data-close]').forEach(function (b) {
      b.addEventListener('click', function () { $(b.dataset.close).classList.remove('open'); });
    });
    document.querySelectorAll('.mask').forEach(function (m) {
      m.addEventListener('click', function (e) { if (e.target === m) m.classList.remove('open'); });
    });

    $('stuQuery').addEventListener('click', function () { queryStudent($('stuInput').value); });
    $('stuInput').addEventListener('keydown', function (e) {
      if (e.key === 'Enter') queryStudent($('stuInput').value);
    });
    $('useDemoStu').addEventListener('click', function () {
      $('stuInput').value = '13800138000';
      queryStudent('13800138000');
    });
    $('askRemain').addEventListener('click', function () {
      if (state.student) { askStudentContext(); return; }
      $('stuInput').value = '13800138000';
      queryStudent('13800138000').then(function () {
        if (state.student) askStudentContext();
        else ask('我的学习进度怎么查看？');
      });
    });
  }

  // ---------------------------------------------------------------- 启动

  function boot() {
    state.conversationId = newConversationId();
    bind();
    loadBootstrap();
    loadSessions();
    loadHealth();
    state.healthTimer = setInterval(loadHealth, 30000);
    autoGrow();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();