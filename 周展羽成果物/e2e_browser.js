// 升级C 端到端测试 V1.0（2026-11-29）
// 运行：node e2e_browser.js   （puppeteer-core + 本机 Chrome）
// 前置：shopping-system 已在 127.0.0.1:3000 运行
const path = require('path');
const puppeteer = require('D:/wrokbuddyzoon/测试成果物/第四次迭代_测试/_归档/node/node_modules/puppeteer-core');

const BASE = 'http://127.0.0.1:3000';
const CHROME = 'C:/Program Files/Google/Chrome/Application/chrome.exe';
const RESULTS = [];
let PASS = 0, FAIL = 0;

function check(id, cond, detail) {
  const ok = !!cond;
  if (ok) PASS++; else FAIL++;
  RESULTS.push({ id, result: ok ? 'PASS' : 'FAIL', detail: String(detail || '').slice(0, 300) });
  console.log((ok ? 'PASS ' : 'FAIL ') + id + '  ' + String(detail || '').slice(0, 140));
  return ok;
}

const sleep = (ms) => new Promise(r => setTimeout(r, ms));

async function text(page) {
  return page.evaluate(() => document.body.innerText);
}

async function clickByText(page, selector, keyword) {
  const ok = await page.evaluate((sel, kw) => {
    const els = [...document.querySelectorAll(sel)];
    const el = els.find(e => e.textContent.trim().includes(kw));
    if (el) { el.click(); return true; }
    return false;
  }, selector, keyword);
  await sleep(600);
  return ok;
}

