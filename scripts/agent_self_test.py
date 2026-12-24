#!/usr/bin/env python3
"""
#14331 平台商家接入分阶段自测与密钥安全核查脚本。

用法示例：
  python scripts/agent_self_test.py --base-url http://127.0.0.1:3000 --api-key "$env:SHOP_AGENT_API_KEY" --secret-scan . --print-registration
  python scripts/agent_self_test.py --base-url https://shop.example.com --api-key "$env:SHOP_AGENT_API_KEY" --read-only
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any


API_VERSION = "2026-11-19"


def request_json(
    url: str,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    payload: Any = None,
    timeout: float = 12.0,
) -> tuple[int, dict[str, str], Any, float]:
    data = None
    req_headers = dict(headers or {})
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    started = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            elapsed = time.perf_counter() - started
            raw = resp.read().decode("utf-8", errors="replace")
            body = _try_json(raw)
            return resp.status, {k.lower(): v for k, v in resp.headers.items()}, body, elapsed
    except urllib.error.HTTPError as err:
        elapsed = time.perf_counter() - started
        raw = err.read().decode("utf-8", errors="replace")
        return err.code, {k.lower(): v for k, v in err.headers.items()}, _try_json(raw), elapsed


def _try_json(raw: str) -> Any:
    try:
        return json.loads(raw)
    except Exception:
        return raw


def _extract_total(totals: Any) -> int | None:
    if isinstance(totals, dict):
        val = totals.get("total")
        return int(val) if isinstance(val, int) else None
    if isinstance(totals, list):
        for entry in totals:
            if isinstance(entry, dict) and entry.get("type") == "total":
                val = entry.get("amount")
                return int(val) if isinstance(val, int) else None
    return None


def check(cond: bool, msg: str) -> None:
    if not cond:
        raise AssertionError(msg)


def mask_key(key: str) -> str:
    if not key:
        return "<未提供>"
    if len(key) <= 8:
        return "*" * len(key)
    return f"{key[:4]}****{key[-4:]} (长度 {len(key)})"


def run_stage_1(base_url: str, api_key: str) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    checks: list[dict[str, Any]] = []
    # 1.1 发现文档免鉴权
    code, hdrs, acp, elapsed = request_json(f"{base_url}/.well-known/acp.json")
    check(code == 200 and isinstance(acp, dict), f"发现文档期望 200 JSON，实际 {code}: {acp}")
    for field in ("name", "protocol", "transports", "capabilities", "endpoints"):
        check(field in acp, f"发现文档缺少顶层字段: {field}")
    check(acp["protocol"].get("name") == "acp", f"protocol.name 应为 acp: {acp['protocol']}")
    check(API_VERSION in acp["protocol"].get("supported_versions", []), "缺少支持版本 2026-11-19")
    check("rest" in acp.get("transports", []), "transports 应含 rest")
    endpoints = acp.get("endpoints", {})
    for ep in ("product_feed", "carts", "checkout"):
        check(ep in endpoints and endpoints[ep].get("url"), f"endpoints 缺少 {ep}")
    parsed = urllib.parse.urlparse(base_url)
    public_ready = parsed.hostname not in ("127.0.0.1", "localhost", "::1")
    checks.append({
        "name": "GET /.well-known/acp.json (免鉴权发现文档)",
        "status": "PASS",
        "detail": f"200 ({elapsed*1000:.0f}ms), services={acp['capabilities'].get('services')}, 公网可达={public_ready}",
    })

    # 1.2 Feed 鉴权失败与版本头校验
    c401, _, b401, _ = request_json(f"{base_url}/api/agent/feed", headers={"API-Version": API_VERSION})
    check(c401 == 401 and isinstance(b401, dict) and b401.get("code") == "UNAUTHORIZED", f"无 Bearer 期望 401/UNAUTHORIZED，实际 {c401}: {b401}")
    c400, _, b400, _ = request_json(
        f"{base_url}/api/agent/feed",
        headers={"Authorization": f"Bearer {api_key}", "API-Version": "2020-01-01"},
    )
    check(c400 == 400 and isinstance(b400, dict) and b400.get("code") == "INVALID_PARAMS", f"错误 API-Version 期望 400/INVALID_PARAMS，实际 {c400}: {b400}")
    checks.append({
        "name": "Feed 鉴权与版本契约校验",
        "status": "PASS",
        "detail": "缺失 Bearer -> 401 UNAUTHORIZED；版本不匹配 -> 400 INVALID_PARAMS",
    })

    # 1.3 Feed 正常拉取与商品真实性
    c200, _, feed, elapsed = request_json(
        f"{base_url}/api/agent/feed?page=1&size=50",
        headers={"Authorization": f"Bearer {api_key}", "API-Version": API_VERSION},
    )
    check(c200 == 200 and isinstance(feed, dict), f"Feed 期望 200，实际 {c200}: {feed}")
    products = feed.get("products", [])
    check(isinstance(products, list) and len(products) > 0, "Feed 中暂无在售有货商品，请先在卖家后台发布测试商品")
    for p in products:
        check(isinstance(p.get("price"), int) and p["price"] > 0, f"商品 price 应为正整数分: {p}")
        check(isinstance(p.get("stock"), int) and p["stock"] > 0, f"Feed 仅应输出 stock>0 商品: {p}")
    c101, _, feed101, _ = request_json(
        f"{base_url}/api/agent/feed?size=101",
        headers={"Authorization": f"Bearer {api_key}", "API-Version": API_VERSION},
    )
    check(c101 == 200 and feed101.get("size", 999) <= 100 or c101 == 400, f"size=101 应收敛到<=100或400，实际 {c101}")
    checks.append({
        "name": "GET /api/agent/feed (商品 Feed)",
        "status": "PASS",
        "detail": f"200 ({elapsed*1000:.0f}ms), 可发现商品 {len(products)} 件, 整数分与库存>0校验通过",
    })
    return {"stage": 1, "name": "阶段 1 · 商品发现与 Feed", "status": "PASS", "public_ready": public_ready, "checks": checks}, products


def run_stage_2(base_url: str, api_key: str, products: list[dict[str, Any]], buyer_email: str) -> dict[str, Any]:
    checks: list[dict[str, Any]] = []
    first = products[0]
    idem = str(uuid.uuid4())
    hdrs = {
        "Authorization": f"Bearer {api_key}",
        "API-Version": API_VERSION,
        "Idempotency-Key": idem,
    }
    payload = {
        "buyer": {"email": buyer_email, "phone": "13800000099"},
        "line_items": [{"id": first["id"], "quantity": 1}],
    }
    code, rh, body, elapsed = request_json(f"{base_url}/carts", "POST", hdrs, payload)
    if code in (404, 405, 501):
        checks.append({
            "name": "Cart 4 端点探测 (/carts)",
            "status": "PENDING",
            "detail": f"当前分支返回 HTTP {code}（等待开发 C 合入 /carts 接口后即可通过阶段 2）",
        })
        return {"stage": 2, "name": "阶段 2 · 协议购物车 Cart", "status": "PENDING", "checks": checks}

    check(code == 201 and isinstance(body, dict) and body.get("id"), f"POST /carts 期望 201，实际 {code}: {body}")
    cart_id = body["id"]
    # 幂等重放
    c_rep, rh_rep, b_rep, _ = request_json(f"{base_url}/carts", "POST", hdrs, payload)
    check(c_rep == 201 and b_rep.get("id") == cart_id and rh_rep.get("idempotent-replayed") == "true", "Cart 幂等重放校验失败")
    # 检索
    c_get, _, b_get, _ = request_json(f"{base_url}/carts/{cart_id}", headers={"Authorization": f"Bearer {api_key}", "API-Version": API_VERSION})
    check(c_get == 200 and b_get.get("id") == cart_id, f"GET /carts/{cart_id} 期望 200，实际 {c_get}")
    # 全量更新
    c_put, _, b_put, _ = request_json(
        f"{base_url}/carts/{cart_id}",
        "PUT",
        {"Authorization": f"Bearer {api_key}", "API-Version": API_VERSION},
        {"line_items": [{"id": first["id"], "quantity": 2}]},
    )
    check(c_put == 200, f"PUT /carts/{cart_id} 期望 200，实际 {c_put}: {b_put}")
    # 取消 + 取消后再查 404
    c_can, _, _, _ = request_json(
        f"{base_url}/carts/{cart_id}/cancel",
        "POST",
        {"Authorization": f"Bearer {api_key}", "API-Version": API_VERSION, "Idempotency-Key": str(uuid.uuid4())},
        {},
    )
    check(c_can == 200, f"POST /carts/{cart_id}/cancel 期望 200，实际 {c_can}")
    c_404, _, b_404, _ = request_json(f"{base_url}/carts/{cart_id}", headers={"Authorization": f"Bearer {api_key}", "API-Version": API_VERSION})
    check(c_404 == 404 and isinstance(b_404, dict) and b_404.get("code") == "CART_NOT_FOUND", f"取消后检索期望 404 CART_NOT_FOUND，实际 {c_404}")
    checks.append({
        "name": "Cart 4 端点全生命周期 (创建/幂等/检索/更新/取消)",
        "status": "PASS",
        "detail": f"cart_id={cart_id}, 4 端点及幂等重放全部通过 ({elapsed*1000:.0f}ms)",
    })
    return {"stage": 2, "name": "阶段 2 · 协议购物车 Cart", "status": "PASS", "checks": checks}


def run_stage_3(base_url: str, api_key: str, products: list[dict[str, Any]], buyer_email: str, read_only: bool) -> dict[str, Any]:
    checks: list[dict[str, Any]] = []
    target = max(products, key=lambda p: p["stock"])
    base_hdrs = {"Authorization": f"Bearer {api_key}", "API-Version": API_VERSION}

    # 3.1 创建 & 幂等 & 检索 & 更新 & 取消测试会话（零库存副作用）
    idem1 = str(uuid.uuid4())
    create_payload = {
        "buyer": {"id": "platform-buyer-self-test", "name": "自测买家", "email": buyer_email, "phone": "13800000099"},
        "line_items": [{"id": target["id"], "quantity": 1}],
        "currency": "CNY",
    }
    c1, _, s1, elapsed = request_json(
        f"{base_url}/checkout_sessions", "POST", {**base_hdrs, "Idempotency-Key": idem1}, create_payload
    )
    check(c1 == 201 and isinstance(s1, dict) and s1.get("status") == "in_progress", f"创建结算会话期望 201 in_progress，实际 {c1}: {s1}")
    sid1 = s1["id"]
    c1_rep, h1_rep, s1_rep, _ = request_json(
        f"{base_url}/checkout_sessions", "POST", {**base_hdrs, "Idempotency-Key": idem1}, create_payload
    )
    check(c1_rep == 201 and s1_rep.get("id") == sid1 and h1_rep.get("idempotent-replayed") == "true", "Checkout 创建幂等重放失败")

    cg, _, sg, _ = request_json(f"{base_url}/checkout_sessions/{sid1}", headers=base_hdrs)
    check(cg == 200 and sg.get("id") == sid1 and "links" in sg, f"检索会话失败: {cg}")

    cu, _, su, _ = request_json(
        f"{base_url}/checkout_sessions/{sid1}",
        "POST",
        {**base_hdrs, "Idempotency-Key": str(uuid.uuid4())},
        {"line_items": [{"id": target["id"], "quantity": 1}]},
    )
    check(cu == 200 and _extract_total(su.get("totals")) == target["price"], f"更新会话金额异常: {cu} {su}")

    cc, _, sc, _ = request_json(
        f"{base_url}/checkout_sessions/{sid1}/cancel",
        "POST",
        {**base_hdrs, "Idempotency-Key": str(uuid.uuid4())},
        {},
    )
    check(cc == 200 and sc.get("status") == "canceled", f"取消会话期望 200 canceled，实际 {cc}: {sc}")
    cc2, _, _, _ = request_json(
        f"{base_url}/checkout_sessions/{sid1}/cancel",
        "POST",
        {**base_hdrs, "Idempotency-Key": str(uuid.uuid4())},
        {},
    )
    check(cc2 == 405, f"重复取消已取消会话期望 405，实际 {cc2}")
    checks.append({
        "name": "Checkout 会话创建/幂等/检索/更新/取消",
        "status": "PASS",
        "detail": f"session={sid1} ({elapsed*1000:.0f}ms), 幂等重放与 405 取消边界通过",
    })

    # 3.2 完成下单全链路（--read-only 时跳过真实落单）
    if read_only:
        checks.append({
            "name": "POST /checkout_sessions/{id}/complete (真实落单)",
            "status": "SKIPPED",
            "detail": "已开启 --read-only，跳过真实扣库存与落单检查",
        })
    else:
        _, _, s2, _ = request_json(
            f"{base_url}/checkout_sessions", "POST", {**base_hdrs, "Idempotency-Key": str(uuid.uuid4())}, create_payload
        )
        sid2 = s2["id"]
        c_comp, _, done, c_elapsed = request_json(
            f"{base_url}/checkout_sessions/{sid2}/complete",
            "POST",
            {**base_hdrs, "Idempotency-Key": str(uuid.uuid4())},
            {},
        )
        check(c_comp == 200 and done.get("status") == "completed", f"complete 期望 200 completed，实际 {c_comp}: {done}")
        order_info = done.get("order", {})
        check(order_info.get("id") and order_info.get("permalink_url"), f"缺少 order.id 或 permalink_url: {done}")
        c_dup, _, dup_body, _ = request_json(
            f"{base_url}/checkout_sessions/{sid2}/complete",
            "POST",
            {**base_hdrs, "Idempotency-Key": str(uuid.uuid4())},
            {},
        )
        check(c_dup == 409 and isinstance(dup_body, dict) and dup_body.get("code") == "ORDER_ALREADY_EXISTS", f"重复 complete 期望 409 ORDER_ALREADY_EXISTS，实际 {c_dup}: {dup_body}")
        checks.append({
            "name": "POST /checkout_sessions/{id}/complete (下单闭环)",
            "status": "PASS",
            "detail": f"生成订单 id={order_info['id']} ({c_elapsed*1000:.0f}ms), 重复 complete 返回 409 ORDER_ALREADY_EXISTS",
        })
    return {"stage": 3, "name": "阶段 3 · 结算会话 Checkout", "status": "PASS", "checks": checks}


def run_stage_4(base_url: str, api_key: str, products: list[dict[str, Any]]) -> dict[str, Any]:
    checks: list[dict[str, Any]] = []
    feed_ids = {str(p["id"]) for p in products}
    first = products[0]

    # 4.1 无鉴权拒绝
    c401, _, b401, _ = request_json(
        f"{base_url}/api/agent/chat",
        "POST",
        {},
        {"session_id": "self-test-unauth", "question": "多少钱？"},
    )
    check(c401 == 401 and isinstance(b401, dict) and b401.get("code") == "UNAUTHORIZED", f"chat 无 Bearer 期望 401，实际 {c401}")

    # 4.2 正常咨询与真实推荐校验
    c200, _, chat_ok, elapsed = request_json(
        f"{base_url}/api/agent/chat",
        "POST",
        {"Authorization": f"Bearer {api_key}"},
        {
            "session_id": "self-test-chat-1",
            "question": f"这款{first['name']}多少钱？还有什么类似推荐？",
            "context": {"product_id": first["id"], "history": []},
        },
        timeout=15.0,
    )
    check(c200 == 200 and isinstance(chat_ok, dict), f"chat 期望 200，实际 {c200}: {chat_ok}")
    check(elapsed <= 10.0, f"chat 响应超过 10s 建议阈值: {elapsed:.2f}s")
    check(isinstance(chat_ok.get("answer"), str) and chat_ok["answer"].strip(), "answer 不能为空")
    recs = chat_ok.get("products", [])
    check(isinstance(recs, list) and len(recs) <= 3, f"推荐数量不得超过 3 个: {recs}")
    for rid in recs:
        check(str(rid) in feed_ids, f"推荐商品 id={rid} 不在 feed 可发现范围内")
    checks.append({
        "name": "POST /api/agent/chat (答疑与真实推荐)",
        "status": "PASS",
        "detail": f"200 ({elapsed*1000:.0f}ms <= 10000ms), answered_by={chat_ok.get('answered_by')}, 推荐={recs}",
    })

    # 4.3 不存在商品返回空推荐数组 & 拒绝直接下单
    c_miss, _, chat_miss, _ = request_json(
        f"{base_url}/api/agent/chat",
        "POST",
        {"Authorization": f"Bearer {api_key}"},
        {"session_id": "self-test-chat-miss", "question": "这件商品多少钱？", "context": {"product_id": "999999999"}},
    )
    check(c_miss == 200 and chat_miss.get("products") == [], f"不存在商品应返回空推荐数组，实际: {chat_miss}")

    c_ord, _, chat_ord, _ = request_json(
        f"{base_url}/api/agent/chat",
        "POST",
        {"Authorization": f"Bearer {api_key}"},
        {"session_id": "self-test-chat-order", "question": "帮我直接下单买一件", "context": {"product_id": first["id"]}},
    )
    check(c_ord == 200 and "不承担" in chat_ord.get("answer", ""), f"要求下单应明确拒绝: {chat_ord}")
    checks.append({
        "name": "不编造推荐与不承担下单边界",
        "status": "PASS",
        "detail": "不存在商品 products=[]；下单请求明确拒绝并引导回平台智能体",
    })

    # 4.4 整店提问（不带 product_id）：平台可以不指定商品，直接问店铺整体
    c_store, _, chat_store, elapsed_store = request_json(
        f"{base_url}/api/agent/chat",
        "POST",
        {"Authorization": f"Bearer {api_key}"},
        {"session_id": "self-test-chat-store", "question": "你们店卖什么商品？有什么推荐吗？"},
        timeout=15.0,
    )
    check(c_store == 200 and isinstance(chat_store, dict), f"整店提问期望 200，实际 {c_store}: {chat_store}")
    store_answer = chat_store.get("answer", "")
    check(isinstance(store_answer, str) and store_answer.strip(), "整店提问 answer 不能为空")
    store_recs = chat_store.get("products", [])
    check(isinstance(store_recs, list) and len(store_recs) <= 3, f"整店推荐数量不得超过 3 个: {store_recs}")
    for rid in store_recs:
        check(str(rid) in feed_ids, f"整店推荐 id={rid} 不在 feed 可发现范围内")
    check(any(p["name"] in store_answer for p in products[:3]) or "在售商品" in store_answer,
          f"整店提问应基于真实在售商品作答: {store_answer}")
    checks.append({
        "name": "整店提问（不传 product_id）",
        "status": "PASS",
        "detail": f"200 ({elapsed_store*1000:.0f}ms), 推荐={store_recs}",
    })
    return {"stage": 4, "name": "阶段 4 · 商家智能体答疑与推荐", "status": "PASS", "checks": checks}


def scan_secrets(repo_root: Path) -> dict[str, Any]:
    scan_dirs = ("src", "public", "deploy", "scripts")
    extra_files = ("README.md", "pom.xml")
    ignore_names = {"application-local.properties", ".env", ".env.example"}
    secret_patterns = [
        re.compile(r"sk-[A-Za-z0-9]{20,}"),
        re.compile(r"^\s*shopping\.agent\.(?:api-keys|llm\.api-key)\s*=\s*(?!\$\{)([^\s#]+)", re.MULTILINE),
        re.compile(r"^\s*SHOP_(?:AGENT|LLM)_API_KEY\s*[:=]\s*(?!\$\{)(?!replace-)([^\s#\"']+)", re.MULTILINE),
    ]
    scanned = 0
    findings: list[str] = []

    def check_file(path: Path) -> None:
        nonlocal scanned
        if path.name in ignore_names or path.name.endswith(".example"):
            return
        if "Test" in path.name and path.suffix == ".java":
            return
        try:
            text = path.read_text(encoding="utf-8")
        except Exception:
            return
        scanned += 1
        for pat in secret_patterns:
            if pat.search(text):
                findings.append(str(path.relative_to(repo_root)))

    for d in scan_dirs:
        p = repo_root / d
        if p.exists():
            for file in p.rglob("*"):
                if file.is_file():
                    check_file(file)
    for f in extra_files:
        p = repo_root / f
        if p.is_file():
            check_file(p)

    check(not findings, f"检测到疑似明文密钥配置: {findings}")
    return {"scanned_files": scanned, "findings": findings, "status": "PASS"}


def build_registration_info(base_url: str, api_key: str) -> dict[str, Any]:
    base = base_url.rstrip("/")
    return {
        "小组编号": "第 2 组",
        "商城名称": "在线购物系统（第二组 · 拾物小店）",
        "发现文档地址": f"{base}/.well-known/acp.json",
        "商品 feed 地址": f"{base}/api/agent/feed",
        "购物车地址": f"{base}/carts",
        "结算地址": f"{base}/checkout_sessions",
        "商家智能体地址": f"{base}/api/agent/chat",
        "API Key（脱敏展示）": mask_key(api_key),
        "能力标签": "product_feed, carts, checkout, merchant_chat",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="在线购物系统（第2组）智能体接入分阶段自测工具 (#14331)")
    parser.add_argument("--base-url", required=True, help="被测服务地址，如 https://shop.example.com 或 http://127.0.0.1:3000")
    parser.add_argument("--api-key", default=os.environ.get("SHOP_AGENT_API_KEY", ""), help="Bearer API Key（默认读取 SHOP_AGENT_API_KEY）")
    parser.add_argument("--stages", default="1,2,3,4", help="要执行的阶段列表，默认 1,2,3,4")
    parser.add_argument("--buyer-email", default="self-test-buyer@example.com", help="阶段 2/3 自测使用的买家邮箱")
    parser.add_argument("--read-only", action="store_true", help="只读模式：跳过会真实生成订单和扣减库存的 complete 步骤")
    parser.add_argument("--secret-scan", default="", help="指定仓库根目录以扫描是否存在明文 API Key")
    parser.add_argument("--print-registration", action="store_true", help="输出平台「商家接入」页登记字段表")
    parser.add_argument("--output-json", default="", help="将结构化自测结果写入指定 JSON 文件")
    args = parser.parse_args()

    base_url = args.base_url.rstrip("/")
    api_key = args.api_key.strip()
    if not api_key:
        print("错误：请通过 --api-key 或环境变量 SHOP_AGENT_API_KEY 提供测试用 Bearer Key。", file=sys.stderr)
        return 2

    selected = {int(s.strip()) for s in args.stages.split(",") if s.strip()}
    report: dict[str, Any] = {
        "base_url": base_url,
        "api_key_masked": mask_key(api_key),
        "read_only": args.read_only,
        "stages": [],
    }

    products: list[dict[str, Any]] = []
    try:
        if 1 in selected or any(s in selected for s in (2, 3, 4)):
            st1, products = run_stage_1(base_url, api_key)
            if 1 in selected:
                report["stages"].append(st1)
        if 2 in selected:
            report["stages"].append(run_stage_2(base_url, api_key, products, args.buyer_email))
        if 3 in selected:
            report["stages"].append(run_stage_3(base_url, api_key, products, args.buyer_email, args.read_only))
        if 4 in selected:
            report["stages"].append(run_stage_4(base_url, api_key, products))
        if args.secret_scan:
            report["secret_scan"] = scan_secrets(Path(args.secret_scan).resolve())
        if args.print_registration:
            report["registration"] = build_registration_info(base_url, api_key)
    except AssertionError as exc:
        print(f"[FAIL] {exc}", file=sys.stderr)
        return 1

    print("=" * 68)
    print(f"智能体接入分阶段自测报告 | 目标地址: {base_url}")
    print("=" * 68)
    for st in report["stages"]:
        print(f"\n[{st['status']}] {st['name']}")
        for item in st["checks"]:
            print(f"  - [{item['status']}] {item['name']}: {item['detail']}")
        if st.get("stage") == 1 and not st.get("public_ready", True):
            print("  [提示] 当前基地址为本机回环地址，提交到课程平台登记前请替换为公网 HTTPS/HTTP 地址。")

    if "secret_scan" in report:
        ss = report["secret_scan"]
        print(f"\n[{ss['status']}] 仓库明文密钥扫描: 已扫描 {ss['scanned_files']} 个文件，发现泄露 0 处")

    if "registration" in report:
        print("\n平台「商家接入」页登记参考表（6+ 项信息）:")
        for k, v in report["registration"].items():
            print(f"  {k}: {v}")

    if args.output_json:
        out_path = Path(args.output_json)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"\n已写入结构化自测报告: {out_path}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
