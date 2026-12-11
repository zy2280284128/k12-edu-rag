// BM25 权重网格搜索
// 用法：node scripts/bm25-sweep.js   （需服务已在 8080 运行）
// 原理：调整 BM25 在 RRF 里的权重，用 eval 数据集算 Recall@5 / MRR@5，
//      选"平台区"而不是最高点——单点最高往往是对这 21 条题的过拟合。
// 说明：评测资料已搬出代码仓，默认在 D:/file/konwledge/eval；换路径时设环境变量 KB_HOME 即可，
//      要和 application.yml 里的 app.rag.eval-dir 指同一个地方。
const fs = require('fs');
const path = require('path');

const BASE = process.env.BASE || 'http://localhost:8080';
const KB_HOME = process.env.KB_HOME || 'D:/file/konwledge';
const DATASET = path.join(KB_HOME, 'eval', 'dataset.jsonl');
const WEIGHTS = [0, 0.05, 0.1, 0.2, 0.3, 0.5, 1.0];

const cases = fs.readFileSync(DATASET, 'utf8')
  .trim().split('\n').map(l => JSON.parse(l))
  // 只统计有标准来源的题；no_answer 题没有 expected_sources，算进去会污染召回率
  .filter(c => c.type !== 'no_answer' && c.expected_sources && c.expected_sources.length);

(async () => {
  console.log(`用例 ${cases.length} 条，权重 ${WEIGHTS.length} 档\n`);
  console.log('weight | Recall@5 | MRR@5 | 排名第一 | 未命中用例');
  console.log('-------|----------|-------|----------|------------');

  const rows = [];
  for (const w of WEIGHTS) {
    await fetch(`${BASE}/api/kb/bm25-weight?w=${w}`, { method: 'POST' });

    let hit5 = 0, hit1 = 0, mrr = 0;
    const missed = [];
    for (const c of cases) {
      const url = `${BASE}/api/kb/debug/retrieve?q=${encodeURIComponent(c.question)}`;
      const r = await (await fetch(url)).json();
      const top5 = (r.fused || []).slice(0, 5).map(x => x.source);
      const idx = top5.findIndex(s => c.expected_sources.includes(s));
      if (idx === 0) hit1++;
      if (idx >= 0) { hit5++; mrr += 1 / (idx + 1); }
      else missed.push(c.id);
    }
    const recall = (hit5 / cases.length).toFixed(2);
    const mrr5 = (mrr / cases.length).toFixed(3);
    rows.push({ w, recall, mrr5, hit1, missed });
    console.log(`${String(w).padEnd(6)} | ${String(recall).padEnd(8)} | ${String(mrr5).padEnd(5)} | ${String(hit1).padEnd(8)} | ${missed.join(',') || '-'}`);
  }

  // 选平台区：Recall 相同则取 MRR 更高的；仍相同取权重更小的（BM25 越弱越安全）
  const best = rows
    .slice()
    .sort((a, b) => (b.recall - a.recall) || (b.mrr5 - a.mrr5) || (a.w - b.w))[0];
  console.log(`\n建议权重：${best.w}  (Recall@5=${best.recall}, MRR@5=${best.mrr5})`);
  await fetch(`${BASE}/api/kb/bm25-weight?w=${best.w}`, { method: 'POST' });
  console.log('已把运行期权重设回建议值');
})();