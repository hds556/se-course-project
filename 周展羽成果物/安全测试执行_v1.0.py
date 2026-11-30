# -*- coding: utf-8 -*-
"""
非功能测试 · 安全测试执行脚本 V1.0（2026-11-29）
被测：projectc4 jar（含 DEF-01 修复），http://127.0.0.1:3001，全新库 shop_nfr.db
用法：python 安全测试执行_v1.0.py
产出：安全测试记录_v1.0.json / .md（同目录）
"""
import json, time, uuid, io, os, sqlite3, struct, zlib, urllib.parse
import urllib.request, urllib.error

BASE = 'http://127.0.0.1:3001'
HERE = os.path.dirname(os.path.abspath(__file__))
DB = os.path.join(os.path.dirname(HERE), '..', '代码与仓库', 'projectc4_测试', 'data', 'shop_nfr.db')
RESULTS = []
ST = {'PASS': 0, 'FAIL': 0}

def req(method, path, cookie=None, body=None, raw=None, content_type=None, timeout=20, redirect=False):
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

    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, *a, **k):
            return None
    opener = urllib.request.build_opener() if redirect else urllib.request.build_opener(NoRedirect)
    try:
        resp = opener.open(r, timeout=timeout)
        status, text, sc = resp.status, resp.read(), resp.headers.get('Set-Cookie')
        loc = resp.headers.get('Location')
    except urllib.error.HTTPError as e:
        status, text, sc = e.code, e.read(), e.headers.get('Set-Cookie')
        loc = e.headers.get('Location')
    except Exception as e:
        status, text, sc, loc = 0, str(e).encode(), None, None
    try:
        js = json.loads(text.decode('utf-8'))
    except Exception:
        js = None
    return status, js, sc, text.decode('utf-8', 'replace'), loc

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
    b = '----sect' + uuid.uuid4().hex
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

def png(color=(255, 0, 0), w=8, h=8):
    def chunk(tag, data):
        c = struct.pack('>I', len(data)) + tag + data
        return c + struct.pack('>I', zlib.crc32(tag + data) & 0xffffffff)
    ihdr = struct.pack('>IIBBBBB', w, h, 8, 2, 0, 0, 0)
    px = bytes(color)
    raw = b''.join(b'\x00' + px * w for _ in range(h))
    return b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', ihdr) + chunk(b'IDAT', zlib.compress(raw)) + chunk(b'IEND', b'')

def register(u, p='password8', phone=None, place=None):
    return req('POST', '/api/customer/register',
               body={'username': u, 'password': p, 'phone': phone or ('138%08d' % (int(uuid.uuid4().hex[:8], 16) % 99999999)),
                     'defaultPlace': place or ''})

def cust_login(u, p):
    s, j, sc, t, _ = req('POST', '/api/customer/login', body={'username': u, 'password': p})
    return s, ck_of(sc)

def cust_cookie(u, p='password8'):
    s, ck = cust_login(u, p)
    assert s == 200 and ck, 'login %s -> %s' % (u, s)
    return ck

rand = uuid.uuid4().hex[:6]
UA, UB = 'secA_' + rand, 'secB_' + rand

# ============ 前置数据 ============
# 卖家登录
s, j, sc, t, _ = req('POST', '/api/auth/login', body={'username': 'admin', 'password': 'admin1234'})
SELLER = ck_of(sc)
assert s == 200 and SELLER, 'seller login fail: %s' % s

# 两个客户
register(UA, place='安全测试默认地点A')
CA = cust_cookie(UA)
register(UB, place='安全测试默认地点B')  # 下单依赖地址簿，B 也需默认地点
CB = cust_cookie(UB)

# 二级类别 + 商品
s, j, _, _, _ = req('POST', '/api/admin/categories', cookie=SELLER, body={'name': 'SEC一级' + rand})
CAT = find_key(j, 'id')
s, j, _, _, _ = req('POST', '/api/admin/categories', cookie=SELLER, body={'name': 'SEC二级' + rand, 'parentId': CAT})
CAT2 = find_key(j, 'id') or CAT

