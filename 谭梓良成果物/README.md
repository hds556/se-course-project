# 第六次迭代工作成果 · 谭梓良（开发 D）

## 本次完成的需求

| 需求 | 实现内容 |
| --- | --- |
| #14342 商品热度统计与热度排序 | 打开商品详情页时按规则累计浏览量（游客按 HttpOnly 会话 Cookie 去重，已登录客户 24 小时内同一商品只计一次）；列表页新增「按热度排序」选项，默认最新发布倒序不变；卖家后台在售商品与历史商品表均展示浏览量；原生 SQL 原子加 1，不修改商品乐观锁 `version`，并支持旧 SQLite 库无缝升级。 |
| #14344 智能体个性化商品推荐 | 沿用 `POST /api/agent/chat` 响应中的 `products` 字段（不新增端点与请求字段），按「同类别高热度 → 同价位段（±30%）高热度 → 当前商品同类别其他在售商品」优先级推荐最多 3 件真实在售有货商品；咨询不存在或已停售商品时严格返回 `[]`。 |
| #14331 平台商家接入登记与自测 | 补齐 `deploy/docker-compose.yml` 环境变量透传与 `deploy/.env.example` 模板，整理平台「商家接入」页完整登记字段与自测清单，实现 `scripts/agent_self_test.py` 一键完成阶段 1–4 连通性与明文密钥扫描，并在阿里云公网（`http://101.37.194.71:3000`）完成随机 Bearer Key 轮换（旧 Key 401 / 新 Key 200）与公网阶段 1/3/4 实测。 |

## 我做的改动

- **商品热度与排序（#14342）**
  - 实体与迁移：[ProductEntity.java](../src/main/java/com/coursewise/shopping/domain/ProductEntity.java) 新增非负 `view_count` 字段；[ProductViewDedupEntity.java](../src/main/java/com/coursewise/shopping/catalog/ProductViewDedupEntity.java)、[ProductViewDedupRepository.java](../src/main/java/com/coursewise/shopping/catalog/ProductViewDedupRepository.java) 持久化客户 24 小时浏览去重记录；[ProductViewSchemaMigration.java](../src/main/java/com/coursewise/shopping/catalog/ProductViewSchemaMigration.java) 负责旧库升级补默认值与建索引。
  - 服务与接口：[ProductViewService.java](../src/main/java/com/coursewise/shopping/catalog/ProductViewService.java) 实现客户 24 小时与游客会话双路径去重；[CustomerService.java](../src/main/java/com/coursewise/shopping/customer/CustomerService.java) 提供只读会话解析；[CatalogService.java](../src/main/java/com/coursewise/shopping/catalog/CatalogService.java) 与 [CatalogController.java](../src/main/java/com/coursewise/shopping/catalog/CatalogController.java) 复用既有 `/api/products` 与 `/api/products/{id}` 完成热度排序与详情计数（未新增端点）。
  - 页面展示：[index.html](../public/index.html)、[app.js](../public/app.js)、[catalog.css](../public/catalog.css) 增加「排序方式」切换与卡片/详情浏览量；[admin.html](../public/admin.html)、[admin.js](../public/admin.js) 在在售与历史商品表格中展示「浏览量」列。
- **智能体个性化推荐（#14344）**
  - 新增 [AgentRecommendationService.java](../src/main/java/com/coursewise/shopping/agent/AgentRecommendationService.java)，仅从 `AgentProductFeed` 候选池中按三层热度优先级选出最多 3 个在售有货商品；修复了停售/不存在商品仍会返回推荐的问题；由 [MerchantChatService.java](../src/main/java/com/coursewise/shopping/agent/MerchantChatService.java) 调用。
- **接入登记与自测（#14331）**
  - 更新 [docker-compose.yml](../deploy/docker-compose.yml) 与 [.gitignore](../.gitignore)，新增 [deploy/.env.example](../deploy/.env.example)、[agent_self_test.py](../scripts/agent_self_test.py) 与 [平台商家接入登记表与自测清单.md](平台商家接入登记表与自测清单.md)。

## 改造前后对比

- [改造前截图](截图/改造前)（基线 `projectDb`）：列表无「按热度排序」且不显示浏览量；卖家后台表格无「浏览量」列；智能体咨询在售商品只按库存排序，且咨询已手动下架商品时仍错误返回 3 个商品 id。
- [改造后截图](截图/改造后)（版本 `projectDd`）：同一组演示商品下，列表支持默认/按热度切换，详情页与卖家后台均准确展示浏览量；智能体咨询优先返回高热度同类别商品，咨询已下架商品返回 `products: []`；分阶段自测脚本实测通过。

## 验证记录

- [Java 集成测试日志](测试记录/Java集成测试.log)：11 个测试类共 **122** 条用例全部通过（既有 113 条 + 新增 9 条专项：`ProductHeatAndRecommendationIntegrationTest` 6 条、`ProductViewSchemaUpgradeTest` 1 条、`AgentRegistrationSelfTestIntegrationTest` 2 条），0 失败、0 错误、0 跳过。
- [本地智能体接入分阶段自测日志](测试记录/智能体接入分阶段自测.log) 与 [本地自测报告](测试记录/智能体接入自测报告.json)：本地包验证了阶段 1（发现文档与 Feed）、阶段 3（结算下单全链路）、阶段 4（答疑与推荐）及仓库明文密钥扫描（0 泄露），阶段 2（`/carts`）待开发 C 合入后测通。
- [云端公网接入自测日志](测试记录/云端公网接入自测.log) 与 [云端公网自测报告](测试记录/云端公网自测报告.json)：在阿里云部署实例（`http://101.37.194.71:3000`）通过 `openssl rand -hex 24` 完成随机 Bearer Key 轮换并重启服务（验证旧临时 Key 返回 `401`，新随机 Key `35ae****c2ae` 返回 `200`），实测通过公网阶段 1、阶段 3（真实生成订单 `id=1`）、阶段 4（`Qwen/Qwen2.5-7B-Instruct` 问答与热度推荐）及 126 个文件密钥扫描（0 泄露）；阶段 2（`/carts`）待开发 C 合入并部署后验证。
- [热度与推荐接口前后对照](测试记录/热度与推荐接口前后对照.json)：记录同批商品在改前/改后同一请求下的接口返回差异，包括同一登录客户连开 3 次详情浏览量保持不变的实测结果。

测试源码位于 [`src/test/java/com/coursewise/shopping`](../src/test/java/com/coursewise/shopping)。
