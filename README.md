# 在线购物系统

Java 17 + Spring Boot 3.4 + Spring Data JPA + SQLite，前端为原生 HTML / CSS / JavaScript。系统覆盖买家购物全链路（浏览、收藏、购物车、下单、支付、物流、售后）与卖家经营后台（商品、类别、订单、客户、售后）。

## 功能概览

**买家端**

- 商品列表：二级类别筛选、名称/描述搜索、分页。
- 商品详情：多图、富文本描述与内嵌图片；在售可下单，售罄或下架不可见。
- 客户注册 / 登录 / 退出：会话为 HttpOnly Cookie `customer_session`，与卖家会话互相独立。
- 收货地址簿：新增、编辑、设默认、删除。
- 收藏与购物车：收藏幂等，购物车可改数量、删除、勾选下单。
- 提交订单：从勾选购物车项生成订单，下单前可预览金额与逐商品缺货结果。
- 支付：四种渠道（银行卡、信用卡、支付宝、微信），模拟支付成功/失败，重复提交幂等。
- 确认收货与物流查询：物流轨迹为模拟数据（已发货 / 运输中 / 已签收）。
- 取消订单：发货前客户可自行取消，已付款段原路退款。
- 售后：按订单明细申请（仅退款 / 退货退款 / 换货），可上传凭证图片，可自行撤销。

**卖家端**

- 登录、修改密码：密码以 SCrypt 哈希存储，旧 `scrypt:<salt>:<hex>` 格式仍可校验。
- 商品管理：发布（0～9 张 JPG/PNG 图片）、编辑内容、调库存、手动下架、查看下架商品。
- 库存调零自动转「售罄下架」，补货后自动恢复在售；手动下架无重新上架路径。
- 版本号（`version`）校验，避免陈旧编辑覆盖他人修改。
- 两级类别维护：类别被商品引用时禁止直接删除。
- 订单处理：按商品或按客户查询订单、单步推进状态、取消订单（回补库存并原路退款）。
- 客户档案：查看客户列表与单个客户的购买历史。
- 售后处理：仅退款、退货退款（收到退货）、换货完成。

## 订单状态机

```
客户下单 placed → 待支付 pending_payment → 已支付 paid → 商家确认 confirmed
→ 备货完成 packed → 开始发货 shipped → 交易完成 completed（终态）

任意可取消状态 → 已取消 cancelled（终态）
```

- 客户可取消：`placed` / `pending_payment` / `paid` / `confirmed` / `packed`；未付款段无退款，已付款段原路退款。
- 卖家可取消：除 `completed` 外的全部状态。
- 卖家只能推进 `paid` → `confirmed` → `packed` → `shipped`，一次一格，跳过或回退返回 409。
- 推进到「开始发货」时物流单号必填，物流公司选填（默认顺丰）。
- 客户确认收货：`shipped` → `completed`，终态不可逆，重复提交幂等。
- 系统唯一超时机制：下单起 24h 未支付自动取消并回补库存（周期扫描，默认每 60 秒）。

> 迭代 1~3 的「购买意向 + 冻结 + 交易」流程已整体废弃。相关旧接口（`/api/product`、`/api/intents`、`/api/admin/freeze`、`/api/admin/trade/**` 等）统一返回 `410 Gone`，请使用新版商品与订单接口。

## 运行与测试

需要 JDK 17；Maven 无需单独安装，项目自带 Wrapper。

```powershell
.\mvnw.cmd test
.\mvnw.cmd spring-boot:run
```

- 买家页面：<http://localhost:3000/>
- 卖家后台：<http://localhost:3000/admin.html>（未登录跳转登录页）
- 初始卖家账号 `admin`，默认密码 `admin1234`；可在首次初始化时通过环境变量 `DEFAULT_SELLER_PASSWORD` 覆盖。

打包与运行：

```powershell
.\mvnw.cmd package
java -jar target\shopping-system-1.0.0.jar
```

测试位于 `src/test/java`，覆盖售后、库存调整、智能体发现/feed、商家问答、配置接线、结算下单及旧数据库升级。本次全量执行 113 项测试，全部通过。

## 智能体结算接口（开发 B，第 6 次迭代）

在 `projectDa` 的发现文档、feed 和 Bearer 鉴权基础上，新增 #14326～#14329 的结算闭环：

