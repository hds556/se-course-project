# -*- coding: utf-8 -*-
"""
非功能测试 · 压力/并发测试执行脚本 V1.0（2026-11-29）
被测：projectc4 jar（含 DEF-01 修复），http://127.0.0.1:3001
用法：python 压力测试执行_v1.0.py
产出：压力测试记录_v1.0.json / .md（同目录）
"""
import json, time, uuid, io, os, struct, zlib, threading, statistics
import urllib.request, urllib.error

BASE = 'http://127.0.0.1:3001'
HERE = os.path.dirname(os.path.abspath(__file__))
RESULTS = []
ST = {'PASS': 0, 'FAIL': 0}
DETAIL = {}

def req(method, path, cookie=None, body=None, raw=None, content_type=None, timeout=30):
    hdrs = {}
    data = None
    if body is not None:
        data = json.dumps(body).encode('utf-8')
        hdrs['Content-Type'] = 'application/json'
    if raw is not None:
        data = raw
        hdrs['Content-Type'] = content_type
    if cookie:
        hdrs['Cookie'] = cookie
    r = urllib.request.Request(BASE + path, data=data, headers=hdrs, method=method)
    t0 = time.perf_counter()
    try:
        resp = urllib.request.urlopen(r, timeout=timeout)
        status, text, sc = resp.status, resp.read(), resp.headers.get('Set-Cookie')
    except urllib.error.HTTPError as e:
        status, text, sc = e.code, e.read(), e.headers.get('Set-Cookie')
    except Exception as e:
        status, text, sc = 0, str(e).encode(), None
    ms = (time.perf_counter() - t0) * 1000
    try:
        js = json.loads(text.decode('utf-8'))
    except Exception:
        js = None
    return status, js, sc, text.decode('utf-8', 'replace'), ms

def ck_of(sc):
    return sc.split(';')[0] if sc else None

def find_key(obj, key):
    if isinstance(obj, dict):
        if key in obj:
            return obj[key]
        for v in obj.values():
            r = find_key(v, key)
            if r is not None:
                return r
    elif isinstance(obj, list):
        for v in obj:
            r = find_key(v, key)
            if r is not None:
                return r
    return None

def ids_in(j):
    out = []
    def walk(o):
        if isinstance(o, dict):
            if 'id' in o:
                out.append(o['id'])
            for v in o.values():
                walk(v)
        elif isinstance(o, list):
            for v in o:
                walk(v)
    walk(j)
    return out

def check(cid, cond, detail=''):
    ok = bool(cond)
    ST['PASS' if ok else 'FAIL'] += 1
    RESULTS.append({'id': cid, 'result': 'PASS' if ok else 'FAIL', 'detail': str(detail)[:500]})
    print(('PASS ' if ok else 'FAIL ') + cid + '  ' + str(detail)[:200])
    return ok

def multipart(fields, files=None):
    b = '----perf' + uuid.uuid4().hex
    buf = io.BytesIO()
    for k, v in fields.items():
        buf.write(('--%s\r\nContent-Disposition: form-data; name="%s"\r\n\r\n%s\r\n' % (b, k, v)).encode('utf-8'))
    for (k, fname, ctype, content) in (files or []):
        buf.write(('--%s\r\nContent-Disposition: form-data; name="%s"; filename="%s"\r\nContent-Type: %s\r\n\r\n'
                   % (b, k, fname, ctype)).encode('utf-8'))
        buf.write(content)
        buf.write(b'\r\n')
    buf.write(('--%s--\r\n' % b).encode())
    return buf.getvalue(), 'multipart/form-data; boundary=' + b

def png(color=(90, 90, 90), w=6, h=6):
    def chunk(tag, data):
        c = struct.pack('>I', len(data)) + tag + data
        return c + struct.pack('>I', zlib.crc32(tag + data) & 0xffffffff)
    ihdr = struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0)
    px = bytes(color)
    raw = b''.join(b'\x00' + px * w for _ in range(h))
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', ihdr) + chunk(b'IDAT', zlib.compress(raw)) + chunk(b'IEND', b'')

