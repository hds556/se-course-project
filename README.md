# 在线购物系统 · 第六次阶段性评审（陈心冉 · 开发 C）

本分支 `projectDc` 以 `projectDd`（A/B/D 已合入的最完整基线）为基础，完成智能体接入迭代分工文档中 C 负责的五项任务：协议购物车四端点（创建/检索/更新/取消）与最近浏览记录。阶段 2 的 `/carts` 至此合入，平台的四阶段接入闭环全部就绪。

## 我完成的五项工作（开发 C）

| 需求 | 本次改动 |
| --- | --- |
| #14322 创建购物车 | `POST /carts`，201 创建 `active` 购物车；`Idempotency-Key` 同键重放原响应并带 `Idempotent-Replayed: true`，指纹不同返回 409。全程不预占、不扣减库存（BR-02）。 |
| #14323 检索购物车 | `GET /carts/{id}`，200 返回完整快照；不存在或已取消返回 404 / `CART_NOT_FOUND`。 |
| #14324 更新购物车 | `PUT /carts/{id}`，全量替换 `line_items` 并重新定价，买家字段按对象合并；已下架商品置灰保留（`available=false`）。 |
| #14325 取消购物车 | `POST /carts/{id}/cancel`，200 软删除转 `canceled`，之后检索/更新均 404。 |
| #14343 最近浏览记录 | `GET /api/agent/recent-views?email=&limit=`，按买家邮箱列出最近浏览商品，最近优先；复用开发 D 的浏览去重表与商品 Feed 视图，不新增表、不重复计数。 |

所有接口要求 `Authorization: Bearer <key>` 与 `API-Version: 2026-11-19`；两个 POST 还要 `Idempotency-Key`。发现文档 `/.well-known/acp.json` 中 `carts` 的四个地址由 A 预先声明，本次实现与之完全一致，无需改动。详细字段、请求示例与验收见 [陈心冉成果物](陈心冉成果物/README.md)。

## 代码基线

本分支在 `projectDd` 的代码基线上开发，A/B/D 已完成的功能代码（智能体发现与 Feed、结算会话、商品热度与推荐等）均作为基线保留，以保证项目可正常编译运行。本次新增与改动仅涉及上表 C 的五项需求，详见 [陈心冉成果物](陈心冉成果物/README.md)。

## 本地运行与自测

项目使用 Java 17、Spring Boot 3.4 和 SQLite。Windows 下在项目根目录执行：

```powershell
.\mvnw.cmd package
java -jar target\shopping-system-1.0.0.jar
```

- 买家端：<http://127.0.0.1:3000/>（可通过「排序方式」切换默认排序或「按热度排序」）
- 卖家后台：<http://127.0.0.1:3000/admin.html>（初始账号 `admin`，默认密码 `admin1234`）
- 运行集成测试：Windows 执行 `.\mvnw.cmd test`（Linux/macOS 执行 `./mvnw test`）
- 运行智能体接入分阶段自测（需先启动服务并设置环境变量 `SHOP_AGENT_API_KEY`）：

```powershell
python scripts/agent_self_test.py --base-url http://127.0.0.1:3000 --secret-scan . --print-registration
```

## 运行配置

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `SHOP_HOST` | `127.0.0.1` | 监听地址（容器内为 `0.0.0.0`） |
| `SHOP_PORT` | `3000` | 监听端口 |
| `SHOP_DB_FILE` | `./data/shop.db` | SQLite 数据库文件 |
| `SHOP_UPLOAD_DIR` | `./uploads` | 商品图片与售后凭证目录 |
| `SHOP_DATA_FILE` | `./data.json` | 旧版 JSON 数据迁移来源 |
| `DEFAULT_SELLER_PASSWORD` | `admin1234` | 首次创建卖家账号的初始密码 |
| `SHOP_AGENT_BASE_URL` | 空（按请求推导） | 公网访问基地址，供 `/.well-known/acp.json` 渲染接口地址 |
| `SHOP_AGENT_API_KEY` | 空 | 平台调用智能体接口的 Bearer Key（严禁明文入库） |
| `SHOP_LLM_BASE_URL` | `https://api.siliconflow.cn/v1` | 国产大模型服务地址（OpenAI 兼容协议） |
| `SHOP_LLM_MODEL` | `Qwen/Qwen2.5-7B-Instruct` | 商家答疑模型名称 |
| `SHOP_LLM_API_KEY` | 空（自动降级检索问答） | 国产大模型 API Key（严禁明文入库） |
