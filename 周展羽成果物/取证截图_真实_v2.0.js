// 纯真实取证截图（第五次迭代 · 周展羽）
// 与 v1 的区别：不插断言条、不画卡片，只截浏览器真实渲染的接口响应 / 系统页面
// 运行：node 取证截图_真实_v2.0.js
// 依赖：puppeteer-core + 本机 Chrome；目标服务 http://127.0.0.1:3002
const puppeteer = require('D:/wrokbuddyzoon/测试成果物/第四次迭代_测试/_归档/node/node_modules/puppeteer-core');
const CHROME = 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const BASE = 'http://127.0.0.1:3002';
const OUT = 'D:/wrokbuddyzoon/测试成果物/第五次迭代_测试/截图证据';
const fs = require('fs');
fs.mkdirSync(OUT, { recursive: true });

const http = require('http');
function api(method, path, cookie, body) {
  return new Promise((resolve) => {
    const data = body ? JSON.stringify(body) : null;
    const headers = {};
    if (data) { headers['Content-Type'] = 'application/json'; headers['Content-Length'] = Buffer.byteLength(data); }
    if (cookie) headers['Cookie'] = cookie;
    const req = http.request(BASE + path, { method, headers }, (res) => {
      let buf = ''; res.on('data', d => buf += d);
      res.on('end', () => resolve({ status: res.statusCode, body: buf, setCookie: res.headers['set-cookie'] }));
    });
    if (data) req.write(data);
    req.end();
  });
}
const ck = r => (r.setCookie || []).map(s => s.split(';')[0]).join('; ');
const sleep = ms => new Promise(r => setTimeout(r, ms));

(async () => {
  const browser = await puppeteer.launch({ executablePath: CHROME, headless: 'new', protocolTimeout: 60000, args: ['--no-sandbox'] });
  try {
    // ===== 证据1：越权拦截（SEC-13/14）—— 浏览器真实访问接口，截原始 404 JSON =====
    const suffix = Date.now().toString().slice(-6);
    const ua = 'evdA_' + suffix, ub = 'evdB_' + suffix;
    await api('POST', '/api/customer/register', null, { username: ua, password: 'password8', phone: '13800001001', defaultPlace: 'A的默认地址' });
    await api('POST', '/api/customer/register', null, { username: ub, password: 'password8', phone: '13800001002', defaultPlace: 'B的默认地址' });
    const ca = ck(await api('POST', '/api/customer/login', null, { username: ua, password: 'password8' }));
    const respB = await api('POST', '/api/customer/login', null, { username: ub, password: 'password8' });
    const cb = ck(respB);
    // A 下单
    const pr = await api('GET', '/api/products?page=1&size=3');
    let jp; try { jp = JSON.parse(pr.body); } catch (e) { jp = {}; }
    const items = jp.items || jp.products || jp.content || [];
    let orderId = 1;
    if (items.length) {
      const pid = items[0].id;
      await api('POST', '/api/cart', ca, { productId: pid, quantity: 1 });
      const cart = await api('GET', '/api/cart', ca);
      let cartId = 1; try { cartId = (JSON.parse(cart.body).items || [])[0].id || 1; } catch (e) {}
      const co = await api('POST', '/api/orders', ca, { cartItemIds: [cartId] });
      let jo; try { jo = JSON.parse(co.body); } catch (e) {}
      orderId = jo.id || 1;
    }
    // 浏览器种 B 的会话 cookie，然后真实访问 A 的订单接口
    const p1 = await browser.newPage();
    await p1.setViewport({ width: 1280, height: 720 });
    await p1.setCookie({ name: 'customer_session', value: cb.split('=').slice(1).join('='), url: BASE });
    const targetUrl = BASE + '/api/orders/' + orderId;
    await p1.goto(targetUrl, { waitUntil: 'networkidle2', timeout: 30000 });
    await sleep(600);
    // 纯真实截图：只截浏览器渲染的接口响应，不插任何东西
    await p1.screenshot({ path: OUT + '/SEC-13_越权访问被拦截.png', fullPage: true });
    console.log('saved: SEC-13_越权访问被拦截.png');
    console.log('  URL:', targetUrl, '(客户B会话访问客户A的订单)');
    await p1.close();

    // ===== 证据2：XSS 渲染层转义 —— 浏览器真实打开商品页，截搜索出的商品名原样 =====
    // 找一个能登录的卖家账号（尝试两个已知口令）
    let seller = null;
    for (const pw of ['admin1234', 'admin1234']) {
      const r = await api('POST', '/api/auth/login', null, { username: 'admin', password: pw });
      if (r.status === 200) { seller = ck(r); break; }
    }
    if (seller) {
      const cats = await api('GET', '/api/admin/categories', seller);
      let jc; try { jc = JSON.parse(cats.body); } catch (e) { jc = {}; }
      const catArr = jc.items || jc.categories || jc.content || [];
      let catId = null;
      for (const c of catArr) {
        if (c.children && c.children.length) { catId = c.children[0].id; break; }
        if (c.parentId) { catId = c.id; break; }
      }
      if (!catId && catArr.length) catId = catArr[0].id;
      if (catId) {
        const payload = '<img src=x onerror=alert(1)>XSS测试';
        await api('POST', '/api/admin/products', seller, {
          name: payload, price: 9.9, stock: 5, categoryId: catId,
          description: 'XSS 渲染层验证用商品', images: []
        });
      }
    }
    const p2 = await browser.newPage();
    await p2.setViewport({ width: 1280, height: 820 });
    let dialogs = 0;
    p2.on('dialog', async d => { dialogs++; await d.dismiss(); });
    await p2.goto(BASE + '/index.html', { waitUntil: 'domcontentloaded', timeout: 30000 });
    await sleep(1500);
    // 真实操作搜索框筛出 XSS 商品
    await p2.evaluate(() => {
      const input = document.querySelector('input[type="search"], input[placeholder*="搜索"], #searchInput') || document.querySelector('input');
      if (!input) return;
      input.value = 'XSS商品';
      input.dispatchEvent(new Event('input', { bubbles: true }));
      const btn = Array.from(document.querySelectorAll('button')).find(b => b.textContent.includes('搜索'));
      if (btn) btn.click();
    });
    await sleep(1500);
    // 滚动到含 payload 的商品名（排除下拉选项）
    const card = await p2.evaluate(() => {
      const all = Array.from(document.querySelectorAll('*'));
      const el = all.find(e => {
        if (['OPTION','OPTGROUP','LABEL','SELECT','SCRIPT'].includes(e.tagName)) return false;
        if (e.children.length) return false;
        const t = e.textContent || '';
        return t.includes('XSS商品') && t.includes('<');
      });
      if (!el) return { found: false };
      el.scrollIntoView({ block: 'center' });
      return { found: true, text: el.textContent.slice(0, 80) };
    });
    await sleep(400);
    // 纯真实截图：只截页面原样，不插断言条；弹窗计数只打印到日志
    await p2.screenshot({ path: OUT + '/XSS-E2E_渲染层转义.png', fullPage: false });
    console.log('saved: XSS-E2E_渲染层转义.png');
    console.log('  商品名元素:', JSON.stringify(card), '| 弹窗次数(仅日志):', dialogs);
    await p2.close();
  } finally {
    await browser.close();
  }
})().catch(e => { console.error('ERR', e); process.exit(1); });