def publish(name, price, stock):
    raw, ct = multipart({'name': name, 'price': price, 'stock': str(stock),
                         'categoryId': str(CAT2), 'description': '安全测试商品'})
    return req('POST', '/api/products', cookie=SELLER, raw=raw, content_type=ct)

s, j, _, _, _ = publish('SEC商品A1', '10.00', 10)
PA = find_key(j, 'id')
s, j, _, _, _ = publish('SEC商品B1', '8.00', 10)
PB = find_key(j, 'id')

def cart_add(cust, pid):
    s, j, _, _, _ = req('POST', '/api/cart', cookie=cust, body={'productId': pid, 'quantity': 1})
    return find_key(j, 'id') if s < 400 else None

def checkout(cust, pid):
    cid = cart_add(cust, pid)
    s, j, _, _, _ = req('POST', '/api/orders', cookie=cust, body={'cartItemIds': [cid]})
    return find_key(j, 'orderId') or find_key(j, 'id')

def pay_ok(cust, oid):
    req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body={'payChannel': 'alipay'})
    req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body={'payChannel': 'alipay', 'success': True})

# A、B 各下一单已支付订单（推进到已支付即可，IDOR 测读写）
OID_A = checkout(CA, PA); pay_ok(CA, OID_A)
OID_B = checkout(CB, PB); pay_ok(CB, OID_B)
# B 加购物车条目、地址
CART_B = cart_add(CB, PA)
req('POST', '/api/addresses', cookie=CB, body={'addressText': 'B客户的私密地址湖南省长沙市'})

# ============ G1 认证与会话 ============
s, j, _, _, _ = req('GET', '/api/admin/products')
check('SEC-01', s == 401, 'no-cookie /api/admin/products -> %s' % s)

s, j, _, _, loc = req('GET', '/admin.html')
check('SEC-02', s == 302 and (loc or '').startswith('/login.html'), 'no-cookie /admin.html -> %s loc=%s' % (s, loc))

codes = [req('GET', p)[0] for p in ('/api/customer/orders', '/api/cart', '/api/addresses')]
check('SEC-03', all(c == 401 for c in codes), 'no-cookie customer apis -> %s' % codes)

FAKE = 'seller_session=%s' % uuid.uuid4()
FAKEC = 'customer_session=%s' % uuid.uuid4()
c1 = req('GET', '/api/admin/products', cookie=FAKE)[0]
c2 = req('GET', '/api/customer/orders', cookie=FAKEC)[0]
check('SEC-04', c1 == 401 and c2 == 401, 'forged seller->%s forged customer->%s' % (c1, c2))

c1 = req('GET', '/api/admin/products', cookie=CA)[0]
c2 = req('POST', '/api/admin/orders/%d/advance' % OID_B, cookie=CA, body={})[0]
check('SEC-05', c1 == 401 and c2 == 401, 'customer cookie on admin apis -> %s,%s' % (c1, c2))

c1 = req('GET', '/api/customer/orders', cookie=SELLER)[0]
c2 = req('GET', '/api/addresses', cookie=SELLER)[0]
check('SEC-06', c1 == 401 and c2 == 401, 'seller cookie on customer apis -> %s,%s' % (c1, c2))

s, j, sc, t, _ = req('POST', '/api/auth/logout', cookie=SELLER, body={})
s2, _, _, _, _ = req('GET', '/api/auth/session', cookie=SELLER)
check('SEC-07', s == 200 and s2 == 401, 'logout=%s then reuse old token -> %s' % (s, s2))
s, j, sc, t, _ = req('POST', '/api/auth/login', body={'username': 'admin', 'password': 'admin1234'})
SELLER = ck_of(sc)  # SEC-07 已注销旧会话，重新登录供后续用例使用

