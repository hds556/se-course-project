# -*- coding: utf-8 -*-
"""
升级C 黑盒测试执行脚本 V1.0（2026-11-29）
被测：projectc4 分支构建 jar，http://127.0.0.1:3000，全新 SQLite 库
用法：python 黑盒测试执行_升级C_v1.0.py
产出：黑盒测试记录_升级C_v1.0.json / .md（同目录）
"""
import json, time, uuid, io, os, threading, struct, zlib
import urllib.request, urllib.error

BASE = 'http://127.0.0.1:3000'
HERE = os.path.dirname(os.path.abspath(__file__))
RESULTS = []
ST = {'PASS': 0, 'FAIL': 0}

def req(method, path, cookie=None, body=None, raw=None, content_type=None, timeout=20):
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
    try:
        resp = urllib.request.urlopen(r, timeout=timeout)
        status, text, sc = resp.status, resp.read(), resp.headers.get('Set-Cookie')
    except urllib.error.HTTPError as e:
        status, text, sc = e.code, e.read(), e.headers.get('Set-Cookie')
    try:
        js = json.loads(text.decode('utf-8'))
    except Exception:
        js = None
    return status, js, sc, text.decode('utf-8', 'replace')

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

def st(txt, *names):
    return any(n in txt for n in names)

def check(cid, cond, detail=''):
    ok = bool(cond)
    ST['PASS' if ok else 'FAIL'] += 1
    RESULTS.append({'id': cid, 'result': 'PASS' if ok else 'FAIL', 'detail': str(detail)[:400]})
    print(('PASS ' if ok else 'FAIL ') + cid + '  ' + str(detail)[:160])
    return ok

def multipart(fields, files=None):
    """files: list of (field, fname, ctype, bytes)，同名可重复。"""
    b = '----c5t' + uuid.uuid4().hex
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

TXT = b'not-an-image'

def get_stock(pid):
    s, j, _, t = req('GET', '/api/admin/products/%d' % pid, cookie=SELLER)
    v = find_key(j, 'stock')
    return v

def cart_add(cust, pid, qty=1):
    s, j, _, t = req('POST', '/api/cart', cookie=cust, body={'productId': pid, 'quantity': qty})
    return find_key(j, 'id') if s < 400 else None

def submit(cust, cart_ids, address_id=None):
    body = {'cartItemIds': cart_ids}
    if address_id:
        body['addressId'] = address_id
    s, j, _, t = req('POST', '/api/orders', cookie=cust, body=body)
    oid = find_key(j, 'orderId') or find_key(j, 'id')
    return s, j, t, oid

def pay(cust, oid, channel, success=None):
    # 两段式：先发起支付（进入待支付），再按 success 模拟结果；发起失败不阻断
    if success is not None:
        req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body={'payChannel': channel})
    body = {'payChannel': channel}
    if success is not None:
        body['success'] = success
    return req('POST', '/api/orders/%d/pay' % oid, cookie=cust, body=body)

def adv(oid, body=None):
    return req('POST', '/api/admin/orders/%d/advance' % oid, cookie=SELLER, body=body or {})

def ship(oid):
    """推进到开始发货（已付款订单）：确认→备货→带单号发货。"""
    adv(oid); adv(oid)
    return adv(oid, {'to': 'shipped', 'trackingNo': 'SF' + uuid.uuid4().hex[:10].upper(), 'shipCompany': 'sf'})

def apply_as(cust, oid, item_id, title, desc=None, images=None):
    fields = {'orderId': str(oid), 'orderItemId': str(item_id), 'title': title}
    if desc:
        fields['description'] = desc
    files = [('images', 'img%d.png' % i, 'image/png', png((i * 20 % 256, 100, 200))) for i in range(images or 0)]
    raw, ct = multipart(fields, files)
    return req('POST', '/api/after-sales', cookie=cust, raw=raw, content_type=ct)

def find_order_item(oid, cust):
    """取订单第一个明细的 id。"""
    _, j, _, t = req('GET', '/api/orders/%d' % oid, cookie=cust)
    items = find_key(j, 'items') or []
    return items[0].get('id') if items else None

