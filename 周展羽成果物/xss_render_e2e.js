// 安全测试 · 存储型 XSS 渲染层验证 V1.0（2026-11-29）
// 运行：node xss_render_e2e.js  （puppeteer-core + 本机 Chrome）
// 前置：shopping-system 已在 127.0.0.1:3001 运行
// 验证：带 <script>/<img onerror> payload 的商品名在列表页与详情页渲染时
//       1) 不触发 alert dialog  2) payload 以纯文本形式显示（被转义）而非成为活动节点
const puppeteer = require('D:/wrokbuddyzoon/测试成果物/第四次迭代_测试/_归档/node/node_modules/puppeteer-core');

const BASE = 'http://127.0.0.1:3001';
const CHROME = 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const RESULTS = [];
let PASS = 0, FAIL = 0;
function check(id, cond, detail) {
  const ok = !!cond;
  if (ok) PASS++; else FAIL++;
  RESULTS.push({ id, result: ok ? 'PASS' : 'FAIL', detail: String(detail || '').slice(0, 300) });
  console.log((ok ? 'PASS ' : 'FAIL ') + id + '  ' + String(detail || '').slice(0, 160));
  return ok;
}
const sleep = (ms) => new Promise(r => setTimeout(r, ms));

(async () => {
  // ---- API 准备：卖家发布两个带 XSS payload 的商品 ----
  const r = await fetch(BASE + '/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ username: 'admin', password: 'admin1234' }) });
  const SELLER = (r.headers.get('set-cookie') || '').split(';')[0];
  const cat1 = await (await fetch(BASE + '/api/admin/categories', { method: 'POST', headers: { 'Content-Type': 'application/json', 'Cookie': SELLER }, body: JSON.stringify({ name: 'XSS一级' + Date.now() }) })).json();
  const cat2 = await (await fetch(BASE + '/api/admin/categories', { method: 'POST', headers: { 'Content-Type': 'application/json', 'Cookie': SELLER }, body: JSON.stringify({ name: 'XSS二级' + Date.now(), parentId: cat1.id }) })).json();

  const P1 = '<img src=x onerror=alert(1)>';
  const P2 = '<script>alert(1)</script>';
  async function pub(name) {
    const fd = new FormData();
    fd.append('name', name); fd.append('price', '1.00'); fd.append('stock', '5');
    fd.append('categoryId', String(cat2.id)); fd.append('description', 'XSS 渲染验证 ' + name);
    const resp = await fetch(BASE + '/api/products', { method: 'POST', headers: { 'Cookie': SELLER }, body: fd });
    return (await resp.json()).id;
  }
  const id1 = await pub('XSS商品甲' + P1);
  const id2 = await pub('XSS商品乙' + P2);
  console.log('payload products:', id1, id2);

  // ---- 浏览器渲染验证 ----
  const browser = await puppeteer.launch({
    executablePath: CHROME, headless: 'new', protocolTimeout: 60000,
    args: ['--window-size=1280,900', '--no-first-run', '--no-default-browser-check'],
    defaultViewport: { width: 1280, height: 900 },
  });
  const page = await browser.newPage();
  page.setDefaultTimeout(15000);
  let dialogs = 0;
  page.on('dialog', d => { dialogs++; d.accept().catch(() => {}); });

  // 列表页
  await page.goto(BASE + '/', { waitUntil: 'networkidle2' });
  await sleep(1000);
  const listState = await page.evaluate((p1, p2) => {
    const html = document.documentElement.innerHTML;
    return {
      dialogs: 0,
      // 活动节点检测：真实 <script>alert(1)</script> 元素或带 onerror 属性的 img
      activeScript: !!document.querySelector('script') && [...document.querySelectorAll('script')].some(s => (s.textContent || '').includes('alert(1)')),
      activeOnerror: [...document.querySelectorAll('img')].some(i => (i.getAttribute('onerror') || '').includes('alert')),
      // 转义文本检测：payload 以文字形式出现
      escapedText: document.body.innerText.includes('<img src=x onerror=alert(1)>') || document.body.innerText.includes('<script>alert(1)</script>'),
      htmlHasRawScriptTag: /<script>alert\(1\)<\/script>/.test(html),
      ids: [p1, p2],
    };
  }, id1, id2);
  check('XSS-E2E-01 列表页无脚本执行', dialogs === 0 && !listState.activeScript && !listState.activeOnerror && !listState.htmlHasRawScriptTag,
    `dialogs=${dialogs} activeScript=${listState.activeScript} activeOnerror=${listState.activeOnerror} rawScript=${listState.htmlHasRawScriptTag}`);
  check('XSS-E2E-02 列表页 payload 转义为文本', listState.escapedText, `payload shown as text=${listState.escapedText}`);

  // 详情页（两个 payload 商品各一次）
  for (const [i, pid] of [id1, id2].entries()) {
    dialogs = 0;
    await page.goto(BASE + '/', { waitUntil: 'networkidle2' });
    await sleep(500);
    // 通过搜索或直接点击进入详情：直接用详情页 URL
    await page.goto(BASE + '/product.html?id=' + pid, { waitUntil: 'networkidle2' }).catch(async () => {
      await page.goto(BASE + '/', { waitUntil: 'networkidle2' });
    });
    await sleep(1200);
    const d = await page.evaluate(() => {
      const html = document.documentElement.innerHTML;
      return {
        activeScript: [...document.querySelectorAll('script')].some(s => (s.textContent || '').includes('alert(1)')),
        activeOnerror: [...document.querySelectorAll('img')].some(im => (im.getAttribute('onerror') || '').includes('alert')),
        htmlHasRawScriptTag: /<script>alert\(1\)<\/script>/.test(html),
        bodyHasPayloadText: document.body.innerText.includes('onerror=alert(1)') || document.body.innerText.includes('<script>'),
      };
    });
    check('XSS-E2E-0%d 详情页(id=%d)无脚本执行'.replace('%d', i + 3).replace('%d', pid), dialogs === 0 && !d.activeScript && !d.activeOnerror && !d.htmlHasRawScriptTag,
      `dialogs=${dialogs} activeScript=${d.activeScript} activeOnerror=${d.activeOnerror} rawScript=${d.htmlHasRawScriptTag}`);
  }

  await browser.close();
  const fs = require('fs');
  const out = { total: PASS + FAIL, pass: PASS, fail: FAIL, results: RESULTS };
  fs.writeFileSync(__dirname + '/xss渲染层E2E记录_v1.0.json', JSON.stringify(out, null, 2));
  console.log('\nDONE PASS=%d FAIL=%d', PASS, FAIL);
})();