# SEC-08：错误密码与不存在用户名提示一致；连续失败不锁定
_, _, _, t_wrong_pw, _ = req('POST', '/api/customer/login', body={'username': UA, 'password': 'wrong-pass-xx'})
_, _, _, t_no_user, _ = req('POST', '/api/customer/login', body={'username': 'nouser_' + rand, 'password': 'whatever1'})
same_msg = ('用户名或密码错误' in t_wrong_pw) and ('用户名或密码错误' in t_no_user) \
    and ('不存在' not in t_no_user.replace('用户名或密码错误', ''))
ok_login = False
for _ in range(5):
    req('POST', '/api/customer/login', body={'username': UA, 'password': 'bad-password'})
s2, ck = cust_login(UA, 'password8')
ok_login = s2 == 200
check('SEC-08', same_msg and ok_login, 'uniform msg=%s, after 5 fails still login=%s (T-13口径无锁定)' % (same_msg, ok_login))

# ============ G2 口令与存储 ============
def db_rows(table):
    conn = sqlite3.connect(DB)
    try:
        cur = conn.execute('SELECT username, password_hash FROM %s' % table if table == 'customer'
                           else 'SELECT username, password FROM %s' % table)
        return cur.fetchall()
    finally:
        conn.close()

cust_rows = db_rows('customer')
cust_hashes = {u: h for u, h in cust_rows}
sec_hash = cust_hashes.get(UA)
not_plain = sec_hash is not None and 'password8' not in (sec_hash or '')
is_scrypt = sec_hash is not None and ('scrypt' in sec_hash.lower() or len(sec_hash) >= 40)
hash_b = cust_hashes.get(UB)
salted = (not_plain and hash_b and sec_hash != hash_b)  # 相同密码不同哈希
check('SEC-09', not_plain and is_scrypt and salted,
      'hash=%s... scrypt-like=%s same-pw-diff-hash=%s' % ((sec_hash or '')[:20], is_scrypt, salted))

s, j, _, _, _ = register('secweak_' + rand, p='1234567')
check('SEC-10', s == 400, '7-char password register -> %s' % s)

# SEC-11 改密须验原密码（客户侧无改密端点，用卖家侧同口径验证）
s, j, sc, t, _ = req('POST', '/api/auth/login', body={'username': 'admin', 'password': 'admin1234'})
SK = ck_of(sc)
s1, _, _, t1, _ = req('POST', '/api/auth/password', cookie=SK, body={'newPassword': 'admin9999x'})
s2, _, _, _, _ = req('POST', '/api/auth/login', body={'username': 'admin', 'password': 'admin9999x'})
check('SEC-11', s1 >= 400 and s2 == 401, 'no-old-pw change -> %s, login with new pw -> %s (卖家侧验证)' % (s1, s2))

long_name = 'x' * 65
s1, _, _, _, _ = req('POST', '/api/customer/register',
                     body={'username': long_name, 'password': 'password8', 'phone': '13800000000'})
long_place = '地' * 201
s2, _, _, _, _ = req('POST', '/api/customer/register',
                     body={'username': 'seclen2_' + rand, 'password': 'password8', 'phone': '13800000000',
                           'defaultPlace': long_place})
check('SEC-12', s1 == 400 and s2 == 400, 'username65 -> %s, place201 -> %s' % (s1, s2))

# ============ G3 越权（IDOR）============
s, j, _, t, _ = req('GET', '/api/orders/%d' % OID_B, cookie=CA)
check('SEC-13', s == 404, 'A reads B order -> %s (body=%s)' % (s, t[:80]))

c1 = req('POST', '/api/orders/%d/cancel' % OID_B, cookie=CA, body={})[0]
c2 = req('POST', '/api/orders/%d/pay' % OID_B, cookie=CA, body={'payChannel': 'alipay'})[0]
c3 = req('POST', '/api/orders/%d/confirm' % OID_B, cookie=CA, body={})[0]
check('SEC-14', all(c == 404 for c in (c1, c2, c3)), 'A cancel/pay/confirm B order -> %s' % [c1, c2, c3])