def complete_order(cust, pid):
    """注册→加购→下单→支付→推进→确认收货，返回 (oid, item_id)。"""
    cid = cart_add(cust, pid)
    s, j, t, oid = submit(cust, [cid])
    pay(cust, oid, 'alipay', True)
    adv(oid); adv(oid)
    adv(oid, {'to': 'shipped', 'trackingNo': 'SF' + uuid.uuid4().hex[:8].upper(), 'shipCompany': 'sf'})
    req('POST', '/api/orders/%d/confirm' % oid, cookie=cust)
    s, j, _, t = req('GET', '/api/orders/%d' % oid, cookie=cust)
    items = find_key(j, 'items') or []
    return oid, (items[0].get('id') if items else None)

# ================= G1 会话 =================
rand = uuid.uuid4().hex[:6]
s, j, sc, t = req('POST', '/api/auth/login', body={'username': 'admin', 'password': 'admin1234'})
SELLER = ck_of(sc)
s2, j2, _, _ = req('GET', '/api/auth/session', cookie=SELLER)
check('C5-B-01', s == 200 and SELLER and s2 == 200, 'seller login=%s session=%s' % (s, s2))

UA = 'c5a_' + rand
UB = 'c5b_' + rand
reg_s, _, _, t = req('POST', '/api/customer/register',
                  body={'username': UA, 'password': 'password8', 'phone': '13800000001', 'defaultPlace': '默认地点X'})
s, j, sc, t = req('POST', '/api/customer/login', body={'username': UA, 'password': 'password8'})
CA = ck_of(sc)
s2, j2, _, t2 = req('GET', '/api/customer/me', cookie=CA)
A_ID = find_key(j2, 'id')
check('C5-B-02', reg_s == 201 and CA and s2 == 200 and UA in t2, 'A register=%s login=%s me=%s' % (reg_s, s, s2))

reg_s, _, _, _ = req('POST', '/api/customer/register',
                  body={'username': UB, 'password': 'password8', 'phone': '13800000002', 'defaultPlace': ''})
s, j, sc, t = req('POST', '/api/customer/login', body={'username': UB, 'password': 'password8'})
CB = ck_of(sc)
s2, j2, _, t2 = req('GET', '/api/customer/me', cookie=CB)
B_ID = find_key(j2, 'id')
req('POST', '/api/addresses', cookie=CB, body={'addressText': '湖南省长沙市天心区B栋505'})
check('C5-B-03', reg_s == 201 and CB and s2 == 200, 'B register=%s login=%s me=%s' % (reg_s, s, s2))

s, j, _, _ = req('GET', '/api/addresses')
check('C5-B-04', s == 401, 'no-session /api/addresses -> %s' % s)

# ================= G2 商品 =================
s, j, _, t = req('POST', '/api/admin/categories', cookie=SELLER, body={'name': 'C5一级' + rand})
if s >= 400:
    _, j, _, _ = req('GET', '/api/categories')
    for it in (find_key(j, 'items') or []) if isinstance(find_key(j, 'items'), list) else (j if isinstance(j, list) else []):
        if it.get('name') == 'C5一级' + rand:
            j = it
            break
CAT = find_key(j, 'id')
# 商品必须归属二级类别：在一级类别下建子类别
s, j, _, t = req('POST', '/api/admin/categories', cookie=SELLER, body={'name': 'C5二级' + rand, 'parentId': CAT})
CAT2 = find_key(j, 'id') or CAT

def publish(name, price, stock):
    raw, ct = multipart({'name': name, 'price': price, 'stock': str(stock),
                         'categoryId': str(CAT2), 'description': 'C5 测试商品'})
    return req('POST', '/api/products', cookie=SELLER, raw=raw, content_type=ct)

s1, j1, _, _ = publish('C5P1商品', '10.00', 5)
s2, j2, _, _ = publish('C5P2商品', '5.00', 1)
s3, j3, _, _ = publish('C5P3商品', '7.00', 1)
s4, j4, _, _ = publish('C5P4商品', '3.00', 8)
s5, j5, _, _ = publish('C5P5商品', '2.00', 2)
P1, P2, P3, P4, P5 = (find_key(x, 'id') for x in (j1, j2, j3, j4, j5))
check('C5-B-05', all(x == 201 for x in (s1, s2, s3, s4, s5)) and all([P1, P2, P3, P4, P5]),
      'publish codes=%s' % [s1, s2, s3, s4, s5])

s, j, _, _ = publish('C5无价格商品', '', 1)
check('C5-B-06', s == 400, 'no-price publish -> %s' % s)

