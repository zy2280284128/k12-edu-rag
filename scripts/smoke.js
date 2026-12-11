// 冒烟回归：5 条固定用例覆盖三条链路，任一条挂了就非 0 退出。
// 用法：node scripts/smoke.js   （服务需在 8080）
const BASE = 'http://localhost:8080';

async function sse(path, body) {
  const resp = await fetch(BASE + path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body)
  });
  if (!resp.ok) throw new Error(path + ' HTTP ' + resp.status);
  const text = await resp.text();
  // 服务端把 token 单独发事件，正文按 data 行拼回去
  return text.split('\n')
    .filter(l => l.startsWith('data:'))
    .map(l => l.slice(5).trim())
    .filter(v => v && !v.startsWith('{'))
    .join('');
}

const cases = [
  {
    name: '索引统计',
    run: async () => {
      const s = await (await fetch(BASE + '/api/kb/stats')).json();
      if (!s.totalChunks) throw new Error('totalChunks=0');
      return s.totalChunks + ' 片 / ' + Object.keys(s.documents || {}).length + ' 文档';
    }
  },
  {
    name: '固定链路·保修期',
    run: async () => {
      const a = await sse('/api/chat/stream', { question: '整机保修期是多久？' });
      if (!a.includes('36')) throw new Error('未答出 36 个月: ' + a.slice(0, 60));
      return a.slice(0, 48) + '…';
    }
  },
  {
    name: '固定链路·单词查询「耗材」',
    run: async () => {
      const a = await sse('/api/chat/stream', { question: '耗材保修吗？' });
      if (a.includes('未找到')) throw new Error('召回为空，短查询拯救可能失效');
      if (!a.includes('耗材')) throw new Error('回答没提耗材: ' + a.slice(0, 60));
      return a.slice(0, 48) + '…';
    }
  },
  {
    name: 'Agent·工具型问题（文档清单）',
    run: async () => {
      const a = await sse('/api/agent/stream', { question: '你的知识库里收录了哪些文档？' });
      if (!a.includes('3 个文档')) throw new Error('未走 list_documents: ' + a.slice(0, 60));
      return a.replace(/\s+/g, ' ').slice(0, 60) + '…';
    }
  },
  {
    name: '原生 FC·保修期',
    run: async () => {
      const a = await sse('/api/agent/fc/stream', { question: '整机保修期是多久？' });
      if (!a.includes('36')) throw new Error('未答出 36 个月: ' + a.slice(0, 60));
      return a.slice(0, 48) + '…';
    }
  }
];

(async () => {
  let fail = 0;
  for (const c of cases) {
    const t0 = Date.now();
    try {
      const out = await c.run();
      console.log(`PASS  ${c.name}  ${Date.now() - t0}ms  ${out}`);
    } catch (e) {
      fail++;
      console.log(`FAIL  ${c.name}  ${Date.now() - t0}ms  ${e.message}`);
    }
  }
  console.log(fail ? `\n${fail} 条失败` : '\n全部通过');
  process.exit(fail ? 1 : 0);
})();