def percentile(vals, p):
    if not vals:
        return 0
    vals = sorted(vals)
    k = max(0, min(len(vals) - 1, int(round((p / 100.0) * (len(vals) - 1)))))
    return vals[k]

print('========== 前置：准备卖家 / 类别 / 种子数据 ==========')
_, _, sc, _, _ = req('POST', '/api/auth/login', body={'username': 'admin', 'password': 'admin1234'})
SELLER = ck_of(sc)
assert SELLER, 'seller login fail'

_, j, _, _, _ = req('POST', '/api/admin/categories', cookie=SELLER, body={'name': 'PERF一级' + uuid.uuid4().hex[:6]})
CAT = find_key(j, 'id')
_, j, _, _, _ = req('POST', '/api/admin/categories', cookie=SELLER, body={'name': 'PERF二级' + uuid.uuid4().hex[:6], 'parentId': CAT})
CAT2 = find_key(j, 'id') or CAT

t0 = time.perf_counter()
seed_ids = []
img = png()
for i in range(300):
    raw, ct = multipart({'name': '压测商品%03d号' % i, 'price': '%d.50' % (i % 90 + 1), 'stock': '100',
                         'categoryId': str(CAT2), 'description': '压测种子数据商品 %d' % i},
                        [('images', 'p.png', 'image/png', img)])
    _, j, _, _, _ = req('POST', '/api/products', cookie=SELLER, raw=raw, content_type=ct)
    pid = find_key(j, 'id')
    if pid:
        seed_ids.append(pid)
seed_ms = (time.perf_counter() - t0) * 1000
print('种子商品 300 个发布完成，耗时 %.1fs' % (seed_ms / 1000))

N_CUST = 50
cust_cookies = []
for i in range(N_CUST):
    u = 'perf_%s_%02d' % (uuid.uuid4().hex[:5], i)
    req('POST', '/api/customer/register', body={'username': u, 'password': 'password8',
        'phone': '139%08d' % i, 'defaultPlace': '压测地点%02d' % i})
    _, _, sc, _, _ = req('POST', '/api/customer/login', body={'username': u, 'password': 'password8'})
    cust_cookies.append(ck_of(sc))

def checkout_pay(cust, pid):
    """加购→下单→支付完成，返回 (oid, ok)。"""
    _, j, _, _, _ = req('POST', '/api/cart', cookie=cust, body={'productId': pid, 'quantity': 1})
    cid = find_key(j, 'id')
    if not cid:
        return None, False
    s, j, _, _, _ = req('POST', '/api/orders', cookie=cust, body={'cartItemIds': [cid]})
    oid = find_key(j, 'orderId') or find_key(j, 'id')
    if not oid or s >= 400:
        return None, False
    req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body={'payChannel': 'alipay'})
    s2, _, _, _, _ = req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body={'payChannel': 'alipay', 'success': True})
    return oid, s2 < 400

t0 = time.perf_counter()
seed_orders = 0
for c in cust_cookies:
    for pid in seed_ids[(cust_cookies.index(c) * 3) % 280: (cust_cookies.index(c) * 3) % 280 + 3]:
        _, ok = checkout_pay(c, pid)
        if ok:
            seed_orders += 1
print('种子订单 %d 笔完成，耗时 %.1fs' % (seed_orders, (time.perf_counter() - t0)))

def publish_one(name, stock):
    raw, ct = multipart({'name': name, 'price': '5.00', 'stock': str(stock),
                         'categoryId': str(CAT2), 'description': '并发验证商品'})
    _, j, _, _, _ = req('POST', '/api/products', cookie=SELLER, raw=raw, content_type=ct)
    return find_key(j, 'id')

def admin_stock(pid):
    _, j, _, _, _ = req('GET', '/api/admin/products/%d' % pid, cookie=SELLER)
    return find_key(j, 'stock')