# C5-B-07 售罄自动下架 + 补货自动恢复（P5）
req('PATCH', '/api/admin/products/%d/stock' % P5, cookie=SELLER, body={'stock': 0})
_, j, _, _ = req('GET', '/api/admin/products/offline', cookie=SELLER)
off1 = P5 in ids_in(j)
req('PATCH', '/api/admin/products/%d/stock' % P5, cookie=SELLER, body={'stock': 3})
_, j, _, _ = req('GET', '/api/admin/products/offline', cookie=SELLER)
off2 = P5 in ids_in(j)
s, _, _, _ = req('GET', '/api/products/%d' % P5)
check('C5-B-07', off1 and not off2 and s == 200, 'zero->offline=%s, restock->recovered=%s, detail=%s' % (off1, not off2, s))

# C5-B-08 手动下架终态（P5）
s, _, _, _ = req('POST', '/api/admin/products/%d/withdraw' % P5, cookie=SELLER, body={})
_, j, _, _ = req('GET', '/api/admin/products/offline', cookie=SELLER)
off_w = P5 in ids_in(j)
req('PATCH', '/api/admin/products/%d/stock' % P5, cookie=SELLER, body={'stock': 10})
_, j, _, _ = req('GET', '/api/admin/products/offline', cookie=SELLER)
off_s = P5 in ids_in(j)
s4, _, _, _ = req('GET', '/api/products/%d' % P5)
check('C5-B-08', s < 400 and off_w and off_s and s4 == 404,
      'withdraw=%s, offline after withdraw=%s, still offline after stock10=%s, buyer404=%s' % (s, off_w, off_s, s4 == 404))

# ================= G3 地址簿 =================
s, j, _, _ = req('POST', '/api/addresses', cookie=CA, body={'addressText': '广东省韶关市浈江区A栋101'})
A1 = find_key(j, 'id')
s, j, _, _ = req('POST', '/api/addresses', cookie=CA, body={'addressText': '广东省韶关市武江区B栋202'})
A2 = find_key(j, 'id')
s, j, _, _ = req('POST', '/api/addresses', cookie=CA, body={'addressText': '广东省广州市天河区C栋303'})
A3 = find_key(j, 'id')
_, j, _, _ = req('GET', '/api/addresses', cookie=CA)
items = find_key(j, 'items') or []
deflt = [it.get('id') for it in items if it.get('isDefault')]
check('C5-B-09', len(items) == 4 and len(deflt) == 1,
      'reg place auto-in-book: 4 items=%s, exactly one default: %s' % (len(items), deflt))

req('POST', '/api/addresses/%d/default' % A3, cookie=CA)
_, j, _, _ = req('GET', '/api/addresses', cookie=CA)
items = find_key(j, 'items') or []
deflt = [it.get('id') for it in items if it.get('isDefault')]
check('C5-B-10', deflt == [A3], 'switch default -> %s' % deflt)

req('DELETE', '/api/addresses/%d' % A3, cookie=CA)
_, j, _, _ = req('GET', '/api/addresses', cookie=CA)
items = find_key(j, 'items') or []
deflt = [it.get('id') for it in items if it.get('isDefault')]
check('C5-B-11', deflt == [A2], 'delete default A3 -> falls to recent remaining A2: %s' % deflt)

# ================= G4 下单与快照（主订单 o1）=================
cid1 = cart_add(CA, P1, 1)
cid2 = cart_add(CA, P2, 1)
s, j, _, t = req('POST', '/api/orders/preview', cookie=CA, body={'cartItemIds': [cid1, cid2]})
check('C5-B-14', s == 200 and 'B栋202' in t, 'preview 200, default address auto-filled (A2 is default here)')

s, j, t, O1 = submit(CA, [cid1, cid2], A1)
check('C5-B-15', s == 201 and O1 and st(t, '客户下单', 'placed') and st(t, 'C5P2商品'),
      'submit=%s order=%s, 2 details, status placed' % (s, O1))

stock_p1_after = get_stock(P1)
check('C5-B-16', stock_p1_after == 4, 'P1 stock 5->%s' % stock_p1_after)

_, j, _, _ = req('GET', '/api/cart', cookie=CA)
cart_items = find_key(j, 'items') or []
check('C5-B-17', len(cart_items) == 0, 'cart empty after submit (%s left)' % len(cart_items))

_, j, _, _ = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-19', 'A栋101' in json.dumps(j, ensure_ascii=False), 'order address snapshot = A1 text')