# SEC-15 售后越权：B 的订单推进到可售后（发货完成+确认收货），B 申请售后，A 撤销
def adv(oid, body=None):
    return req('POST', '/api/admin/orders/%d/advance' % oid, cookie=SELLER, body=body or {})[0]
adv(OID_B); adv(OID_B)
adv(OID_B, {'to': 'shipped', 'trackingNo': 'SF' + uuid.uuid4().hex[:8].upper(), 'shipCompany': 'sf'})
req('POST', '/api/orders/%d/confirm' % OID_B, cookie=CB, body={})
_, j, _, _, _ = req('GET', '/api/orders/%d' % OID_B, cookie=CB)
items = find_key(j, 'items') or []
item_b = items[0].get('id') if items else None
raw, ct = multipart({'orderId': str(OID_B), 'orderItemId': str(item_b), 'title': '越权测试售后',
                     'description': 'photo mismatch'})
files = [('images', 'p.png', 'image/png', png((10, 120, 220)))]
s, j, _, t_as, _ = req('POST', '/api/after-sales', cookie=CB, raw=raw, content_type=ct)
AS_B = find_key(j, 'id')
c1 = req('POST', '/api/after-sales/%d/cancel' % AS_B, cookie=CA, body={})[0]
c2 = req('GET', '/api/after-sales/%d/images/0' % AS_B, cookie=CA)[0]
c3 = req('GET', '/api/after-sales/%d/images/0' % AS_B, cookie=SELLER)[0]  # 卖家侧可看，属正常业务
check('SEC-15', AS_B and c1 == 404 and c2 == 404, 'AS=%s A cancel->%s A image->%s (seller image->%s 正常)' % (AS_B, c1, c2, c3))

# SEC-16 地址越权
_, j, _, _, _ = req('GET', '/api/addresses', cookie=CB)
B_addr = (find_key(j, 'items') or [{}])[0].get('id')
c1 = req('PATCH', '/api/addresses/%d' % B_addr, cookie=CA, body={'addressText': '被A篡改'})[0]
c2 = req('DELETE', '/api/addresses/%d' % B_addr, cookie=CA)[0]
c3 = req('POST', '/api/addresses/%d/default' % B_addr, cookie=CA)[0]
check('SEC-16', B_addr and all(c == 404 for c in (c1, c2, c3)), 'B addr=%s A edit/del/default -> %s' % (B_addr, [c1, c2, c3]))

# SEC-17 购物车越权
c1 = req('DELETE', '/api/cart/%d' % CART_B, cookie=CA)[0]
c2 = req('PATCH', '/api/cart/%d' % CART_B, cookie=CA, body={'quantity': 99})[0]
check('SEC-17', CART_B and c1 == 404 and c2 == 404, 'B cart=%s A del/patch -> %s' % (CART_B, [c1, c2]))

# ============ G4 注入 / XSS / 文件与路径 ============
payloads = ["' OR '1'='1' --", "admin'--", "' UNION SELECT 1,1,1 --", '" OR "1"="1', "'; DROP TABLE customer; --"]
any_session = False
any_5xx = False
for p in payloads:
    s, j, sc, t, _ = req('POST', '/api/customer/login', body={'username': p, 'password': 'x12345678'})
    if s >= 500:
        any_5xx = True
    if s == 200 and sc:
        any_session = True
s2, j2, sc2, _, _ = req('POST', '/api/auth/login', body={'username': "' OR '1'='1' --", 'password': "' OR '1'='1"})
if s2 >= 500:
    any_5xx = True
if s2 == 200 and sc2:
    any_session = True
check('SEC-18', (not any_session) and (not any_5xx), 'injection logins: session=%s 5xx=%s' % (any_session, any_5xx))

q = urllib.parse.quote("' OR '1'='1' --")
s1 = req('GET', '/api/products?query=' + q)[0]
s2 = req('GET', '/api/products?query=' + urllib.parse.quote("'; DROP TABLE product; --"))[0]
s3 = req('GET', '/api/products?categoryId=' + q)[0]
# 非数字 categoryId 返回 400 属输入校验（正确行为）；注入查询应正常 200 空结果；均不允许 5xx
check('SEC-19', (s1, s2) == (200, 200) and s3 in (200, 400), 'query injection -> %s,%s; non-numeric categoryId -> %s (校验拦截)' % (s1, s2, s3))