def try_purchase(cust, pid):
    """并发单次购买尝试：加购→下单→支付。返回 dict(ok, stage, status)。"""
    s, j, _, _, _ = req('POST', '/api/cart', cookie=cust, body={'productId': pid, 'quantity': 1})
    cid = find_key(j, 'id')
    if s >= 400 or not cid:
        return {'ok': False, 'stage': 'cart', 'code': s}
    s, j, _, _, _ = req('POST', '/api/orders', cookie=cust, body={'cartItemIds': [cid]})
    oid = find_key(j, 'orderId') or find_key(j, 'id')
    if s >= 400 or not oid:
        return {'ok': False, 'stage': 'order', 'code': s}
    s1, _, _, _, _ = req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body={'payChannel': 'alipay'})
    if s1 >= 400:
        return {'ok': False, 'stage': 'pay', 'code': s1, 'oid': oid}
    s2, _, _, _, _ = req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body={'payChannel': 'alipay', 'success': True})
    return {'ok': s2 < 400, 'stage': 'pay', 'code': s2, 'oid': oid}

# ================= PERF-01 极限超卖（库存=1，20 并发） =================
print('\n========== PERF-01 极限超卖 ==========')
P1 = publish_one('并发验证库存一商品', 1)
buyers1 = cust_cookies[:20]
res1 = [None] * 20
def worker1(i):
    res1[i] = try_purchase(buyers1[i], P1)
threads = [threading.Thread(target=worker1, args=(i,)) for i in range(20)]
t0 = time.perf_counter()
for t in threads: t.start()
for t in threads: t.join()
dur1 = time.perf_counter() - t0
ok1 = [r for r in res1 if r['ok']]
stock1 = admin_stock(P1)
check('PERF-01', len(ok1) == 1 and stock1 == 0,
      '20并发库存1：成功购买=%d 库存=%d 失败分布=%s 耗时=%.1fs'
      % (len(ok1), stock1, [r['stage'] + ':' + str(r['code']) for r in res1 if not r['ok']][:6], dur1))
DETAIL['PERF-01'] = {'concurrent': 20, 'stock': 1, 'purchased': len(ok1), 'finalStock': stock1, 'durationSec': round(dur1, 2)}

# ================= PERF-02 限量并发（库存=3，10 并发） =================
print('\n========== PERF-02 限量并发 ==========')
P2 = publish_one('并发验证库存三商品', 3)
res2 = [None] * 10
buyers2 = cust_cookies[20:30]
def worker2(i):
    res2[i] = try_purchase(buyers2[i], P2)
threads = [threading.Thread(target=worker2, args=(i,)) for i in range(10)]
t0 = time.perf_counter()
for t in threads: t.start()
for t in threads: t.join()
dur2 = time.perf_counter() - t0
ok2 = [r for r in res2 if r['ok']]
stock2 = admin_stock(P2)
check('PERF-02', len(ok2) == 3 and stock2 == 0,
      '10并发库存3：成功购买=%d 库存=%d 失败分布=%s 耗时=%.1fs'
      % (len(ok2), stock2, [r['stage'] + ':' + str(r['code']) for r in res2 if not r['ok']][:6], dur2))
DETAIL['PERF-02'] = {'concurrent': 10, 'stock': 3, 'purchased': len(ok2), 'finalStock': stock2, 'durationSec': round(dur2, 2)}

# ================= PERF-03 支付幂等并发 =================
print('\n========== PERF-03 支付幂等并发 ==========')
P3 = publish_one('并发验证幂等商品', 50)
_, okp = checkout_pay(cust_cookies[0], P3)
# 重新造一笔待支付订单做并发支付
_, j, _, _, _ = req('POST', '/api/cart', cookie=cust_cookies[1], body={'productId': P3, 'quantity': 1})
cid3 = find_key(j, 'id')
_, j, _, _, _ = req('POST', '/api/orders', cookie=cust_cookies[1], body={'cartItemIds': [cid3]})
OID3 = find_key(j, 'orderId') or find_key(j, 'id')
req('POST', '/api/orders/%d/pay' % OID3, cookie=cust_cookies[1], body={'payChannel': 'alipay'})  # 发起支付→待支付
pay_res = [None, None]
def payer(i, success):
    pay_res[i] = req('POST', '/api/orders/%d/pay' % OID3, cookie=cust_cookies[1],
                     body={'payChannel': 'alipay', 'success': success})