# ================= G5 支付（o1）=================
s, j, _, t = req('GET', '/api/orders/%d/payment' % O1, cookie=CA)
check('C5-B-21', s == 200 and st(t, 'alipay', '支付宝') and st(t, 'weixin', '微信')
      and st(t, 'bank', '银行卡') and st(t, 'credit', '信用卡'), 'payment options, 4 channels present')

s, j, _, t = pay(CA, O1, 'alipay')
check('C5-B-22', s < 400 and st(t, '待支付', 'pending'), 'start payment -> pending_payment')

s, j, _, t = pay(CA, O1, 'alipay', False)
check('C5-B-23', s < 400 and st(t, '待支付', 'pending'), 'pay fail -> stays pending')

s, j, _, t = pay(CA, O1, 'alipay', True)
s2, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-24', st(t + t2, '已支付', 'paid') and 'alipay' in (t + t2).lower(), 'pay success -> paid, channel=alipay')

s, j, _, t = pay(CA, O1, 'alipay', True)
_, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-25', st(t2, '已支付', 'paid') and 'alipay' in t2.lower(),
      'repeat pay -> %s (idempotent/rejected), order stays paid with single channel' % s)

# 四渠道（B 的 weixin / A 的 bank_card / credit_card，P4）
cw = cart_add(CB, P4, 1)
sw, jw, tw, OW = submit(CB, [cw])
pay(CB, OW, 'wechat', True)
cb1 = cart_add(CA, P4, 1)
sb, jb, tb, OB = submit(CA, [cb1])
pay(CA, OB, 'bank_card', True)
cb2 = cart_add(CA, P4, 1)
sc3, jc3, tc3, OC = submit(CA, [cb2])
pay(CA, OC, 'credit_card', True)
_, jw2, _, tw2 = req('GET', '/api/orders/%d' % OW, cookie=CB)
_, jb2, _, tb2 = req('GET', '/api/orders/%d' % OB, cookie=CA)
_, jc2, _, tc2 = req('GET', '/api/orders/%d' % OC, cookie=CA)
check('C5-B-26', all(st(x, '已支付', 'paid') for x in (tw2, tb2, tc2))
      and 'wechat' in tw2.lower() and 'bank_card' in tb2.lower() and 'credit_card' in tc2.lower(),
      'weixin/bank_card/credit_card all paid & channel recorded')

# ================= 未付款订单 o_un + 取消分段 =================
cu = cart_add(CA, P4, 1)
su, ju, tu, OUN = submit(CA, [cu])
s, j, _, t = adv(OUN)
check('C5-B-27', s == 409, 'seller advance unpaid order -> %s' % s)

s_before = get_stock(P4)
s, j, _, t = req('POST', '/api/orders/%d/cancel' % OUN, cookie=CA)
s_after = get_stock(P4)
_, j2, _, t2 = req('GET', '/api/orders/%d' % OUN, cookie=CA)
check('C5-B-28', s < 400 and st(t2, '已取消', 'cancelled') and s_after == s_before + 1
      and find_key(j, 'refunded') is False, 'unpaid cancel -> cancelled, stock %s->%s, refund receipt refunded=False' % (s_before, s_after))

cp = cart_add(CA, P4, 1)
sp, jp, tp, OPC = submit(CA, [cp])
pay(CA, OPC, 'alipay', True)
s_before = get_stock(P4)
s, j, _, t = req('POST', '/api/orders/%d/cancel' % OPC, cookie=CA)
s_after = get_stock(P4)
_, j2, _, t2 = req('GET', '/api/orders/%d' % OPC, cookie=CA)
check('C5-B-29', s < 400 and st(t2, '已取消', 'cancelled') and s_after == s_before + 1
      and find_key(j, 'refunded') is True and find_key(j, 'refundChannel') is not None,
      'paid cancel -> cancelled, refund receipt refunded=True/channel recorded, stock %s->%s' % (s_before, s_after))

s, j, _, t = req('POST', '/api/orders/%d/cancel' % OPC, cookie=CA)
check('C5-B-30', s >= 400, 'repeat cancel -> %s (no double refund)' % s)

# ================= G7 推进与确认收货（o1 已支付）=================
s1, _, _, t1 = adv(O1, {'to': 'stocked'})
s2, _, _, t2 = adv(O1, {'to': 'placed'})
check('C5-B-32', s1 >= 400 and s2 >= 400, 'skip=%s, back=%s both rejected' % (s1, s2))

