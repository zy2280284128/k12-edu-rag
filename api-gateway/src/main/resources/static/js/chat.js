/* 问答页脚本：会话管理（新建/历史/切换）+ 知识库范围 + 流式作答 + 引用 + 反馈
   接口：POST /api/chat/stream | /api/agent/stream（SSE）
        GET  /api/chat/history?conversationId=
        GET  /api/kb/stats | /api/kb/categories
        POST /api/chat/faithfulness
   本页不提供任何上传入口，上传只在 knowledge.html。

   结构说明（与 chat.css 配套）：
     用户消息 = .msg-user > .bubble-user + .msg-meta
     AI 消息  = .msg-ai > .ai-head + .answer-card
     .answer-card 里按顺序堆：结论块（.ans-body 是流式正文落点）→ 依据块（引用片段 + 来源）
                              → 操作行（有帮助 / 需改进 / 复制 / 查可信度） */

document.addEventListener('DOMContentLoaded', function () {
    var App = window.App;

    var chatBox = document.getElementById('chatBox');
    var chatScroll = document.getElementById('chatScroll');
    var empty = document.getElementById('empty');
    var suggests = document.getElementById('suggests');
    var questionInput = document.getElementById('questionInput');
    var sendBtn = document.getElementById('sendBtn');
    var statusMsg = document.getElementById('statusMsg');
    var indexInfo = document.getElementById('indexInfo');
    var sideChunks = document.getElementById('sideChunks');
    var sideDocs = document.getElementById('sideDocs');
    var agentToggle = document.getElementById('agentToggle');
    var modeHint = document.getElementById('modeHint');
    var modeTag = document.getElementById('modeTag');
    var sessList = document.getElementById('sessList');
    var scopeList = document.getElementById('scopeList');
    var catList = document.getElementById('catList');
    var scopeTag = document.getElementById('scopeTag');
    var scopeInfo = document.getElementById('scopeInfo');
    var scopeState = document.getElementById('scopeState');
    var newSessionBtn = document.getElementById('newSession');

    /* 是否走 Agent 多步检索。默认关：单步检索 3 秒就出答案，多步要 8~12 秒，
       不该让每个普通问题都付这个代价。用户自己开，口子留着但不强推。 */
    var agentOn = false;

    var ICON_SEND = '<svg viewBox="0 0 24 24" width="19" height="19" fill="none" stroke="#fff"'
        + ' stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
        + '<path d="M5 12h14M13 6l6 6-6 6"/></svg>';
    var ICON_STOP = '<svg viewBox="0 0 24 24" width="16" height="16" fill="#fff" aria-hidden="true">'
        + '<rect x="7" y="7" width="10" height="10" rx="2.5"/></svg>';

    var busy = false;
    var controller = null;

    /* ---------- 小工具 ---------- */

    function el(tag, cls, text) {
        var n = document.createElement(tag);
        if (cls) n.className = cls;
        if (text !== undefined && text !== null) n.textContent = text;
        return n;
    }

    function clockOf(ts) {
        var d = new Date(ts || Date.now());
        return ('0' + d.getHours()).slice(-2) + ':' + ('0' + d.getMinutes()).slice(-2);
    }

    function clock() {
        return clockOf(Date.now());
    }

    /* ---------- 会话：本地存列表，服务端存内容 ----------
       服务端 ConversationStore 是单机内存（重启即清），负责"记住上一轮"给改写器用；
       浏览器只负责记"我这里聊过哪几个会话"。
       列表放 localStorage（关掉再开还在），当前会话放 sessionStorage（新标签页是干净一轮）。 */

    var SKEY = 'rag.sessions.v1';
    var CKEY = 'rag.cid';
    var FKEY = 'rag.feedback.v1';
    var MKEY = 'rag.msgs.v1';   // 本机留档：服务端重启就清空，这里留一份正文

    function newId() {
        return 'c-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8);
    }

    function readJSON(key, fallback) {
        try { return JSON.parse(localStorage.getItem(key) || 'null') || fallback; }
        catch (e) { return fallback; }
    }

    function writeJSON(key, v) {
        try { localStorage.setItem(key, JSON.stringify(v)); } catch (e) { /* 隐私模式忽略 */ }
    }

    /* 本机留档：每个会话存最近 40 条正文，最多留 20 个会话。
       为什么要在前端再存一份——服务端 ConversationStore 是内存实现，
       chat-service 一重启就只剩"会话标题"，点进去一片空白，
       看起来像"记忆没了"。正文只留在本浏览器，不外传。 */
    function saveMsg(cid, role, content) {
        var all = readJSON(MKEY, {});
        var arr = all[cid] || [];
        arr.push({ role: role, content: String(content || '').slice(0, 4000), ts: Date.now() });
        all[cid] = arr.slice(-40);

        var ids = Object.keys(all);
        if (ids.length > 20) {
            ids.sort(function (a, b) {
                var la = all[a][all[a].length - 1] || {}, lb = all[b][all[b].length - 1] || {};
                return (lb.ts || 0) - (la.ts || 0);
            });
            ids.slice(20).forEach(function (k) { delete all[k]; });
        }
        writeJSON(MKEY, all);
    }

    var sessions = readJSON(SKEY, []);
    var conversationId = (function () {
        try { return sessionStorage.getItem(CKEY) || newId(); }
        catch (e) { return newId(); }
    })();

    function rememberSession() {
        try { sessionStorage.setItem(CKEY, conversationId); } catch (e) { /* 忽略 */ }
    }

    /** 会话第一次提问时落一条记录，标题就是问题前 18 字 */
    function ensureSession(question) {
        var hit = sessions.filter(function (s) { return s.id === conversationId; })[0];
        if (hit) {
            if (question && !hit.renamed && (!hit.title || hit.title === '新会话')) hit.title = question.slice(0, 18);
            hit.ts = Date.now();
        } else {
            sessions.unshift({ id: conversationId, title: (question || '新会话').slice(0, 18), ts: Date.now() });
        }
        sessions.sort(function (a, b) { return b.ts - a.ts; });
        sessions = sessions.slice(0, 20);
        writeJSON(SKEY, sessions);
        renderSessions();
    }

    function dayGroup(ts) {
        var now = new Date();
        var oneDay = 86400000;
        var startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
        if (ts >= startOfToday) return '今天';
        if (ts >= startOfToday - 6 * oneDay) return '近 7 天';
        return '更早';
    }

    function renderSessions() {
        if (!sessions.length) {
            sessList.innerHTML = '<div class="sess-empty">还没有会话，直接提问即新建</div>';
            return;
        }
        var ICON_PEN = '<svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor"'
            + ' stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
            + '<path d="M4 20h4l10-10a2.8 2.8 0 10-4-4L4 16v4z"/></svg>';

        var html = '';
        var last = '';
        sessions.forEach(function (s) {
            var g = dayGroup(s.ts || 0);
            if (g !== last) {
                html += '<div class="group-title" style="margin:8px 12px 4px">' + g + '</div>';
                last = g;
            }
            // 一条会话 = 「打开」按钮 + 「改名」按钮，两个并排但互不干扰；
            // 不能把改名按钮塞进打开按钮里（button 套 button，点击会互相吃掉）
            html += '<div class="history-item' + (s.id === conversationId ? ' active' : '') + '"'
                + ' data-id="' + App.escapeHtml(s.id) + '">'
                + '<button type="button" class="hi-main" data-id="' + App.escapeHtml(s.id) + '"'
                + ' title="' + App.escapeHtml(s.title || '') + '">'
                + '<span class="dot"></span><span class="ttl">' + App.escapeHtml(s.title || '新会话') + '</span>'
                + '</button>'
                + '<button type="button" class="hi-rename" data-rename="' + App.escapeHtml(s.id) + '"'
                + ' title="重命名" aria-label="重命名">' + ICON_PEN + '</button>'
                + '</div>';
        });
        sessList.innerHTML = html;
    }

    /** 改会话名：只改本地列表里的标题，不动服务端正文 */
    function renameSession(id, title) {
        var s = sessions.filter(function (x) { return x.id === id; })[0];
        if (!s) return;
        s.title = title.slice(0, 40);
        s.renamed = true;          // 标记过人工命名，后续提问不再用问题前 18 字覆盖
        writeJSON(SKEY, sessions);
    }

    /** 就地编辑：把标题换成输入框，回车/失焦保存，Esc 放弃 */
    function startRename(item, id) {
        if (item.querySelector('.hi-input')) return;
        var ttl = item.querySelector('.ttl');
        if (!ttl) return;

        var input = document.createElement('input');
        input.type = 'text';
        input.className = 'hi-input';
        input.value = ttl.textContent;
        input.maxLength = 40;
        ttl.replaceWith(input);
        input.focus();
        input.select();

        var settled = false;
        function commit(save) {
            if (settled) return;
            settled = true;
            var v = input.value.trim();
            if (save && v) renameSession(id, v);
            renderSessions();
        }

        input.addEventListener('keydown', function (e) {
            if (e.key === 'Enter') { e.preventDefault(); commit(true); }
            else if (e.key === 'Escape') { e.preventDefault(); commit(false); }
            e.stopPropagation();
        });
        input.addEventListener('blur', function () { commit(true); });
        input.addEventListener('click', function (e) { e.stopPropagation(); });
        input.addEventListener('dblclick', function (e) { e.stopPropagation(); });
    }

    /* ---------- 知识库范围：分类（一级）+ 文档（二级）----------
   分类是"业务视角"（规章制度 / 产品手册），文档是"精确视角"。
   两个都单选、互斥——同时选两层只会让人看不清到底在查什么。
   传给后端的是 categoryId 或 sources（文档名数组），由 KbScopeResolver 统一裁决；
   分类为空时后端会明确报错，绝不会悄悄退回全库检索。 */

    var scope = [];        // 文档级范围，[] = 不限定文档
    var scopeCat = '';     // 分类级范围，'' = 不限定分类
    var allDocs = {};
    var catData = null;    // /api/kb/categories 的原始返回

    function catDocs(id) {
        if (!catData) return [];
        if (id === 'uncategorized') return (catData.uncategorized && catData.uncategorized.docs) || [];
        var hit = (catData.categories || []).filter(function (c) { return c.id === id; })[0];
        return hit ? hit.docs || [] : [];
    }

    function catName(id) {
        if (!catData || !id) return '';
        if (id === 'uncategorized') return '未分类';
        var hit = (catData.categories || []).filter(function (c) { return c.id === id; })[0];
        return hit ? hit.name : '';
    }

    function renderCatList() {
        var total = catData ? (catData.totalDocs || 0) : Object.keys(allDocs).length;
        var html = '<button type="button" class="chip' + (scopeCat ? '' : ' active')
            + '" data-cat=""><span>全部分类</span><span class="num">' + total + '</span></button>';

        if (catData) {
            var list = (catData.categories || []).slice();
            if (catData.uncategorized) list.push(catData.uncategorized);
            list.forEach(function (c) {
                var n = c.docCount || 0;
                // chip 上的数字统一是"篇"，和"全部分类 3"同一口径；
                // 片数放进 title，避免一个 chip 里两种单位混着看
                html += '<button type="button" class="chip' + (scopeCat === c.id ? ' active' : '') + '"'
                    + ' data-cat="' + App.escapeHtml(c.id) + '"'
                    + (n ? '' : ' disabled')
                    + ' title="' + App.escapeHtml(c.name) + ' · ' + n + ' 篇 / ' + (c.chunkCount || 0) + ' 片'
                    + (n ? '' : '（暂无入库文档）') + '">'
                    + '<span>' + App.escapeHtml(c.name) + '</span>'
                    + '<span class="num">' + n + '</span></button>';
            });
        }
        catList.innerHTML = html;
    }

    function renderDocList() {
        // 选了分类就只列该分类的文档：让人一眼看到"这一类的范围里到底有什么"，
        // 也顺带避免在 200 篇里找一篇
        var names = scopeCat ? catDocs(scopeCat) : Object.keys(allDocs);
        var total = 0;
        Object.keys(allDocs).forEach(function (k) { total += allDocs[k] || 0; });

        var html = '<button type="button" class="doc-item' + (!scope.length ? ' active' : '')
            + '" data-scope=""><span class="dot gray"></span><span class="nm">'
            + (scopeCat ? '整个「' + App.escapeHtml(catName(scopeCat)) + '」' : '全部知识库') + '</span>'
            + '<span class="count">' + (scopeCat ? catDocs(scopeCat).length + ' 篇' : total + ' 片') + '</span></button>';

        names.slice().sort().forEach(function (name) {
            html += '<button type="button" class="doc-item' + (scope.indexOf(name) >= 0 ? ' active' : '')
                + '" data-scope="' + App.escapeHtml(name) + '" title="' + App.escapeHtml(name) + '">'
                + '<span class="dot"></span><span class="nm">' + App.escapeHtml(name.replace(/\.[^.]+$/, ''))
                + '</span><span class="count">' + (allDocs[name] || 0) + '</span></button>';
        });
        scopeList.innerHTML = html;
    }

    function updateScopeTag() {
        var label, cls;
        if (scope.length) {
            label = scope.length === 1 ? scope[0] : scope.length + ' 个文档';
            cls = 'tag-blue';
        } else if (scopeCat) {
            label = '分类：' + catName(scopeCat);
            cls = 'tag-blue';
        } else {
            label = '全部知识库';
            cls = 'tag-gray';
        }
        scopeTag.textContent = label;
        scopeInfo.textContent = label;
        scopeTag.className = 'tag ' + cls;
        if (scopeState) scopeState.textContent = (scope.length || scopeCat) ? '已限定' : '全库';
    }

    function renderScope() {
        renderCatList();
        renderDocList();
        updateScopeTag();
    }

    catList.addEventListener('click', function (e) {
        var btn = e.target.closest('.chip');
        if (!btn || busy || btn.disabled) return;
        var id = btn.getAttribute('data-cat') || '';
        scopeCat = id;
        scope = [];               // 选分类就清掉文档级选择，保证只有一个生效
        renderScope();
        App.setStatus(statusMsg, id ? '检索范围已限定为分类：' + catName(id) : '检索范围已恢复为全部知识库', 'ok');
    });

    scopeList.addEventListener('click', function (e) {
        var btn = e.target.closest('.doc-item');
        if (!btn || busy) return;
        var v = btn.getAttribute('data-scope');
        if (!v) {
            // 点"整个分类 / 全部知识库"这一行 = 回到分类级（或全库）
            scope = [];
        } else {
            scope = [v];
            scopeCat = '';        // 精确到文档时不再叠加分类，避免交集为空
        }
        renderScope();
        App.setStatus(statusMsg, v ? '检索范围已限制为：' + v
            : (scopeCat ? '范围：分类「' + catName(scopeCat) + '」' : '检索范围已恢复为全部知识库'), 'ok');
    });

    /* ---------- 新建 / 切换会话 ---------- */

    newSessionBtn.addEventListener('click', function () {
        if (busy && controller) controller.abort();
        conversationId = newId();
        rememberSession();
        clearBox();
        renderSessions();
        questionInput.value = '';
        autoGrow();
        questionInput.focus({ preventScroll: true });
        App.setStatus(statusMsg, '已新建会话');
    });

    /* 清空当前会话：先删服务端历史（多轮上下文），再清屏幕。
       只清当前这一个 conversationId——"清空全部"对会话列表来说是个过于危险的按钮。 */
    var clearHistBtn = document.getElementById('clearHistBtn');
    if (clearHistBtn) {
        clearHistBtn.addEventListener('click', function () {
            if (!confirm('清空当前会话？服务端多轮上下文和页面上的消息都会删除，本机会话列表里的这一条也会移除。')) return;
            var cid = conversationId;
            fetch('/api/chat/history?conversationId=' + encodeURIComponent(cid), { method: 'DELETE' })
                .then(function (r) { if (!r.ok) throw new Error('HTTP ' + r.status); return r.json(); })
                .then(function (body) {
                    sessions = sessions.filter(function (s) { return s.id !== cid; });
                    writeJSON(SKEY, sessions);
                    conversationId = newId();
                    rememberSession();
                    clearBox();
                    renderSessions();
                    App.setStatus(statusMsg, '已清空会话（删除 ' + (body.removed != null ? body.removed : 0) + ' 条消息）', 'ok');
                })
                .catch(function (e) {
                    App.setStatus(statusMsg, '清空失败：' + e.message, 'err');
                });
        });
    }

    sessList.addEventListener('click', function (e) {
        var item = e.target.closest('.history-item');
        if (!item) return;

        // 正在改名时点别处（比如另一个会话）不要顺带切会话，交给 blur 去提交
        if (e.target.closest('.hi-input')) return;

        var ren = e.target.closest('.hi-rename');
        if (ren) {
            e.preventDefault();
            startRename(item, ren.getAttribute('data-rename'));
            return;
        }

        var main = e.target.closest('.hi-main');
        var id = main ? main.getAttribute('data-id') : item.getAttribute('data-id');
        if (!id) return;
        openSession(id);
    });

    /** 打开某个会话：切当前 id + 回放正文。
        注意不能因为"点的是当前会话"就 return——刷新后当前 id 本来就在列表里，
        那样点谁都像没反应。 */
    function openSession(id) {
        if (busy && controller) controller.abort();
        conversationId = id;
        rememberSession();
        renderSessions();
        loadHistory(id);
    }

    function clearBox() {
        chatScroll.scrollTop = 0;
        chatBox.innerHTML = '';
        if (empty) {
            empty.hidden = false;
            chatBox.appendChild(empty);
        }
    }

    /** 回放历史：先问服务端，服务端没记录（重启过）就退回本机留档。
    引用和耗时都不落库，所以这里只复原正文。 */
    async function loadHistory(id) {
        clearBox();
        App.setStatus(statusMsg, '正在读取会话…');

        var msgs = [];
        var from = 'server';
        try {
            var r = await fetch('/api/chat/history?conversationId=' + encodeURIComponent(id));
            var j = await r.json();
            msgs = j.messages || [];
        } catch (e) {
            // 服务不可达不致命：下面还有本机留档这条路
            App.setStatus(statusMsg, '服务端不可达，尝试本机留档…', 'err');
        }

        if (!msgs.length) {
            msgs = readJSON(MKEY, {})[id] || [];
            from = 'local';
        }

        if (!msgs.length) {
            App.setStatus(statusMsg, '这个会话没有可回放的正文（服务端已重启，本机也没有留档）');
            return;
        }

        if (empty) empty.hidden = true;
        var rounds = Math.floor(msgs.length / 2) || 1;
        var note = el('div', 'hist-note', from === 'server'
            ? '已回放 ' + rounds + ' 轮历史（仅正文，引用片段不落库）'
            : '已回放 ' + rounds + ' 轮历史（服务端无记录，来自本机留档）');
        chatBox.appendChild(note);

        msgs.forEach(function (m) {
            var msg = appendMessage(m.role === 'user' ? 'user' : 'bot', true);
            msg.bubble.textContent = m.content;
            if (msg.card) msg.card.classList.remove('pending');
            if (msg.timeEl) msg.timeEl.textContent = m.ts ? clockOf(m.ts) : '历史';
            if (msg.avatar) App.setBotState(msg.avatar, 'idle');
        });
        scrollBottom();
        App.setStatus(statusMsg, from === 'server' ? '已切换会话' : '已从本机留档恢复', 'ok');
    }

    /* ---------- 基础 ---------- */

    /** 去掉回答里漏出的 markdown 记号：**加粗**、`代码`、行首 - 列表。 */
    function tidyAnswer(s) {
        return String(s || '')
            .replace(/\*\*(.+?)\*\*/g, '$1')
            .replace(/`([^`]+)`/g, '$1')
            .replace(/^\s*[-*]\s+/gm, '· ');
    }

    function scrollBottom() {
        if (chatScroll) chatScroll.scrollTop = chatScroll.scrollHeight;
    }

    /** 一条消息 = 容器 + （机器人）头像行 + 正文落点 */
    function appendMessage(sender, noScroll) {
        if (empty) empty.hidden = true;

        if (sender === 'user') {
            var uRow = el('div', 'msg-user');
            var bubbleUser = el('div', 'bubble-user');
            uRow.appendChild(bubbleUser);
            var uMeta = el('div', 'msg-meta', clock());
            uRow.appendChild(uMeta);
            chatBox.appendChild(uRow);
            if (!noScroll) scrollBottom();
            return { row: uRow, bubble: bubbleUser, card: null, avatar: null, timeEl: uMeta };
        }

        var row = el('div', 'msg-ai');

        var head = el('div', 'ai-head');
        var avatar = el('div', 'ai-avatar');
        avatar.innerHTML = App.robot(24, 'thinking');
        head.appendChild(avatar);
        head.appendChild(el('span', 'ai-name', '知识库助手'));
        head.appendChild(el('span', 'model-tag', agentOn ? 'AGENT · ReAct' : 'RAG'));
        var timeEl = el('span', 'ai-time', clock());
        head.appendChild(timeEl);
        row.appendChild(head);

        var card = el('div', 'answer-card pending');
        var block = el('div', 'ans-block');
        block.appendChild(el('span', 'ans-tag tag-concl', '结论'));
        var body = el('div', 'ans-body');
        block.appendChild(body);
        card.appendChild(block);
        row.appendChild(card);

        chatBox.appendChild(row);
        if (!noScroll) scrollBottom();
        return { row: row, bubble: body, card: card, avatar: avatar, timeEl: timeEl };
    }

    function setBusy(b) {
        busy = b;
        sendBtn.innerHTML = b ? ICON_STOP : ICON_SEND;
        sendBtn.setAttribute('aria-label', b ? '停止' : '发送');
        sendBtn.classList.toggle('stop', b);
    }

    function autoGrow() {
        questionInput.style.height = 'auto';
        questionInput.style.height = Math.min(questionInput.scrollHeight, 140) + 'px';
    }

    /* ---------- 思考过程面板（仅 Agent 模式）---------- */

    function createTrace(card) {
        var trace = el('div', 'trace');
        trace.innerHTML = '<div class="trace-head"><span class="spark"></span><b>思考过程</b>'
            + '<span class="trace-meta">准备中</span></div>'
            + '<div class="trace-body"></div>';
        card.insertBefore(trace, card.firstChild);

        var body = trace.querySelector('.trace-body');
        var meta = trace.querySelector('.trace-meta');
        var baseMeta = '准备中';
        trace.querySelector('.trace-head').addEventListener('click', function () {
            trace.classList.toggle('folded');
            meta.textContent = baseMeta + (trace.classList.contains('folded') ? ' · 点击展开' : ' · 点击收起');
        });

        return {
            addStep: function (n, thought, action) {
                if (!n) return;
                var item = el('div', 't-item');
                item.innerHTML = '<span class="t-idx">' + n + '</span><div>'
                    + '<div>' + App.escapeHtml(thought || '决定下一步') + '</div>'
                    + '<div class="t-act">→ ' + App.escapeHtml(action || '') + '</div></div>';
                body.appendChild(item);
                baseMeta = n + ' 步';
                meta.textContent = baseMeta + ' · 点击收起';
                trace.classList.remove('folded');
                scrollBottom();
            },
            addObserve: function (d) {
                var last = body.querySelector('.t-item:last-child');
                if (!last) return;
                var box = el('div', 't-tool');
                box.innerHTML = '<b>' + App.escapeHtml(d.tool || '') + '</b>'
                    + (d.ms ? ' · ' + d.ms + 'ms' : '')
                    + '<br>' + App.escapeHtml(d.text || '');
                // 必须插进思路文字那一列：直接 append 会变成第三个 flex 子项把文字挤窄
                var col = last.querySelector('div');
                if (col) col.appendChild(box); else last.appendChild(box);
                scrollBottom();
            },
            finish: function () {
                if (trace.classList.contains('folded')) return;
                trace.classList.add('folded');
                meta.textContent = baseMeta + ' · 点击展开';
            }
        };
    }

    /* ---------- 提问 ---------- */

    async function ask() {
        var question = questionInput.value.trim();
        if (!question || busy) return;

        ensureSession(question);

        var userMsg = appendMessage('user');
        userMsg.bubble.textContent = question;
        saveMsg(conversationId, 'user', question);

        questionInput.value = '';
        autoGrow();
        setBusy(true);
        App.setStatus(statusMsg, agentOn ? 'Agent 规划中…' : '检索中…');

        var botMsg = appendMessage('bot');
        var card = botMsg.card;
        var bodyEl = botMsg.bubble;

        var trace = agentOn ? createTrace(card) : null;

        var pendingLine = el('div', 'thinking-line');
        pendingLine.innerHTML = '<span class="dots"><i></i><i></i><i></i></span><span>'
            + (agentOn ? '正在决定先查什么…' : '正在检索知识库…') + '</span>';
        bodyEl.appendChild(pendingLine);

        var textSpan = document.createElement('span');
        bodyEl.appendChild(textSpan);

        var caret = el('span', 'caret');
        caret.hidden = true;
        bodyEl.appendChild(caret);

        controller = new AbortController();
        var startedAt = performance.now();
        var answer = '';
        var firstToken = true;
        var verifyData = null;   // 本轮引用校验结果（后端 verify 事件）

        var payload = { question: question, conversationId: conversationId };
        // 两级范围互斥：精确到文档优先，其次是分类；都不选=全库
        if (scope.length) payload.sources = scope;
        else if (scopeCat) payload.categoryId = scopeCat;

        try {
            var resp = await fetch(agentOn ? '/api/agent/stream' : '/api/chat/stream', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload),
                signal: controller.signal
            });

            if (!resp.ok) throw new Error(await App.readError(resp));
            if (!resp.body) throw new Error('当前浏览器不支持流式响应');

            await consume(resp.body);
            if (!verifyData) textSpan.textContent = tidyAnswer(answer);

            App.setStatus(statusMsg,
                '用时 ' + ((performance.now() - startedAt) / 1000).toFixed(1) + 's · ' + answer.length + ' 字',
                'ok');
        } catch (e) {
            if (e.name === 'AbortError') {
                App.setStatus(statusMsg, '已停止');
            } else {
                card.classList.remove('pending');
                card.classList.add('error');
                if (pendingLine.parentNode) pendingLine.remove();
                textSpan.textContent = e.message;
                App.setStatus(statusMsg, '请求失败', 'err');
            }
        } finally {
            caret.hidden = true;
            if (trace) trace.finish();
            if (botMsg.avatar) App.setBotState(botMsg.avatar, 'idle');
            setBusy(false);
            controller = null;
        }

        /* ---------- SSE 解析 ---------- */

        async function consume(body) {
            var reader = body.getReader();
            var decoder = new TextDecoder();
            var buf = '';

            while (true) {
                var chunk = await reader.read();
                if (chunk.done) break;
                buf += decoder.decode(chunk.value, { stream: true });

                var sep;
                while ((sep = buf.indexOf('\n\n')) >= 0) {
                    var frame = buf.slice(0, sep);
                    buf = buf.slice(sep + 2);
                    if (frame.trim()) handleFrame(frame);
                }
            }
            if (buf.trim()) handleFrame(buf);
        }

        function handleFrame(frame) {
            var event = 'message';
            var dataLines = [];

            frame.split('\n').forEach(function (line) {
                if (line.indexOf('event:') === 0) {
                    event = line.slice(6).trim();
                } else if (line.indexOf('data:') === 0) {
                    var v = line.slice(5);
                    if (v.charAt(0) === ' ') v = v.slice(1);
                    dataLines.push(v);
                }
            });

            var raw = dataLines.join('\n');
            if (!raw) return;

            if (event === 'step' || event === 'observe') {
                if (!trace) return;
                try {
                    var d = JSON.parse(raw);
                    if (event === 'step') trace.addStep(d.n, d.thought, d.action);
                    else trace.addObserve(d);
                } catch (_) { }
                App.setStatus(statusMsg, event === 'step' ? 'Agent 思考中…' : '工具返回，继续推理…');
                return;
            }

            if (event === 'citations') {
                renderCitations(raw, card, agentOn);
                return;
            }

            if (event === 'token') {
                if (firstToken) {
                    firstToken = false;
                    card.classList.remove('pending');
                    if (pendingLine.parentNode) pendingLine.remove();
                    textSpan.textContent = '';
                    caret.hidden = false;
                    if (botMsg.avatar) {
                        App.setBotState(botMsg.avatar, 'answer');
                        setTimeout(function () {
                            if (!card.classList.contains('pending')) {
                                App.setBotState(botMsg.avatar, 'idle');
                            }
                        }, 700);
                    }
                }
                answer += raw;
                textSpan.textContent = answer;
                scrollBottom();
                return;
            }

            if (event === 'verify') {
                try { verifyData = JSON.parse(raw); } catch (_) { return; }
                applyVerify(botMsg, verifyData);
                return;
            }

            if (event === 'done') {
                caret.hidden = true;
                if (trace) trace.finish();
                if (answer) saveMsg(conversationId, 'assistant', tidyAnswer(answer));
                addFeedback(card, question, tidyAnswer(answer));
                addJudgeButton(card, tidyAnswer(answer));
                return;
            }

            if (event === 'error') {
                var msg = raw;
                try { msg = JSON.parse(raw).message || raw; } catch (_) {}
                card.classList.remove('pending');
                card.classList.add('error');
                if (pendingLine.parentNode) pendingLine.remove();
                textSpan.textContent = msg;
                caret.hidden = true;
                App.setStatus(statusMsg, '出错了', 'err');
            }
        }
    }

    /* ---------- 引用 → 依据块 ----------
       结论是模型正文，依据是检索到的原文。两块都来自真实数据：
       片段取 citations[].text（后端给的原文），来源取 citations[].source，
       不做任何"补充解释"或编造。 */

    function basisBody(card) {
        var exist = card.querySelector('.basis-block .basis-body');
        if (exist) return exist;

        var block = el('div', 'ans-block basis-block');
        block.appendChild(el('span', 'ans-tag tag-basis', '依据'));
        var body = el('div', 'basis-body');
        block.appendChild(body);
        // 依据排在结论之后；操作行若已存在则插到它前面
        var acts = card.querySelector('.action-row');
        if (acts) card.insertBefore(block, acts); else card.appendChild(block);
        return body;
    }

    function renderCitations(raw, card, soft) {
        var list = [];
        try { list = JSON.parse(raw).citations || []; } catch (_) { return; }

        card._cites = list;
        var body = basisBody(card);

        if (!list.length) {
            body.appendChild(el('div', 'act-tip', soft
                ? '本次回答来自工具直读（文档清单/统计），没有引用片段'
                : '未命中任何片段，请确认文档已入库'));
            return;
        }

        // 原文片段：默认展示 top-1，点下面的来源药丸可切换
        var quote = el('div', 'quote-card');
        var quoteText = el('div', 'quote-text');
        var quoteSource = el('div', 'quote-source');
        quote.appendChild(quoteText);
        quote.appendChild(quoteSource);
        body.appendChild(quote);

        var row = el('div', 'cite-row');
        row.appendChild(el('span', 'cite-label', '引用'));
        var pills = [];

        function show(i) {
            var c = list[i] || {};
            var t = String(c.text || '').replace(/\s+/g, ' ').trim();
            quoteText.textContent = t.length > 240 ? t.slice(0, 240) + '…' : t;
            quoteSource.textContent = '#' + (i + 1) + ' · ' + (c.source || '未命名来源')
                + (typeof c.similarity === 'number' ? ' · 相关度 ' + c.similarity.toFixed(2) : '');
            pills.forEach(function (p, k) { p.classList.toggle('active', k === i); });
        }

        list.forEach(function (c, i) {
            var pill = el('button', 'cite-pill');
            pill.type = 'button';
            pill.appendChild(el('span', null, '[' + (i + 1) + ']'));
            pill.appendChild(el('span', 'nm', c.source || '未命名来源'));
            pill.addEventListener('click', function () { show(i); });
            pills.push(pill);
            row.appendChild(pill);
        });
        body.appendChild(row);

        // 完整来源列表：折叠展示，展开是原文
        var cites = el('div', 'cites');
        cites._list = list;
        cites.innerHTML = list.map(function (c, i) {
            return '<details class="cite">'
                + '<summary>'
                + '<span class="idx">' + (i + 1) + '</span>'
                + '<span class="src">' + App.escapeHtml(c.source) + '</span>'
                + '<span class="dist">' + (typeof c.similarity === 'number'
                    ? '相关度 ' + c.similarity.toFixed(2) : '片段') + '</span>'
                + '<span class="arrow">›</span>'
                + '</summary>'
                + '<div class="body">' + App.escapeHtml(c.text) + '</div>'
                + '</details>';
        }).join('');
        body.appendChild(cites);

        show(0);
    }

    /* ---------- 引用校验（幻觉治理）----------
       后端 verify 事件给的是逐句判定：supported / weak / nocite / refusal / plain。
       前端只做两件事：把不通过的句子标出来（不是删掉，是让用户看见），
       再在操作行最前面加一条汇总。绝不因为"没支撑"就改写模型原话。 */

    function applyVerify(msg, data) {
        if (!msg || !msg.card || !data) return;
        var detail = data.detail || [];

        if (detail.length) {
            msg.bubble.innerHTML = detail.map(function (s) {
                // 逐句重建，仍走 tidyAnswer，否则 ** 和 - 列表会在上色后又露出来
                var t = App.escapeHtml(tidyAnswer(s.text || ''));
                if (s.status === 'weak') {
                    var cov = typeof s.coverage === 'number' ? '，字符覆盖率 ' + s.coverage.toFixed(2) : '';
                    return '<span class="sent-weak" title="'
                        + App.escapeHtml('被引片段里找不到这句的对应表述' + cov) + '">' + t + '</span>';
                }
                if (s.status === 'nocite') {
                    return '<span class="sent-nocite" title="这句没有标注引用来源">' + t + '</span>';
                }
                return t;
            }).join('');
        }

        var supported = data.supported || 0;
        var weak = data.weak || 0;
        var nocite = data.nocite || 0;
        var fab = data.fabricatedCites || [];
        var row = actionRow(msg.card);

        var badge = el('span', 'verify-badge');
        if (fab.length) {
            badge.classList.add('err');
            badge.textContent = '引用校验：句中出现不存在的片段 [' + fab.join('][') + ']';
        } else if (weak + nocite === 0) {
            badge.classList.add('ok');
            badge.textContent = '引用校验：' + supported + '/' + (supported + weak) + ' 句有依据';
        } else {
            badge.classList.add('warn');
            badge.textContent = '引用校验：' + supported + '/' + (supported + weak) + ' 句有依据'
                + (weak ? ' · ' + weak + ' 句无支撑' : '')
                + (nocite ? ' · ' + nocite + ' 句未标来源' : '');
        }
        var rate = typeof data.hallucinationRate === 'number' ? data.hallucinationRate : 0;
        badge.title = '结构性幻觉率 ' + Math.round(rate * 100) + '%：按句统计的“无支撑 + 未标来源”占比，'
            + '只判断有没有出处，不判断语义对错。点“查可信度”可再做一次模型判定。';
        row.insertBefore(badge, row.firstChild);
    }

    /* ---------- 操作行：有帮助 / 需改进 / 复制 / 查可信度 ---------- */

    function actionRow(card) {
        var row = card.querySelector('.action-row');
        if (row) return row;
        row = el('div', 'action-row');
        card.appendChild(row);
        return row;
    }

    function addJudgeButton(card, answerText) {
        var wrap = card.querySelector('.cites');
        if (!wrap || !wrap._list || !wrap._list.length) return;
        if (!answerText || card.querySelector('.judge-btn')) return;

        var row = actionRow(card);
        var btn = el('button', 'act-btn judge-btn', '查可信度');
        btn.type = 'button';
        var out = el('span', 'judge-out');

        btn.addEventListener('click', function () {
            btn.disabled = true;
            btn.textContent = '检查中…';
            fetch('/api/chat/faithfulness', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    answer: answerText,
                    citations: wrap._list.map(function (c) {
                        return { source: c.source, text: c.text };
                    })
                })
            }).then(function (r) {
                if (!r.ok) throw new Error('HTTP ' + r.status);
                return r.json();
            }).then(function (d) {
                btn.remove();
                out.className = 'judge-out' + (d.faithful >= 0.8 ? ' ok' : (d.faithful >= 0 ? ' warn' : ''));
                if (typeof d.faithful !== 'number' || d.faithful < 0) {
                    out.textContent = '未能判定';
                } else {
                    out.textContent = '可信度 ' + d.faithful.toFixed(2)
                        + (d.comment ? ' · ' + d.comment : '')
                        + (d.unsupported && d.unsupported.length ? '（' + d.unsupported.length + ' 句无支撑）' : '');
                }
            }).catch(function (e) {
                btn.disabled = false;
                btn.textContent = '重试';
                out.textContent = '检查失败：' + e.message;
            });
        });

        row.appendChild(btn);
        row.appendChild(out);
    }

    /* ---------- 反馈（赞/踩）----------
       落到 localStorage，ops.html 的"差评归因"读同一份数据。
       没有账号体系时这是唯一诚实的做法：数据归属到"这台浏览器"。 */

    var ICON_UP = '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor"'
        + ' stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
        + '<path d="M7 22V11l5-8 1 1a3 3 0 011 3v3h5a2 2 0 012 2.3l-1.2 7A2 2 0 0117.8 22H7z"/>'
        + '<path d="M7 11H3v11h4"/></svg>';
    var ICON_DOWN = '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor"'
        + ' stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
        + '<path d="M17 2v11l-5 8-1-1a3 3 0 01-1-3v-3H5a2 2 0 01-2-2.3l1.2-7A2 2 0 016.2 2H17z"/>'
        + '<path d="M17 13h4V2h-4"/></svg>';
    var ICON_COPY = '<svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor"'
        + ' stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">'
        + '<rect x="9" y="9" width="11" height="11" rx="2.5"/><path d="M5 15V5a2 2 0 012-2h8"/></svg>';

    function copyText(text) {
        if (navigator.clipboard && navigator.clipboard.writeText) {
            return navigator.clipboard.writeText(text);
        }
        return new Promise(function (resolve, reject) {
            try {
                var ta = document.createElement('textarea');
                ta.value = text;
                ta.style.position = 'fixed';
                ta.style.opacity = '0';
                document.body.appendChild(ta);
                ta.select();
                document.execCommand('copy');
                document.body.removeChild(ta);
                resolve();
            } catch (e) { reject(e); }
        });
    }

    function addFeedback(card, question, answer) {
        if (!answer || card.querySelector('.fb-row')) return;

        var row = actionRow(card);
        row.classList.add('fb-row');

        var up = el('button', 'act-btn');
        up.type = 'button';
        up.title = '这个回答有用';
        up.innerHTML = ICON_UP + '<span>有帮助</span>';

        var down = el('button', 'act-btn');
        down.type = 'button';
        down.title = '这个回答不准确';
        down.innerHTML = ICON_DOWN + '<span>需改进</span>';

        var copy = el('button', 'act-btn');
        copy.type = 'button';
        copy.title = '复制这段回答';
        copy.innerHTML = ICON_COPY + '<span>复制</span>';

        var tip = el('span', 'act-tip');

        function vote(kind, btn, other) {
            var list = readJSON(FKEY, []);
            list.unshift({
                q: question, a: answer.slice(0, 300), vote: kind,
                ts: Date.now(), cid: conversationId,
                scope: scope.length ? scope[0] : '',
                categoryId: scopeCat || '',
                categoryName: scopeCat ? catName(scopeCat) : ''
            });
            writeJSON(FKEY, list.slice(0, 100));

            // 落库：localStorage 只留一份"本机记录"，真正的统计要看服务端。
            // 失败不打断交互——投票是锦上添花，不能因为它把页面弹一堆错。
            fetch('/api/chat/feedback', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    conversationId: conversationId,
                    question: question,
                    answer: answer,
                    vote: kind === 'down' ? 'DOWN' : 'UP',
                    traceId: card.getAttribute('data-trace') || null
                })
            }).catch(function () { /* 离线或网关异常时静默 */ });

            btn.classList.add(kind === 'down' ? 'voted-red' : 'voted-amber');
            other.classList.remove('voted-red', 'voted-amber');
            tip.textContent = kind === 'down' ? '已记录，可在运营与评测里归因' : '已记录，谢谢';
        }

        up.addEventListener('click', function () { vote('up', up, down); });
        down.addEventListener('click', function () { vote('down', down, up); });

        copy.addEventListener('click', function () {
            copyText(answer).then(function () {
                copy.querySelector('span').textContent = '已复制';
                setTimeout(function () { copy.querySelector('span').textContent = '复制'; }, 1500);
            }).catch(function () {
                tip.textContent = '复制失败，请手动选择文本';
            });
        });

        row.appendChild(up);
        row.appendChild(down);
        row.appendChild(copy);
        row.appendChild(tip);
    }

    /* ---------- 事件绑定 ---------- */

    sendBtn.addEventListener('click', function () {
        if (busy && controller) controller.abort();
        else ask();
    });

    questionInput.addEventListener('keydown', function (e) {
        if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
            e.preventDefault();
            ask();
        }
    });

    questionInput.addEventListener('input', autoGrow);

    if (agentToggle) {
        agentToggle.addEventListener('click', function () {
            if (busy) return;
            agentOn = !agentOn;
            agentToggle.setAttribute('aria-pressed', agentOn ? 'true' : 'false');
            modeHint.textContent = agentOn ? '深度检索 · 多步' : '单步检索';
            questionInput.placeholder = agentOn
                ? '适合跨章节的问题，例如：TCC 悬挂和幂等分别怎么防？'
                : '针对已入库文档提问，例如：整机保修期是多久？';
        });
    }

    if (suggests) {
        suggests.addEventListener('click', function (e) {
            var btn = e.target.closest('.sug');
            if (!btn || busy) return;
            questionInput.value = btn.getAttribute('data-q') || btn.textContent;
            autoGrow();
            questionInput.focus({ preventScroll: true });
        });
    }

    /* ---------- prompt 版本：挂到顶栏模式标签的 title 上 ----------
       新版顶栏没有独立的"运行信息"卡片了，版本号只在鼠标悬停时可见。 */

    fetch('/api/prompt/list').then(function (r) { return r.json(); }).then(function (list) {
        if (!modeTag || !list || !list.length) return;
        var pick = ['answer.system.zh.v2', 'react.zh.v1'];
        var shown = list.filter(function (p) { return pick.indexOf(p.key) >= 0; })
            .map(function (p) { return p.key.replace('answer.system.zh.', 'answer ').replace('react.zh.', 'react '); });
        modeTag.title = shown.length ? shown.join(' · ') : 'prompt ' + list.length + ' 个';
    }).catch(function () { /* 接口不可用就不显示 */ });

    /* ---------- 索引 / 范围 ---------- */

    App.fetchStats().then(function (s) {
        if (!s) {
            indexInfo.textContent = '索引不可用';
            return;
        }
        var n = Object.keys(s.documents || {}).length;
        allDocs = s.documents || {};
        indexInfo.textContent = n ? '已索引 ' + (s.totalChunks || 0) + ' 片' : '索引为空';
        sideChunks.textContent = s.totalChunks || 0;
        sideDocs.textContent = n;
        indexInfo.classList.toggle('empty-index', !n);
        renderScope();
    });

    /* 分类是一次独立请求：索引接口只认"文档"，分类归属在另一个 store 里，
       合并成一次请求会让知识库接口多背一份与检索无关的数据。 */
    fetch('/api/kb/categories').then(function (r) { return r.json(); }).then(function (d) {
        catData = d || null;
        // 分类被删/改名后，之前选中的分类可能已经不存在，这里必须核一次，否则会一直发无效 categoryId
        if (scopeCat && scopeCat !== 'uncategorized' && catData
            && !(catData.categories || []).some(function (c) { return c.id === scopeCat; })) {
            scopeCat = '';
        }
        renderScope();
    }).catch(function () { /* 分类接口不可用就退化成只能按文档选 */ });

    /* ---------- 从首页入口跳转过来时，高亮对应区域 ---------- */

    var focus = new URLSearchParams(location.search).get('focus');
    if (focus) {
        var map = {
            history: document.querySelector('.sidebar'),
            scope: scopeList,
            answer: chatBox,
            feedback: chatBox
        };
        var target = map[focus];
        if (target) {
            target.classList.add('flash');
            setTimeout(function () { target.classList.remove('flash'); }, 1800);
        }
        if (focus === 'scope') questionInput.focus({ preventScroll: true });
    }

    rememberSession();
    renderSessions();

    /* 刷新后别停在空白页：当前会话在列表里就把正文放回来，
       否则用户会以为"历史是空的、点了也没反应"。 */
    if (sessions.some(function (s) { return s.id === conversationId; })) {
        openSession(conversationId);
    } else {
        questionInput.focus({ preventScroll: true });
    }
});