t1 = threading.Thread(target=payer, args=(0, True))
t2 = threading.Thread(target=payer, args=(1, True))
t1.start(); t2.start(); t1.join(); t2.join()
codes3 = [pay_res[0][0], pay_res[1][0]]
_, j, _, _, _ = req('GET', '/api/orders/%d' % OID3, cookie=cust_cookies[1])
ost = find_key(j, 'status') or find_key(j, 'statusLabel')
no5xx = all(c < 500 and c > 0 for c in codes3)
paid_state = ost in ('paid', 'confirmed', 'stocked', 'shipped', 'completed') or '已支付' in str(ost) or '商家' in str(ost)
check('PERF-03', no5xx and paid_state and not any(c == 0 for c in codes3),
      '双路并发支付完成：codes=%s 终态=%s' % (codes3, ost))
DETAIL['PERF-03'] = {'codes': codes3, 'finalStatus': str(ost)}

# ================= PERF-04 读写混合 =================
print('\n========== PERF-04 读写混合 ==========')
P4 = publish_one('并发验证混合商品', 500)
stop_flag = {'stop': False}
write_stats = {'attempt': 0, 'ok': 0, 'bizFail': 0, 'sysErr': 0}
read_stats = {'req': 0, 'ok': 0, 'err5xx': 0}
def writer(cust):
    while not stop_flag['stop']:
        r = try_purchase(cust, P4)
        write_stats['attempt'] += 1
        if r['ok']:
            write_stats['ok'] += 1
        elif r['code'] >= 500 or r['code'] == 0:
            write_stats['sysErr'] += 1
        else:
            write_stats['bizFail'] += 1
def reader():
    while not stop_flag['stop']:
        s, _, _, _, _ = req('GET', '/api/products?page=1&size=20')
        read_stats['req'] += 1
        if s == 200:
            read_stats['ok'] += 1
        elif s >= 500 or s == 0:
            read_stats['err5xx'] += 1
ths = [threading.Thread(target=writer, args=(c,)) for c in cust_cookies[30:35]]
ths += [threading.Thread(target=reader) for _ in range(20)]
t0 = time.perf_counter()
for t in ths: t.start()
time.sleep(8)
stop_flag['stop'] = True
for t in ths: t.join()
dur4 = time.perf_counter() - t0
stock4 = admin_stock(P4)
purchased4 = 500 - (stock4 or 0)
check('PERF-04', read_stats['err5xx'] == 0 and write_stats['sysErr'] == 0,
      '8秒混合：读=%d次 5xx=%d；写=%d次 成功=%d 业务拒绝=%d 系统错误=%d 库存扣减=%d'
      % (read_stats['req'], read_stats['err5xx'], write_stats['attempt'], write_stats['ok'],
         write_stats['bizFail'], write_stats['sysErr'], purchased4))
DETAIL['PERF-04'] = {'reads': read_stats, 'writes': write_stats, 'stockDeducted': purchased4, 'durationSec': round(dur4, 2)}

# ================= PERF-05~07 单线程延迟基准 =================
print('\n========== PERF-05~07 延迟基准（种子数据上） ==========')
def bench(name, path, n=50):
    lat = []
    codes = []
    for _ in range(n):
        s, _, _, _, ms = req('GET', path)
        lat.append(ms)
        codes.append(s)
    p50, p95 = percentile(lat, 50), percentile(lat, 95)
    DETAIL[name] = {'n': n, 'p50ms': round(p50, 1), 'p95ms': round(p95, 1), 'all200': all(c == 200 for c in codes)}
    return name, p50, p95, all(c == 200 for c in codes)