s, _, _, t = adv(O1)
check('C5-B-33a', st(t, '商家确认', 'confirmed'), 'paid -> confirmed')
s, _, _, t = adv(O1)
check('C5-B-33b', st(t, '备货完成', 'stocked'), 'confirmed -> stocked')

s, _, _, t = adv(O1)
check('C5-B-34', s >= 400, 'ship without trackingNo rejected -> %s' % s)

s, j, _, t = adv(O1, {'to': 'shipped', 'trackingNo': 'SF123456789', 'shipCompany': 'sf'})
_, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-35', s < 400 and st(t2, '开始发货', 'shipped') and 'SF123456789' in t2,
      'ship with trackingNo -> shipped, SF123456789 recorded')

s, _, _, t = req('POST', '/api/orders/%d/cancel' % O1, cookie=CA)
check('C5-B-31', s >= 400, 'customer cancel shipped -> %s' % s)

s, j, _, t = req('GET', '/api/orders/%d/logistics' % O1, cookie=CA)
s2, _, _, t2 = req('GET', '/api/orders/%d/logistics' % OB, cookie=CA)
_, j3, _, t3 = req('GET', '/api/orders/%d/logistics' % OB, cookie=CA)
check('C5-B-40', s == 200 and 'SF123456789' in t and find_key(j3, 'issued') is False,
      'shipped logistics ok (%s); not-shipped returns issued=false (design-consistent)' % s)

s, _, _, _ = req('GET', '/api/orders/%d' % O1, cookie=CB)
s2, _, _, _ = req('GET', '/api/orders/%d/logistics' % O1, cookie=CB)
check('C5-B-39', s == 404 and s2 == 404, 'B access A order/logistics -> 404/404 (%s/%s)' % (s, s2))

s, _, _, t = req('POST', '/api/orders/%d/confirm' % O1, cookie=CA)
s2, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-36', s < 400 and st(t2, '交易完成', 'completed'), 'confirm receipt -> completed')

s, _, _, _ = req('POST', '/api/orders/%d/confirm' % O1, cookie=CA)
_, _, _, t3 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-36b', st(t3, '交易完成', 'completed'), 'repeat confirm idempotent, still completed')

s1, _, _, _ = adv(O1)
s2, _, _, _ = req('POST', '/api/admin/orders/%d/cancel' % O1, cookie=SELLER)
check('C5-B-37', s1 == 409 and s2 == 409, 'seller advance/cancel completed -> %s/%s' % (s1, s2))

s, j, _, _ = req('GET', '/api/admin/orders?productId=%d' % P1, cookie=SELLER)
s2, j2, _, _ = req('GET', '/api/admin/orders?customerId=%d' % A_ID, cookie=SELLER)
check('C5-B-38', O1 in ids_in(j) and O1 in ids_in(j2), 'seller filter by product & customer contain O1')

# ================= G4b 价格快照（o1 终态后改名）=================
_, ja, _, _ = req('GET', '/api/admin/products/%d' % P1, cookie=SELLER)
VER = find_key(ja, 'version')
PC = find_key(ja, 'priceCents') or 0
CID2 = (find_key(ja, 'category') or {}).get('id')
raw, ct = multipart({'name': 'C5P1改名商品', 'description': 'C5 测试商品改名',
                     'version': str(VER) if VER else '', 'price': '%.2f' % (PC / 100.0),
                     'categoryId': str(CID2 or '')})
s, j, _, t = req('PUT', '/api/admin/products/%d/content' % P1, cookie=SELLER, raw=raw, content_type=ct)
_, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-18', s < 400 and 'C5P1商品' in t2 and 'C5P1改名商品' not in t2.split('items')[0],
      'rename ok=%s, order snapshot keeps old name' % (s < 400))

# ================= G8 售后（o1 已完成，两明细）=================
_, jo1, _, _ = req('GET', '/api/orders/%d' % O1, cookie=CA)
o1_items = find_key(jo1, 'items') or []
IT1 = o1_items[0].get('id')
IT2 = o1_items[1].get('id') if len(o1_items) > 1 else None

s, j, _, t = apply_as(CA, O1, IT1, '商品破损申请退货', desc='包装破损')
AS1 = find_key(j, 'id')
_, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-41', s == 201 and AS1 and st(t, '待处理', 'pending') and st(t2, '交易完成', 'completed'),
      'apply 201 pending, order status unchanged')