| 方法 | 路径 | 成功响应 |
| --- | --- | --- |
| POST | `/checkout_sessions` | 201，创建 `in_progress` 会话 |
| GET | `/checkout_sessions/{id}` | 200，完整会话状态 |
| POST | `/checkout_sessions/{id}` | 200，更新商品/买家并重算金额 |
| POST | `/checkout_sessions/{id}/complete` | 200，生成订单，转 `completed` |
| POST | `/checkout_sessions/{id}/cancel` | 200，转 `canceled` |

所有接口要求 `Authorization: Bearer <key>` 和 `API-Version: 2026-11-19`；所有 POST 还要求 `Idempotency-Key`。在本地私有配置或环境变量 `SHOP_AGENT_API_KEY` 中配置调用密钥即可，结算接口无需大模型密钥。

创建、更新、取消会话均不扣库存，只有完成下单才在同一事务内扣库存、创建普通订单并完成会话。重复同键请求重放原响应并带 `Idempotent-Replayed: true`；更换键再次完成同一会话返回 409 与原订单。会话及幂等记录持久化到 SQLite。

订单按 `buyer.email` 关联客户；未知邮箱自动建立不能登录的待认领客户。客户注册时填写同一邮箱，即可认领并查看、支付、跟踪原订单。注册页已增加可选邮箱，旧注册调用保持兼容。

详细字段、请求示例、错误与验收说明见 [开发 B 工作汇报](文档/开发B/第6次迭代-开发B-工作汇报.md)。专项测试：`./mvnw.cmd -Dtest=AgentCheckoutIntegrationTest,AgentCheckoutSchemaUpgradeTest test`。

## Docker 部署

```powershell
.\mvnw.cmd package
docker build -t shopping-system:1.0.0 -f deploy/Dockerfile .
docker compose -f deploy/docker-compose.yml up -d
```

镜像只拷贝 `target/shopping-system-1.0.0.jar`，数据库与上传图片分别挂载到 `shopping-data`、`shopping-uploads` 两个卷；容器内监听 `0.0.0.0:3000`，并内置健康检查。

## 配置

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| SHOP_HOST | 127.0.0.1 | 监听地址（容器内为 0.0.0.0） |
| SHOP_PORT | 3000 | 监听端口 |
| SHOP_DB_FILE | ./data/shop.db | SQLite 数据库文件 |
| SHOP_UPLOAD_DIR | ./uploads | 商品图、描述插图、售后凭证 |
| SHOP_DATA_FILE | ./data.json | 旧版 JSON 数据来源（仅首次迁移读取） |
| DEFAULT_SELLER_PASSWORD | admin1234 | 首次创建卖家账号时的密码 |

其他可调项（`application.properties` 中的默认值）：

| 配置项 | 默认值 | 说明 |
| --- | --- | --- |
| `shopping.payment.timeout-minutes` | 1440 | 未支付自动取消窗口（分钟） |
| `shopping.payment.timeout-scan-interval-ms` | 60000 | 超时扫描周期 |
| `shopping.payment.timeout-scan-initial-delay-ms` | 20000 | 首次扫描延迟 |
| `spring.servlet.multipart.max-file-size` | 5MB | 单个上传文件大小上限 |

## 数据与持久化

- 表结构由实体类自动创建/补字段（`ddl-auto=update`），无需手写建表 SQL；首次启动会自动创建数据库文件与上传目录。
- 数据库与上传图片共同构成持久化数据；两个目录都在部署时通过卷保存。
- 卖家与客户会话均保存在内存中，服务重启后需重新登录。
- 一次性迁移：数据库为空且 `data.json` 存在时，自动导入卖家账号（密码哈希原样搬运）与全部商品，并保留原商品 id。V2.0 不导入旧匿名意向，既有库中的旧记录保留但不展示。
- 启动时会把历史商品状态归一为新模型：`sold` 或库存 ≤ 0 视为「售罄下架」，其余转为「在售」，并递增版本号。

## 目录结构

```
src/main/java/com/coursewise/shopping/
  ShoppingApplication.java    启动入口，提前创建数据库与上传目录
  ShoppingController.java     页面路由、卖家认证、旧接口 410 边界
  ShoppingService.java        卖家认证、会话与密码
  DataMigrationRunner.java    旧 data.json 一次性迁移
  catalog/                    商品与类别
  customer/                   客户注册登录、卖家端客户档案
  address/                    收货地址簿
  order/                      收藏、购物车、订单、支付、物流、超时任务
  seller/                     卖家订单处理
  aftersale/                  售后服务
  domain/ repository/         实体、枚举与仓储
public/                       前端页面与脚本
deploy/                       Dockerfile 与 docker-compose
src/test/java/                集成测试
```
