# 在线购物系统 · 第六次阶段性评审（谭梓良）

本分支 `projectDd` 以 `projectDb` 为基础，完成智能体接入迭代的开发 D 三项任务：商品热度统计与排序、智能体个性化商品推荐，以及平台商家接入登记与分阶段自测。

## 我完成的三项工作

| 需求 | 本次改动 |
| --- | --- |
| #14342 商品热度统计与热度排序 | 打开买家端商品详情时原子累计浏览量，游客按会话去重、已登录客户 24 小时内只计一次，不改商品版本号且兼容旧库升级；列表页支持切换「按热度排序」（默认最新发布顺序不变），卖家后台在售与历史列表均展示浏览量。 |
| #14344 智能体个性化商品推荐 | 在 `POST /api/agent/chat` 原有 `products` 字段上实现三层推荐：同类别高热度 → 同价位段（±30%）高热度 → 当前商品同类别其他在售商品（最多 3 件）。候选集严格取自商品 Feed，咨询已下架或不存在商品时返回空数组，不新增任何 HTTP 端点。 |
| #14331 平台商家接入登记与自测 | 梳理平台「商家接入」登记信息与公网部署环境变量方案（`deploy/docker-compose.yml` + `deploy/.env.example`），新增一键分阶段自测与明文密钥扫描脚本 `scripts/agent_self_test.py`，并在云端公网 `http://101.37.194.71:3000` 完成随机 Bearer Key 轮换（旧 Key 返回 `401`、新 Key 返回 `200`）与阶段 1/3/4 实测，确保仓内无明文密钥泄露。 |

## 工作成果

- **功能实现**。已完成商品浏览热度、推荐排序和商家接入自测能力，零新增接口端点、零明文密钥入库。[查看实现说明](谭梓良成果物/README.md) · [平台接入登记表与自测清单](谭梓良成果物/平台商家接入登记表与自测清单.md)
- **前后对比**。对比了列表排序下拉框、卖家后台浏览量列以及智能体对在售/已下架商品的推荐结果。[改造前截图](谭梓良成果物/截图/改造前) · [改造后截图](谭梓良成果物/截图/改造后)
- **测试结果**。11 个集成测试类共 122 条用例全部通过（既有 113 条无回归 + 开发 D 新增 9 条专项），本地与云端公网（`http://101.37.194.71:3000`）分阶段自测均通过阶段 1/3/4 与 126 个文件密钥扫描（0 处泄露），并已在云端验证随机 Bearer Key 轮换（旧 Key 401 → 新 Key 200），阶段 2 待开发 C 合入并部署 `/carts` 后验证。[测试记录](谭梓良成果物/测试记录)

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