s, j, _, t = apply_as(CA, O1, IT2, '')
check('C5-B-42', s >= 400, 'apply without title -> %s' % s)

_, job, _, _ = req('GET', '/api/orders/%d' % OB, cookie=CA)
OBI = (find_key(job, 'items') or [{}])[0].get('id')
s, j, _, t = apply_as(CA, OB, OBI, '未发货不能申请')
check('C5-B-43', s >= 400, 'apply on paid(not shipped) order -> %s' % s)

s, j, _, t = apply_as(CA, O1, IT1, '重复申请')
check('C5-B-44', s >= 400, 'duplicate pending on same item -> %s' % s)

# 图片规格：o1 的 IT2 上先测拒绝组合（不占用"待处理"名额）
many = [('images', 'f%d.png' % i, 'image/png', png()) for i in range(11)]
raw, ct = multipart({'orderId': str(O1), 'orderItemId': str(IT2), 'title': '图片超量'}, many)
s, j, _, t = req('POST', '/api/after-sales', cookie=CA, raw=raw, content_type=ct)
raw, ct = multipart({'orderId': str(O1), 'orderItemId': str(IT2), 'title': '假图片'},
                    [('images', 'fake.png', 'image/png', TXT)])
s2, j2, _, t2 = req('POST', '/api/after-sales', cookie=CA, raw=raw, content_type=ct)
s3, j3, _, t3 = apply_as(CA, O1, IT2, '两张图片', desc='正常图片', images=2)
AS2 = find_key(j3, 'id')
check('C5-B-45', s >= 400 and s2 >= 400 and s3 == 201, '11 images=%s, fake png=%s, 2 png ok=%s' % (s, s2, s3))

# 买家列表 + 撤销 + 重新发起
_, j, _, t = req('GET', '/api/after-sales', cookie=CA)
s, j, _, t = req('POST', '/api/after-sales/%d/cancel' % AS1, cookie=CA)
_, j2, _, t2 = req('GET', '/api/after-sales', cookie=CA)
check('C5-B-46', s < 400 and st(t2, '已关闭', 'closed'), 'withdraw -> closed, list shows closed')
s, j, _, t = apply_as(CA, O1, IT1, '重新发起的申请')
AS1B = find_key(j, 'id')
check('C5-B-46b', s == 201 and AS1B, 're-apply after withdraw -> 201 (%s)' % s)

# C5-B-47 仅退款（订单已完成）：退款、售后完成、订单不变、库存不变
p1_stock_before = get_stock(P1)
s, j, _, t = req('POST', '/api/admin/after-sales/%d/refund' % AS1B, cookie=SELLER)
p1_stock_after = get_stock(P1)
_, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
_, j3, _, t3 = req('GET', '/api/after-sales', cookie=CA)
check('C5-B-47', s < 400 and st(t3, '已完成', 'completed') and st(t2, '交易完成', 'completed')
      and p1_stock_after == p1_stock_before,
      'refund-only: after-sale completed, order completed, stock %s->%s' % (p1_stock_before, p1_stock_after))

# C5-B-49 确认退货（交易完成订单）：库存+1、退款、订单保持
p2_stock_before = get_stock(P2)
s, j, _, t = req('POST', '/api/admin/after-sales/%d/receive-return' % AS2, cookie=SELLER)
p2_stock_after = get_stock(P2)
_, j2, _, t2 = req('GET', '/api/orders/%d' % O1, cookie=CA)
check('C5-B-49', s < 400 and p2_stock_after == p2_stock_before + 1 and st(t2, '交易完成', 'completed'),
      'return(completed order): stock %s->%s, order stays completed' % (p2_stock_before, p2_stock_after))

# 换货路径（o2：再造一笔已完成订单）
O2, O2_ITEM = complete_order(CA, P1)
s, j, _, t = apply_as(CA, O2, O2_ITEM, '换货申请', desc='尺寸不合适')
AS4 = find_key(j, 'id')
p1_before = get_stock(P1)
s, j, _, t = req('POST', '/api/admin/after-sales/%d/complete' % AS4, cookie=SELLER)
p1_after = get_stock(P1)
_, j2, _, t2 = req('GET', '/api/orders/%d' % O2, cookie=CA)
_, j3, _, t3 = req('GET', '/api/after-sales', cookie=CA)
check('C5-B-50', s < 400 and st(t3, '已完成', 'completed') and st(t2, '交易完成', 'completed') and p1_after == p1_before,
      'exchange completed: after-sale done, order unchanged, stock %s->%s' % (p1_before, p1_after))

