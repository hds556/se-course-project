'use strict';

(() => {
  const $ = selector => document.querySelector(selector);
  const seller = document.body.dataset.afterSalesRole === 'seller';
  const listUrl = seller ? '/api/admin/after-sales' : '/api/after-sales';
  const statusLabels = { pending: '待处理', completed: '已完成', closed: '已关闭' };
  const channelLabels = { alipay: '支付宝', wechat: '微信支付', bank_card: '银行卡', credit_card: '信用卡' };
  let records = [], previewUrls = [], applyTarget = null, listRequest = 0;

  async function api(url, options) {
    try { return await request(url, options); }
    catch (error) {
      if (error.status === 401) {
        if (seller) location.href = '/login.html';
        else toLogin();
      }
      throw error;
    }
  }

  const post = url => api(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{}' });
  const notice = (text, kind = 'info') => setNotice('#after-notice', text, kind);
  const isPending = record => record.status === 'pending';
  const timeValue = value => Number.isFinite(Date.parse(value)) ? Date.parse(value) : 0;

  function imageUrl(value) {
    try {
      const url = new URL(String(value), location.origin);
      return url.origin === location.origin && ['http:', 'https:'].includes(url.protocol) ? url.href : '';
    } catch (_) { return ''; }
  }

  function resultText(record) {
    const parts = [];
    if (record.resolutionLabel) parts.push(record.resolutionLabel);
    if (Number(record.refundAmountCents) > 0) {
      const channel = record.payChannelLabel || channelLabels[record.payChannel] || record.payChannel || '原支付渠道';
      const refundLabel = record.refundReused ? '该明细已退' : '退款';
      parts.push(`${refundLabel} ${money(record.refundAmountCents)}，原渠道：${channel}`);
    }
    if (Number(record.restoredQuantity) > 0) parts.push(`已回补库存 ${record.restoredQuantity} 件`);
    if (record.completedAt) parts.push(`处理时间：${fmtTime(record.completedAt)}`);
    return parts.join(' · ');
  }

  function card(record) {
    const status = statusLabels[record.status] ? record.status : '';
    const pictures = (Array.isArray(record.images) ? record.images : []).map((src, index) => {
      const url = imageUrl(src);
      return url ? `<a href="${esc(url)}" target="_blank" rel="noopener noreferrer"><img src="${esc(url)}" alt="售后图片 ${index + 1}" loading="lazy"></a>` : '';
    }).join('');
    let actions = '';
    if (isPending(record)) {
      actions = seller
        ? '<button type="button" data-after-action="refund">退款</button>'
          + '<button type="button" data-after-action="receive-return" class="secondary">收到退货并退款</button>'
          + `<button type="button" data-after-action="complete" class="secondary">${record.canExchange ? '售后完成（换货）' : '售后完成（无法换货，退款）'}</button>`
        : '<button type="button" data-after-action="cancel" class="secondary">撤销申请</button>';
    }
    const result = resultText(record);
    return `<article class="after-record" data-after-id="${esc(record.id)}">
      <div class="after-head"><h3>${esc(record.title)}</h3><span class="after-status ${status}">${esc(record.statusLabel || statusLabels[record.status] || record.status)}</span></div>
      <div class="after-facts"><span>售后编号 #${esc(record.id)}</span><span>订单号 ${esc(record.orderNumber || record.orderId)}</span>${seller ? `<span>客户 ${esc(record.customerName)}</span>` : ''}<span>申请时间 ${esc(fmtTime(record.createdAt))}</span></div>
      <h4>${esc(record.productName)}</h4><div class="after-facts"><span>数量 ${esc(record.quantity)} 件</span><span class="after-line-amount">明细金额 ${money(record.lineAmountCents)}</span></div>
      <p class="after-description">${esc(record.description || '未填写详细说明')}</p>
      ${pictures ? `<div class="after-images">${pictures}</div>` : ''}
      ${result ? `<p class="after-result">${esc(result)}</p>` : ''}
      ${seller && isPending(record) && !record.canExchange ? '<p class="muted">当前商品不能换货，点击「售后完成」将按退款处理；以提交时的实际库存和商品状态为准。</p>' : ''}
      ${actions ? `<div class="after-ops">${actions}</div>` : ''}
      <p class="after-inline-error" role="alert" hidden></p>
    </article>`;
  }

  async function load() {
    const sequence = ++listRequest;
    const data = await api(listUrl);
    if (sequence !== listRequest) return;
    records = Array.isArray(data.items) ? [...data.items] : [];
    records.sort((a, b) => timeValue(b.createdAt) - timeValue(a.createdAt) || Number(b.id) - Number(a.id));
    $('#after-list').innerHTML = records.length ? records.map(card).join('')
      : '<div class="empty"><h2>暂无售后记录</h2><p>提交的售后申请会显示在这里。</p></div>';
  }

  $('#after-refresh').onclick = async event => {
    event.currentTarget.disabled = true;
    try { await load(); notice('售后记录已刷新。'); }
    catch (error) { notice(error.message, 'error'); }
    finally { $('#after-refresh').disabled = false; }
  };

  $('#after-list').onclick = async event => {
    const button = event.target.closest('[data-after-action]');
    if (!button) return;
    const article = button.closest('[data-after-id]');
    const record = records.find(item => String(item.id) === article.dataset.afterId);
    if (!record || !isPending(record)) return;
    const action = button.dataset.afterAction;
    const valid = seller ? ['refund', 'receive-return', 'complete'] : ['cancel'];
    if (!valid.includes(action)) return;
    const buttons = article.querySelectorAll('button');
    buttons.forEach(node => node.disabled = true);
    const errorBox = article.querySelector('.after-inline-error');
    errorBox.hidden = true;
    try {
      const result = await post(`${listUrl}/${encodeURIComponent(record.id)}/${action}`);
      const message = action === 'cancel' ? '申请已撤销，记录已关闭。' : resultText(result) || '售后记录已更新。';
      try { await load(); notice(message, 'success'); }
      catch (error) { notice(`${message} 列表刷新失败：${error.message}`, 'error'); }
    } catch (error) {
      errorBox.textContent = error.message;
      errorBox.hidden = false;
    } finally { buttons.forEach(node => node.disabled = false); }
  };

  function clearPreviews() {
    previewUrls.forEach(url => URL.revokeObjectURL(url));
    previewUrls = [];
  }

  function imageError(files) {
    if (files.length > 9) return '问题图片最多 9 张。';
    for (const file of files) {
      if (!['image/png', 'image/jpeg'].includes(file.type) || !/\.(png|jpe?g)$/i.test(file.name)) return '请上传 JPG 或 PNG 图片。';
      if (file.size === 0) return '图片文件不能为空。';
      if (file.size > 5 * 1024 * 1024) return '单张图片不能超过 5 MiB。';
    }
    return '';
  }

  async function prepareApplication() {
    const params = new URLSearchParams(location.search);
    const orderId = params.get('orderId'), lineId = params.get('orderItemId');
    if (!orderId && !lineId) return;
    $('#after-apply').hidden = false;
    if (!/^\d+$/.test(orderId || '') || !/^\d+$/.test(lineId || '')) {
      $('#apply-line').textContent = '订单参数无效，请从「我的订单」选择具体商品申请售后。';
      return;
    }
    try {
      const order = await api(`/api/orders/${encodeURIComponent(orderId)}`);
      const line = order.items?.find(item => String(item.id) === lineId);
      if (!line || !['shipped', 'completed'].includes(order.status)) {
        $('#apply-line').textContent = '这条订单明细当前无法申请售后。仅支持已发货或交易完成的订单。';
        return;
      }
      applyTarget = { orderId: String(order.id), orderItemId: String(line.id) };
      $('#apply-line').textContent = `订单 ${order.orderNo || order.id} · ${line.productName} · ${line.quantity} 件 · 明细金额 ${money(line.subtotalCents)}`;
      $('#after-form').hidden = false;
    } catch (error) { $('#apply-line').textContent = error.message; }
  }

  if (!seller) {
    $('#after-images').onchange = () => {
      clearPreviews();
      const files = Array.from($('#after-images').files);
      const error = imageError(files);
      $('[data-after-error="images"]').textContent = error;
      $('#after-preview').innerHTML = error ? '' : files.map((file, index) => {
        const url = URL.createObjectURL(file); previewUrls.push(url);
        return `<img src="${esc(url)}" alt="待上传图片 ${index + 1}">`;
      }).join('');
    };
    $('#after-form').onsubmit = async event => {
      event.preventDefault();
      if (!applyTarget) return;
      const form = event.target;
      form.querySelectorAll('[data-after-error]').forEach(node => node.textContent = '');
      const title = form.elements.title.value.trim(), files = Array.from($('#after-images').files);
      if (!title || [...title].length > 128) { $('[data-after-error="title"]').textContent = '请填写售后标题，最多 128 个字符。'; return; }
      const fileProblem = imageError(files);
      if (fileProblem) { $('[data-after-error="images"]').textContent = fileProblem; return; }
      const data = new FormData();
      data.set('orderId', applyTarget.orderId); data.set('orderItemId', applyTarget.orderItemId);
      data.set('title', title); data.set('description', form.elements.description.value);
      files.forEach(file => data.append('images', file));
      const button = $('#after-submit'); button.disabled = true;
      try {
        await api('/api/after-sales', { method: 'POST', body: data });
        form.reset(); clearPreviews(); $('#after-preview').replaceChildren();
        $('#after-apply').hidden = true;
        try { await load(); notice('售后申请已提交，可在下方查看处理结果。', 'success'); }
        catch (error) { notice(`售后申请已提交，列表刷新失败：${error.message}`, 'error'); }
      } catch (error) {
        for (const [name, message] of Object.entries(error.fieldErrors || {})) {
          const node = Array.from(form.querySelectorAll('[data-after-error]')).find(item => item.dataset.afterError === name);
          if (node) node.textContent = message;
        }
        $('[data-after-error="form"]').textContent = error.message;
      } finally { button.disabled = false; }
    };
    window.addEventListener('pagehide', clearPreviews);
  } else {
    $('#after-logout').onclick = async () => {
      try { await api('/api/auth/logout', { method: 'POST' }); }
      finally { location.href = '/login.html'; }
    };
  }

  document.addEventListener('DOMContentLoaded', async () => {
    try {
      if (seller) await api('/api/auth/session');
      else { await requireCustomer(); await mountUserNav(); }
      await Promise.all([load(), seller ? Promise.resolve() : prepareApplication()]);
    } catch (error) {
      $('#after-list').innerHTML = '<div class="empty">售后记录暂时无法加载，请点击刷新重试。</div>';
      notice(error.message, 'error');
    }
  });
})();
