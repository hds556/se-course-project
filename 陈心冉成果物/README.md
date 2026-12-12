# 第六次迭代工作成果 · 陈心冉（开发 C：协议购物车与最近浏览）

本分支 `projectDc` 以 `projectDd`（A/B/D 已合入的代码基线）为基础，完成智能体接入迭代分工文档中 C 负责的五项需求：#14322 创建购物车、#14323 检索购物车、#14324 更新购物车、#14325 取消购物车、#14343 最近浏览记录。

## 本次完成的需求

| 需求 | 实现内容 |
| --- | --- |
| #14322 创建购物车 | `POST /carts`，201 创建 `active` 购物车，返回完整状态与 `links`；`Idempotency-Key` 同键重放原响应并带 `Idempotent-Replayed: true`，指纹不同返回 409。全程不预占、不扣减库存（BR-02）。 |
| #14323 检索购物车 | `GET /carts/{id}`，200 返回完整快照；不存在或已取消返回 404 / `CART_NOT_FOUND`。 |
| #14324 更新购物车 | `PUT /carts/{id}`，全量替换 `line_items` 并按商品重新定价，买家字段按对象合并；已下架商品置灰保留（`available=false`），不占库存。 |
| #14325 取消购物车 | `POST /carts/{id}/cancel`，200 转 `canceled`（软删除）；取消后任何检索/更新均 404。 |
| #14343 最近浏览记录 | `GET /api/agent/recent-views?email=&limit=`，按买家邮箱列出最近浏览过的商品，最近优先；复用开发 D 的浏览去重表与商品 Feed 视图，不新增表、不重复计数。 |

## 我做的改动

- **协议购物车 4 端点**
  - 实体与仓储：[CartSessionEntity.java](../src/main/java/com/coursewise/shopping/agent/CartSessionEntity.java) / [CartSessionRepository.java](../src/main/java/com/coursewise/shopping/agent/CartSessionRepository.java) 持久化完整购物车快照；[CartReplayEntity.java](../src/main/java/com/coursewise/shopping/agent/CartReplayEntity.java) / [CartReplayRepository.java](../src/main/java/com/coursewise/shopping/agent/CartReplayRepository.java) 持久化幂等重放记录（重启后仍可重放）。
  - 服务与接口：[CartService.java](../src/main/java/com/coursewise/shopping/agent/CartService.java) 沿用 B 的「同事务幂等重放 + 写锁串行」写法，购物车只校验商品存在、不扣库存；[CartController.java](../src/main/java/com/coursewise/shopping/agent/CartController.java) 沿用 A 的 Bearer + API-Version 契约，POST 要求 `Idempotency-Key`、PUT 不要求。
  - 异常：[CartException.java](../src/main/java/com/coursewise/shopping/agent/CartException.java) 复用协议四字段错误，幂等误用时返回 409。
- **最近浏览记录（#14343）**
  - [RecentViewsService.java](../src/main/java/com/coursewise/shopping/agent/RecentViewsService.java) / [RecentViewsController.java](../src/main/java/com/coursewise/shopping/agent/RecentViewsController.java)：按规范化邮箱关联客户，从 `product_view_dedup` 按 `last_viewed_at` 倒序取最近浏览，商品视图统一走 `AgentProductFeed.view`（BR-78 商品唯一事实来源），下架/售罄商品过滤。
  - 对 [ProductViewDedupRepository.java](../src/main/java/com/coursewise/shopping/catalog/ProductViewDedupRepository.java) 仅新增一个只读派生查询方法，不改动 D 的浏览量统计逻辑。
- **发现文档无需改动**：`AgentDiscoveryController` 已由 A 预留 `carts` 的四个地址（create/retrieve/update/cancel），C 实现与声明完全一致；`carts` 能力标签此前即在 `capabilities.services` 中声明。

## 接口一览（阶段 2）

所有接口要求 `Authorization: Bearer <key>` 与 `API-Version: 2026-11-19`；两个 POST 还要求 `Idempotency-Key`（UUID v4，≤255 字符）。

| 方法 | 路径 | 成功响应 | 幂等键 |
| --- | --- | --- | --- |
| POST | `/carts` | 201，创建 `active` 购物车 | 必需 |
| GET | `/carts/{id}` | 200，完整购物车状态 | 无 |
| PUT | `/carts/{id}` | 200，全量更新后状态 | 不需 |
| POST | `/carts/{id}/cancel` | 200，转 `canceled` | 必需 |
| GET | `/api/agent/recent-views` | 200，最近浏览商品列表 | 无 |

创建请求示例：

```json
{
  "currency": "CNY",
  "buyer": { "email": "buyer@example.com", "name": "测试客户" },
  "line_items": [ { "id": "12", "quantity": 2 } ]
}
```