XSS1 = '<img src=x onerror=alert(1)>'
XSS2 = '<script>alert(1)</script>'
s, j, _, _, _ = publish('SECX' + XSS1, '1.00', 5)
PX1 = find_key(j, 'id')
s, j, _, _, _ = publish('SECX' + XSS2, '1.00', 5)
PX2 = find_key(j, 'id')
_, j, _, t, _ = req('GET', '/api/products/%d' % PX1)
api_raw = XSS1 in t  # API 原样返回属预期（JSON 层无 HTML 上下文）
check('SEC-20-api', api_raw, 'API echoes payload as JSON (expected; render layer checked by E2E)')
print('XSS-E2E-PIDS %d %d' % (PX1, PX2))

# SEC-21 路径穿越
p1 = req('GET', '/uploads/../data/shop_nfr.db')[0]
p2 = req('GET', '/uploads/%2e%2e%2fdata%2fshop_nfr.db')[0]
p3 = req('GET', '/uploads/..%2fshop_nfr.db')[0]
p4 = req('GET', '/uploads/....//data/shop_nfr.db')[0]
p5 = req('GET', '/uploads/shop_nfr.db')[0]
# 400（Spring/Tomcat 直接拒绝）与 404 均视为拒绝，一律不允许 200 泄露内容
check('SEC-21', all(c in (400, 404) for c in (p1, p2, p3, p4, p5)), 'traversal variants -> %s (均未泄露文件)' % [p1, p2, p3, p4, p5])

# SEC-22 上传校验
raw, ct = multipart({'name': 'SEC伪图片商品', 'price': '1.00', 'stock': '1', 'categoryId': str(CAT2),
                     'description': 'x'}, [('images', 'fake.png', 'image/png', b'not-a-real-image')])
s1, _, _, _, _ = req('POST', '/api/products', cookie=SELLER, raw=raw, content_type=ct)
big = png() + b'\x00' * (6 * 1024 * 1024)
raw, ct = multipart({'name': 'SEC超大图商品', 'price': '1.00', 'stock': '1', 'categoryId': str(CAT2),
                     'description': 'x'}, [('images', 'big.png', 'image/png', big)])
s2, _, _, _, _ = req('POST', '/api/products', cookie=SELLER, raw=raw, content_type=ct)
check('SEC-22', s1 >= 400 and s2 >= 400, 'fake image -> %s, 6MB image -> %s' % (s1, s2))

# ============ 汇总 ============
with open(os.path.join(HERE, '安全测试记录_v1.0.json'), 'w', encoding='utf-8') as f:
    json.dump({'total': ST['PASS'] + ST['FAIL'], 'pass': ST['PASS'], 'fail': ST['FAIL'],
               'results': RESULTS, 'xss_product_ids': [PX1, PX2]}, f, ensure_ascii=False, indent=2)

lines = ['# 安全测试记录（SEC）V1.0', '',
         '- 执行时间：2026-11-29　实例：http://127.0.0.1:3001（全新库 shop_nfr.db）',
         '- 汇总：**%d/%d PASS**（PASS %d / FAIL %d）' % (ST['PASS'], ST['PASS'] + ST['FAIL'], ST['PASS'], ST['FAIL']),
         '', '| 编号 | 结果 | 明细 |', '|---|---|---|']
for r in RESULTS:
    lines.append('| %s | %s | %s |' % (r['id'], r['result'], r['detail'].replace('|', '\\|').replace('\n', ' ')))
with open(os.path.join(HERE, '安全测试记录_v1.0.md'), 'w', encoding='utf-8') as f:
    f.write('\n'.join(lines) + '\n')
print('\nDONE  PASS=%d FAIL=%d' % (ST['PASS'], ST['FAIL']))