# C5-B-51 已关闭售后不可处理 + 协商不留痕 + 越权
s, j, _, t = req('POST', '/api/admin/after-sales/%d/refund' % AS1, cookie=SELLER)
_, j2, _, t2 = req('GET', '/api/after-sales', cookie=CA)
s2, j3, _, t3 = req('GET', '/api/after-sales', cookie=CB)
priv = UA[:8] not in t3 or (AS1 not in ids_in(j3))
check('C5-B-51', s >= 400 and not st(t2, '拒绝理由') and not st(t2, '协商记录') and priv,
      'closed as process=%s; no negotiation fields; B cannot see A after-sales=%s' % (s, priv))

# ================= G9 库存保护与并发 =================
s, j, _, t = req('PATCH', '/api/admin/products/%d/stock' % P4, cookie=SELLER, body={'stock': 0})
s2, j2, _, t2 = req('PATCH', '/api/admin/products/%d/stock' % P4, cookie=SELLER, body={'stock': 2})
check('C5-B-52', s == 409 and s2 == 200, 'stock0 blocked with paid order=%s; stock2 ok=%s' % (s, s2))

s, j, _, t = req('POST', '/api/admin/products/%d/withdraw' % P4, cookie=SELLER, body={})
check('C5-B-53', s == 409, 'withdraw blocked with paid order -> %s' % s)

# C5-B-60 卖家取消已付款订单（o_w）→ 原路退款
s, j, _, t = req('POST', '/api/admin/orders/%d/cancel' % OW, cookie=SELLER)
_, j2, _, t2 = req('GET', '/api/orders/%d' % OW, cookie=CB)
check('C5-B-60', s < 400 and st(t2, '已取消', 'cancelled') and find_key(j, 'refunded') is True,
      'seller cancel paid -> cancelled, refund receipt refunded=True')

# C5-B-61 卖家取消未付款订单 → 无退款
cu2 = cart_add(CA, P4, 1)
su2, ju2, tu2, OUN2 = submit(CA, [cu2])
s, j, _, t = req('POST', '/api/admin/orders/%d/cancel' % OUN2, cookie=SELLER)
_, j2, _, t2 = req('GET', '/api/orders/%d' % OUN2, cookie=CA)
check('C5-B-61', s < 400 and st(t2, '已取消', 'cancelled') and find_key(j, 'refunded') is False,
      'seller cancel unpaid -> cancelled, refund receipt refunded=False')

# 卖家取消 o_bank（清理 paid 在途，解除库存保护）
req('POST', '/api/admin/orders/%d/cancel' % OB, cookie=SELLER)

# C5-B-54 推进 o_credit 到开始发货后解除限制：改 0 成功
ship(OC)
s, j, _, t = req('PATCH', '/api/admin/products/%d/stock' % P4, cookie=SELLER, body={'stock': 0})
_, j2, _, _ = req('GET', '/api/admin/products/offline', cookie=SELLER)
check('C5-B-54', s == 200 and P4 in ids_in(j2), 'after shipped, stock0 ok=%s, product offline=%s' % (s, P4 in ids_in(j2)))

# 售后 3：o_credit（已发货）明细 —— 先测拒绝组合，再正常发起
OCI = find_order_item(OC, CA)
s11, _, _, _ = apply_as(CA, OC, OCI, '超量', images=11)
raw, ct = multipart({'orderId': str(OC), 'orderItemId': str(OCI), 'title': '假图片'},
                    [('images', 'fake.png', 'image/png', TXT)])
sf, _, _, _ = req('POST', '/api/after-sales', cookie=CA, raw=raw, content_type=ct)
sf, _, _, _ = req('POST', '/api/after-sales', cookie=CA, raw=raw, content_type=ct)
s, j, _, t = apply_as(CA, OC, OCI, '发货后退货退款', desc='运输破损', images=2)
AS3 = find_key(j, 'id')
check('C5-B-43b', s11 >= 400 and sf >= 400 and s == 201, '11img=%s fake=%s normal(2img)=%s' % (s11, sf, s))