n1, p50a, p95a, ok_a = bench('PERF-05', '/api/products?page=1&size=20')
check(n1, p95a < 500 and ok_a, '列表分页 P50=%.1fms P95=%.1fms 全200=%s' % (p50a, p95a, ok_a))
n2, p50b, p95b, ok_b = bench('PERF-06', '/api/products?query=%s&page=1&size=20' % urllib.parse.quote('压测'))
check(n2, p95b < 500 and ok_b, '关键词搜索 P50=%.1fms P95=%.1fms 全200=%s' % (p50b, p95b, ok_b))
import urllib.parse  # noqa: E402  (上面 bench 已用到，import 提前至此亦可)
mid = seed_ids[len(seed_ids) // 2]
n3, p50c, p95c, ok_c = bench('PERF-07', '/api/products/%d' % mid)
check(n3, p95c < 500 and ok_c, '商品详情 P50=%.1fms P95=%.1fms 全200=%s' % (p50c, p95c, ok_c))

# ================= PERF-08 并发浏览压测 =================
print('\n========== PERF-08 并发浏览压测 ==========')
lat8 = []
stat8 = {'ok': 0, 'err': 0}
lock = threading.Lock()
def load_worker():
    local = []
    for _ in range(20):
        s, _, _, _, ms = req('GET', '/api/products?page=1&size=20')
        local.append((s, ms))
    with lock:
        for s, ms in local:
            lat8.append(ms)
            if s == 200:
                stat8['ok'] += 1
            else:
                stat8['err'] += 1
ths = [threading.Thread(target=load_worker) for _ in range(20)]
t0 = time.perf_counter()
for t in ths: t.start()
for t in ths: t.join()
dur8 = time.perf_counter() - t0
total8 = stat8['ok'] + stat8['err']
rps8 = total8 / dur8
p958 = percentile(lat8, 95)
check('PERF-08', stat8['err'] == 0,
      '20并发×20请求=%d次 成功=%d 吞吐=%.0f req/s 并发P50=%.1fms P95=%.1fms'
      % (total8, stat8['ok'], rps8, percentile(lat8, 50), p958))
DETAIL['PERF-08'] = {'requests': total8, 'ok': stat8['ok'], 'rps': round(rps8, 1),
                     'p50ms': round(percentile(lat8, 50), 1), 'p95ms': round(p958, 1), 'durationSec': round(dur8, 2)}

# ================= 汇总 =================
with open(os.path.join(HERE, '压力测试记录_v1.0.json'), 'w', encoding='utf-8') as f:
    json.dump({'total': ST['PASS'] + ST['FAIL'], 'pass': ST['PASS'], 'fail': ST['FAIL'],
               'results': RESULTS, 'detail': DETAIL,
               'seed': {'products': len(seed_ids), 'customers': N_CUST, 'orders': seed_orders}}, f, ensure_ascii=False, indent=2)

lines = ['# 压力/并发测试记录（PERF）V1.0', '',
         '- 执行时间：2026-11-29　实例：http://127.0.0.1:3001（独立库 shop_nfr.db）',
         '- 种子数据：商品 %d / 客户 %d / 订单 %d' % (len(seed_ids), N_CUST, seed_orders),
         '- 汇总：**%d/%d PASS**（PASS %d / FAIL %d）' % (ST['PASS'], ST['PASS'] + ST['FAIL'], ST['PASS'], ST['FAIL']),
         '', '| 编号 | 结果 | 明细 |', '|---|---|---|']
for r in RESULTS:
    lines.append('| %s | %s | %s |' % (r['id'], r['result'], r['detail'].replace('|', '\\|').replace('\n', ' ')))
with open(os.path.join(HERE, '压力测试记录_v1.0.md'), 'w', encoding='utf-8') as f:
    f.write('\n'.join(lines) + '\n')
print('\nDONE  PASS=%d FAIL=%d' % (ST['PASS'], ST['FAIL']))