(async () => {
  const browser = await puppeteer.launch({
    executablePath: CHROME,
    headless: 'new', protocolTimeout: 60000,
    args: ['--window-size=1280,900', '--no-first-run', '--no-default-browser-check'],
    defaultViewport: { width: 1280, height: 900 },
  });
  const page = await browser.newPage();
  page.setDefaultTimeout(15000);
  page.on('dialog', d => d.accept().catch(() => {}));
  const tag = 'e2e' + Math.random().toString(36).slice(2, 8);

  // ---- 准备：API 造类别与商品（卖家）----
  let r = await fetch(BASE + '/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ username: 'admin', password: 'admin1234' }) });
  const setc = r.headers.get('set-cookie') || '';
  const SELLER = setc.split(';')[0];
  const cat = await (await fetch(BASE + '/api/admin/categories', { method: 'POST', headers: { 'Content-Type': 'application/json', 'Cookie': SELLER }, body: JSON.stringify({ name: 'E2E一级' + tag }) })).json();
  const cat2 = await (await fetch(BASE + '/api/admin/categories', { method: 'POST', headers: { 'Content-Type': 'application/json', 'Cookie': SELLER }, body: JSON.stringify({ name: 'E2E二级' + tag, parentId: cat.id }) })).json();
  const fd = new FormData();
  fd.append('name', 'E2E测试商品' + tag);
  fd.append('price', '10.00');
  fd.append('stock', '5');
  fd.append('categoryId', String(cat2.id));
  fd.append('description', 'E2E 商品');
  const pr = await (await fetch(BASE + '/api/products', { method: 'POST', headers: { 'Cookie': SELLER }, body: fd })).json();
  const PID = pr.id;
  console.log('prepared product', PID);

  // ---- E2E-01 注册 + 登录 ----
  await page.goto(BASE + '/register.html', { waitUntil: 'networkidle2' });
  await page.type('input[name=username]', tag + 'user');
  await page.type('input[name=password]', 'password8');
  await page.type('input[name=confirm]', 'password8');
  await page.type('input[name=phone]', '13900000001');
  await page.type('input[name=defaultPlace]', 'E2E默认地点');
  await Promise.all([page.waitForNavigation({ waitUntil: 'networkidle2' }).catch(() => {}), page.click('button')]);
  await sleep(500);
  await page.goto(BASE + '/customer-login.html', { waitUntil: 'networkidle2' });
  await page.type('input[name=username]', tag + 'user');
  await page.type('input[name=password]', 'password8');
  await Promise.all([page.waitForNavigation({ waitUntil: 'networkidle2' }).catch(() => {}), page.click('button')]);
  await sleep(500);
  await page.goto(BASE + '/index.html', { waitUntil: 'networkidle2' });
  let t = await text(page);
  check('C5-E-01', t.includes(tag + 'user'), 'register+login via UI, nav shows username');

  // ---- E2E-02 地址簿：添加 + 设默认 ----
  await page.goto(BASE + '/addresses.html', { waitUntil: 'networkidle2' });
  await page.type('#new-address', '广东省韶关市E2E路1号');
  await clickByText(page, '#add-form button', '添加地址');
  await sleep(400);
  t = await text(page);
  const hasAddr = t.includes('广东省韶关市E2E路1号');
  const setDef = await clickByText(page, '#address-list button', '设为默认');
  await sleep(400);
  t = await text(page);
  check('C5-E-02', hasAddr && setDef, 'address added & set default visible in list');

  // ---- E2E-03 下单 + 支付 ----
  await page.goto(BASE + '/index.html?q=E2E', { waitUntil: 'networkidle2' });
  await sleep(400);
  const opened = await page.evaluate((pid) => {
    const a = [...document.querySelectorAll('#list a, #list button, #list .card')].find(e => e.textContent.includes('E2E测试商品'));
    if (a) { a.click(); return true; }
    return false;
  }, PID);
  await sleep(600);
  await page.evaluate(() => { const b = document.querySelector('#add-to-cart'); if (b) b.click(); });
  await sleep(600);
  await page.goto(BASE + '/cart.html', { waitUntil: 'networkidle2' });
  await sleep(600);
  await page.evaluate(() => { const c = document.querySelector('input[data-pick]'); if (c && !c.checked) c.click(); });
  await sleep(300);
  t = await text(page);
  const inCart = t.includes('E2E测试商品' + tag);
  await clickByText(page, 'button', '提交订单');
  await sleep(600);
  t = await text(page);
  const addrAuto = t.includes('广东省韶关市E2E路1号');
  await clickByText(page, '#checkout-dialog button, button', '确认提交订单');
  await sleep(1200);
  // 支付页（可能自动跳转，也可能需要从订单页进入）
  if (!page.url().includes('payment')) {
    await page.goto(BASE + '/orders.html', { waitUntil: 'networkidle2' });
    await clickByText(page, '#content a, #content button', '支付');
    await sleep(800);
  }
  t = await text(page);
  const fourChannel = t.includes('银行卡') && t.includes('信用卡') && t.includes('支付宝') && t.includes('微信');
  await page.evaluate(() => { const c = document.querySelector('.pay-channel'); if (c) c.click(); });
  await sleep(300);
  await page.evaluate(() => { const b = document.querySelector('#pay'); if (b) b.click(); });
  await sleep(1200);
  await page.goto(BASE + '/orders.html', { waitUntil: 'networkidle2' });
  await sleep(600);
  t = await text(page);
  check('C5-E-03', inCart && addrAuto && fourChannel && t.includes('已支付'),
        'cart->checkout(address auto)->payment(4 channels)->paid; orders page shows 已支付=' + t.includes('已支付'));

  // ---- E2E-04 已付款期间库存拦截（卖家后台改 0）----
  // 新开卖家会话（独立隐身上下文，避免覆盖买家 cookie）
  const ctx2 = await browser.createBrowserContext();
  const spage = await ctx2.newPage();
  spage.setDefaultTimeout(15000);
  spage.on('dialog', d => d.accept().catch(() => {}));
  await spage.goto(BASE + '/login.html', { waitUntil: 'networkidle2' });
  await spage.type('input[name=username]', 'admin');
  await spage.type('input[name=password]', 'admin1234');
  await Promise.all([spage.waitForNavigation({ waitUntil: 'networkidle2' }).catch(() => {}), spage.click('button')]);
  await sleep(500);
  await spage.goto(BASE + '/admin.html', { waitUntil: 'networkidle2' });
  await sleep(600);
  const stockClicked = await spage.evaluate((pid) => {
    const b = document.querySelector('[data-stock="' + pid + '"]');
    if (b) { b.click(); return true; }
    return false;
  }, PID);
  await sleep(600);
  let blocked = false;
  try {
    const stockInput = await spage.$('#edit-dialog input[name=stock], #edit-dialog input[type=number], #edit-dialog input');
    if (stockInput) {
      await stockInput.evaluate(e => { e.value = ''; });
      await stockInput.type('0');
      await clickByText(spage, '#edit-dialog button, #edit-form button', '保存');
      await sleep(800);
    }
  } catch (e) { console.log('stock dialog step error:', e.message); }
  const st2 = await text(spage);
  blocked = st2.includes('已付款') || st2.includes('已支付') || st2.includes('开始发货') || st2.includes('无法');
  check('C5-E-04', stockClicked && blocked, 'stock->0 blocked while paid order exists; notice seen=' + blocked);

  // ---- E2E-05 卖家推进到开始发货（填单号）----
  await spage.goto(BASE + '/seller-orders.html', { waitUntil: 'networkidle2' });
  await sleep(600);
  let adv1 = await clickByText(spage, '#content button', '推进到「商家确认」');
  await sleep(500);
  let adv2 = await clickByText(spage, '#content button', '推进到「备货完成」');
  await sleep(500);
  await clickByText(spage, '#content button', '推进到「开始发货」');
  await sleep(700);
  const hasDialog = !!(await spage.$('#ship-dialog'));
  if (hasDialog) {
    await spage.type('#ship-tracking', 'SF' + Math.random().toString(36).slice(2, 10).toUpperCase());
    await clickByText(spage, '#ship-dialog button', '确认发货');
    await sleep(800);
  }
  const st3 = await text(spage);
  check('C5-E-05', adv1 && adv2 && st3.includes('开始发货'), 'advance x3 via UI, shipped with trackingNo');

  // ---- E2E-06 买家查物流 ----
  await page.goto(BASE + '/orders.html', { waitUntil: 'networkidle2' });
  await clickByText(page, '#content a, #content button', '物流');
  await sleep(800);
  t = await text(page);
  check('C5-E-06', page.url().includes('logistics') && (t.includes('物流') && (t.includes('SF') || t.includes('单号'))),
        'logistics page shows tracking info');

  // ---- E2E-07 确认收货 ----
  await page.goto(BASE + '/orders.html', { waitUntil: 'networkidle2' });
  const conf = await clickByText(page, '#content button', '确认收货');
  await sleep(900);
  t = await text(page);
  check('C5-E-07', conf && t.includes('交易完成'), 'confirm receipt -> 交易完成 shown in orders page');

  // ---- E2E-08 售后申请（UI：从我的订单明细进入）----
  await page.goto(BASE + '/orders.html', { waitUntil: 'networkidle2' });
  await sleep(700);
  const entryClicked = await clickByText(page, '#content a, #content button', '售后');
  await sleep(1000);
  const lineReady = await page.evaluate(() => {
    const line = document.querySelector('#apply-line');
    return line && !line.textContent.includes('正在核对');
  });
  await page.evaluate(() => { const i = document.querySelector('#after-title'); if (i) i.value = ''; });
  await page.type('#after-title', 'E2E售后申请：商品破损');
  await page.evaluate(() => { const b = document.querySelector('#after-submit'); if (b) b.click(); });
  await sleep(1200);
  t = await text(page);
  const listed = t.includes('E2E售后申请');
  check('C5-E-08', entryClicked && lineReady && listed && t.includes('待处理'),
        'entry=' + entryClicked + ', applyFormReady=' + lineReady + ', listShowsTitle=' + listed + ', pending=' + t.includes('待处理'));

  // ---- C5-E-09 卖家售后处理（仅退款，趁第一条申请还是待处理）----
  await spage.goto(BASE + '/seller-after-sales.html', { waitUntil: 'networkidle2' });
  await sleep(800);
  const rf = await spage.evaluate(() => {
    const b = [...document.querySelectorAll('#after-list button')].find(x => x.textContent.trim() === '退款');
    if (b) { b.click(); return true; }
    return false;
  });
  await sleep(1000);
  t = await text(spage);
  check('C5-E-09', rf && t.includes('已完成') && t.includes('E2E售后申请'),
        'seller refund clicked=' + rf + '; completed shown=' + t.includes('已完成'));

  // ---- C5-E-10 再次申请并撤销 -> 已关闭 ----
  await page.goto(BASE + '/orders.html', { waitUntil: 'networkidle2' });
  await sleep(700);
  await clickByText(page, '#content a, #content button', '售后');
  await sleep(1000);
  await page.evaluate(() => { const i = document.querySelector('#after-title'); if (i) i.value = ''; });
  await page.type('#after-title', 'E2E第二次申请待撤销');
  await page.evaluate(() => { const b = document.querySelector('#after-submit'); if (b) b.click(); });
  await sleep(1200);
  const wd = await clickByText(page, '#after-list button', '撤销申请');
  await sleep(900);
  t = await text(page);
  check('C5-E-10', wd && t.includes('已关闭') && t.includes('E2E第二次申请待撤销'),
        're-apply + withdraw clicked=' + wd + '; closed shown=' + t.includes('已关闭'));

  // 截图存档
  await page.screenshot({ path: path.join(__dirname, 'e2e_买家最终状态.png'), fullPage: true });
  await spage.screenshot({ path: path.join(__dirname, 'e2e_卖家售后台.png'), fullPage: true });

  await browser.close();
  console.log('\n===== E2E 汇总：PASS %d / FAIL %d / 共 %d ====='.replace('%d', PASS).replace('%d', FAIL).replace('%d', PASS + FAIL));
  require('fs').writeFileSync(path.join(__dirname, '端到端测试记录_升级C_v1.0.json'),
    JSON.stringify({ base: BASE, branch: 'projectc4 (fe989fd)', results: RESULTS, summary: { pass: PASS, fail: FAIL, total: PASS + FAIL } }, null, 2));
  console.log('records written: 端到端测试记录_升级C_v1.0.json');
})().catch(e => { console.error('E2E ABORT:', e.message); process.exit(1); });