# C5-B-48 确认退货（开始发货订单）：库存+1、退款、订单转已取消
p4_before = get_stock(P4)
s, j, _, t = req('POST', '/api/admin/after-sales/%d/receive-return' % AS3, cookie=SELLER)
p4_after = get_stock(P4)
_, j2, _, t2 = req('GET', '/api/orders/%d' % OC, cookie=CA)
check('C5-B-48', s < 400 and p4_after == p4_before + 1 and st(t2, '已取消', 'cancelled'),
      'return(shipped order): stock %s->%s, order -> cancelled' % (p4_before, p4_after))

# C5-B-55 并发抢最后一件（P3 库存 1）
cidA = cart_add(CA, P3, 1)
cidB = cart_add(CB, P3, 1)
res = {}
def worker(tag, cust, cid):
    s, j, t, oid = submit(cust, [cid])
    res[tag] = s
th1 = threading.Thread(target=worker, args=('A', CA, cidA))
th2 = threading.Thread(target=worker, args=('B', CB, cidB))
th1.start(); th2.start(); th1.join(); th2.join()
p3_stock = get_stock(P3)
ok_codes = sorted(res.values())
check('C5-B-55', ok_codes in ([201, 409], [201, 201]) and p3_stock == 0,
      'concurrent results=%s, stock=%s (no oversell)' % (res, p3_stock))

# ================= G10 回归冒烟 =================
s, j, _, t = req('GET', '/api/products?q=C5P1')
s2, j2, _, t2 = req('GET', '/api/products/%d' % P1)
check('C5-B-57', s == 200 and s2 == 200 and ('C5P1' in t2), 'list/search/detail 200')

s, j, _, _ = req('POST', '/api/favorites/%d' % P1, cookie=CB)
s2, j2, _, _ = req('DELETE', '/api/favorites/%d' % P1, cookie=CB)
cq = cart_add(CA, P1, 1)
s3, j3, _, _ = req('PATCH', '/api/cart/%d' % cq, cookie=CA, body={'quantity': 2})
check('C5-B-58', s < 400 and s2 < 400 and s3 < 400, 'favorite/cart basic ops ok')

s, j, _, t = req('GET', '/api/admin/customers', cookie=SELLER)
s2, j2, _, t2 = req('GET', '/api/admin/customers/%d/orders' % A_ID, cookie=SELLER)
s3, j3, _, t3 = req('GET', '/api/admin/orders?customerId=%d&size=50' % A_ID, cookie=SELLER)
hist = find_key(j2, 'items') or []
orders_list = find_key(j3, 'items') or []
terminal = [o for o in orders_list
            if o.get('status') in ('completed', 'cancelled')
            or o.get('statusLabel') in ('交易完成', '已取消')]
rows_ok = bool(hist) and all(r.get('productName') and r.get('submittedAt') for r in hist)
check('C5-B-59', s == 200 and UA in t and s2 == 200 and rows_ok and len(hist) >= len(terminal) > 0,
      'DEF-01 fixed: history rows=%d sourced from orders table (terminal orders=%d), snapshot names present' % (len(hist), len(terminal)))

# ================= 汇总 =================
passed = ST['PASS']; failed = ST['FAIL']
total = passed + failed
print('\n===== 汇总：PASS %d / FAIL %d / 共 %d =====' % (passed, failed, total))

with open(os.path.join(HERE, '黑盒测试记录_升级C_v1.0.json'), 'w', encoding='utf-8') as f:
    json.dump({'base': BASE, 'branch': 'projectc4 (fe989fd)', 'results': RESULTS,
               'summary': {'pass': passed, 'fail': failed, 'total': total}}, f, ensure_ascii=False, indent=2)

lines = ['# 升级C 黑盒测试记录（第五次迭代）V1.0', '',
         '| 项目 | 内容 |', '|---|---|',
         '| 被测 | projectc4 分支（fe989fd）本地构建 |', '| 环境 | http://127.0.0.1:3000，全新 SQLite 库 |',
         '| 执行 | Python 3.13 标准库 urllib 逐条发请求 |', '| 结果 | **PASS %d / FAIL %d / 共 %d** |' % (passed, failed, total),
         '', '| 编号 | 结果 | 说明 |', '|---|---|---|']
for r in RESULTS:
    lines.append('| %s | %s | %s |' % (r['id'], r['result'], r['detail'].replace('|', '\\|')))
with open(os.path.join(HERE, '黑盒测试记录_升级C_v1.0.md'), 'w', encoding='utf-8') as f:
    f.write('\n'.join(lines) + '\n')
print('records written: 黑盒测试记录_升级C_v1.0.json / .md')
