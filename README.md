# 在线购物系统（第二组）

一个基于 **Java 17 + Spring Boot 3.4.5 + SQLite** 实现的**单卖家在线商城**。系统包含完整的买家端与卖家后台网页、商品与分类管理、购物车、下单支付、物流模拟、售后退换、买家账户体系，并额外向外部平台智能体开放了协议化的商品发现、购物车、结算与商家答疑能力。

---

## 1. 系统功能

### 1.1 买家端（网页）

| 页面 | 功能 |
| --- | --- |
| `index.html` | 商品浏览、搜索、排序（默认 / 最新 / 价格 / 按热度）、加入购物车、收藏、查看商品详情与【最近浏览】 |
| `cart.html` | 购物车增删改、结算下单 |
| `orders.html` | 我的订单：查看详情、支付、取消、修改收货地址、确认收货、查看物流、申请售后 |
| `payment.html` | 模拟支付通道（可选支付方式，订单支付） |
| `logistics.html` | 物流轨迹模拟查询 |
| `after-sales.html` | 申请售后（仅退款 / 退货退款 / 换货）、上传凭证图片、取消售后申请、查看处理进度 |
| `favorites.html` | 收藏夹 |
| `addresses.html` | 收货地址管理：新增、编辑、设为默认、删除 |
| `customer-login.html` / `customer-purchases.html` | 买家注册 / 登录（邮箱密码或手机号验证码）、登录后查看订单 |

### 1.2 卖家后台（网页）

| 页面 | 功能 |
| --- | --- |
| `login.html` / `admin.html` | 卖家登录与后台首页（`admin` / 默认密码 `admin1234`） |
| `admin.html` + `admin.js` | 商品管理：发布商品（含多图、富文本描述、分类、价格、库存）、编辑、上下架、调整库存、查看已下架商品；分类管理（新增 / 修改 / 删除） |
| `seller-orders.html` | 订单管理：查看订单、推进状态（确认 → 备货 → 发货并填物流单号）、取消订单 |
| `seller-after-sales.html` | 售后处理：审核（同意退款 / 同意退货 / 换货）、确认收到退货、完成结算 |
| `customers.html` | 客户名录：查看客户列表与客户订单 |

### 1.3 订单状态机

订单为「七状态顺序推进 + 一个独立终态」：

```
客户下单(placed) → 待支付(pendingPayment) → 已支付(paid) → 商家确认(confirmed)
        → 备货完成(packed) → 开始发货(shipped) → 交易完成(completed)
```

- 取消规则：`placed` / `pendingPayment` 买家可取消（无退款）；`paid` / `confirmed` / `packed` 买家可取消（原路退款）；卖家可在除终态外取消。
- 超时规则：下单后 24 小时未支付，系统自动取消（定时任务 `PaymentTimeoutJob`）。
- 物流为模拟轨迹（`LogisticsSimulator`），发货时由卖家填写物流公司与单号。

### 1.4 售后流程

- 买家在订单上发起售后，类型：`仅退款`、`退货退款`、`换货`（`AfterSaleRequest.Resolution`）。
- 买家可上传凭证图片（多图），卖家可查看图片。
- 状态：`待处理(pending)` → `已完成(completed)`，或买家取消 / 关闭（`closed`）。
- 同一订单行在待处理期间的并发申请有唯一约束与槽位（`pending_slot`）保护，避免重复提交。

### 1.5 买家账户

- 邮箱 + 密码注册 / 登录；
- 手机号 + 6 位验证码登录（`POST /api/customer/login-code` 下发验证码，5 分钟内一次性有效，响应带 `devCode` 便于课程演示 / 自测）；
- 下单时买家手机号用于匹配客户（`buyer.phone` 必填），兼容历史邮箱认领。

### 1.6 对外智能体能力（平台接入）

面向课程「智能体接入」需求，额外开放协议化能力（详见第 7 节）：协议发现文档、商品 Feed、协议购物车、结算会话、商家智能体答疑与最近浏览记录。

---

## 2. 技术栈

| 部分 | 选型 |
| --- | --- |
| 语言 / 运行时 | Java 17 |
| 框架 | Spring Boot 3.4.5（Web + Data JPA） |
| 数据库 | SQLite（文件数据库，零安装，首次启动自动建表） |
| 持久化 | Hibernate 6 + SQLite 方言（`ddl-auto=update`） |
| 大模型调用 | OpenAI 兼容协议，默认 阿里通义 `Qwen/Qwen2.5-7B-Instruct` @ 硅基流动（用于商家答疑） |
| 前端 | 原生 HTML / CSS / JavaScript（无构建步骤） |
| 测试 | JUnit 5 + Spring Boot Test（集成测试） |

---

## 3. 快速开始

### 3.1 环境要求
- JDK 17+
- 无需安装数据库服务（使用内嵌 SQLite 文件）
- 运行智能体自测脚本需 Python 3.10+

### 3.2 编译与启动（Windows PowerShell）

```powershell
.\mvnw.cmd package
java -jar target\shopping-system-1.0.0.jar
```

Linux / macOS：

```bash
./mvnw package
java -jar target/shopping-system-1.0.0.jar
```

开发期也可直接运行：

```powershell
.\mvnw.cmd -o spring-boot:run
```

默认监听 `http://127.0.0.1:3000`，首次启动会自动创建数据库目录、建表并生成初始卖家账号。

### 3.3 默认入口

| 入口 | 地址 | 说明 |
| --- | --- | --- |
| 买家端首页 | <http://127.0.0.1:3000/> | 商品浏览、购物车、下单 |
| 卖家后台 | <http://127.0.0.1:3000/admin.html> | 初始账号 `admin`，默认密码 `admin1234`（可由 `DEFAULT_SELLER_PASSWORD` 覆盖） |
| 智能体发现文档 | <http://127.0.0.1:3000/.well-known/acp.json> | 公开，无需鉴权 |

---

## 4. 商品与数据模型

- **商品（product）**：名称、分类、价格（以「分」为单位的整数，如 `189900` 表示 ¥1899.00）、库存、状态（在售 / 下架）、描述文本、多图（`images_json`）、创建时间等。
- **分类（category）**：树形结构（父分类 + 子分类），商品归属叶子分类。
- **客户（customer）**：用户名 / 手机号 / 邮箱、密码（加密存储）。
- **收货地址（address）**：收货人、手机号、详细地址、是否默认。
- **收藏（favorite）**、**购物车项（cart_item）**、**浏览去重（product_view_dedup，用于热度统计与最近浏览）**。
- **订单（orders）/ 订单行（order_item）**：快照商品名、价格、数量、收货地址快照、状态、支付信息、物流信息。
- **售后（after_sale_request）/ 结算（after_sale_settlement）**：类型、原因、凭证图、状态、退款金额。

> 金额统一以「**分（cent）**」为单位的整数存储与传输。

---

## 5. 主要接口一览（网页端使用）

### 5.1 商品与分类
| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/products` | 商品列表（支持搜索、分页、排序） |
| GET | `/api/products/{id}` | 商品详情 |
| GET | `/api/categories` | 分类树 |
| POST | `/api/products` | 卖家发布商品（multipart，含图片） |
| PUT | `/api/admin/products/{id}/content` | 编辑商品内容与图片 |
| PATCH | `/api/admin/products/{id}` | 编辑商品基础信息 |
| PATCH | `/api/admin/products/{id}/stock` | 调整库存 |
| POST | `/api/admin/products/{id}/withdraw` | 下架商品 |
| GET | `/api/admin/products`、`/api/admin/products/offline` | 卖家查看全部 / 下架商品 |
| 分类管理 | `/api/admin/categories`（GET/POST/PATCH/DELETE） | 卖家分类增删改 |

### 5.2 购物车、收藏与地址
| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET/POST/PATCH/DELETE | `/api/cart`、`/api/cart/{id}` | 购物车增删改查 |
| POST | `/api/orders/preview` | 下单前预览（金额、运费等） |
| GET/POST/DELETE | `/api/favorites`、`/api/favorites/{productId}` | 收藏夹 |
| GET | `/api/cart/marks/{productId}` | 商品在购物车中的标记状态 |
| GET/POST/PATCH/DELETE | `/api/addresses`、`/api/addresses/{id}` | 地址管理（`POST /{id}/default` 设默认） |

### 5.3 订单与物流
| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/orders` | 提交订单（201） |
| GET | `/api/orders`、`/api/orders/{id}` | 我的订单列表 / 详情 |
| POST | `/api/orders/{id}/cancel` | 取消订单 |
| GET | `/api/orders/{id}/payment`、`POST /api/orders/{id}/pay` | 查看支付信息 / 发起支付 |
| POST | `/api/orders/{id}/address` | 修改收货地址（仅发货前，≤200 字或指定地址） |
| POST | `/api/orders/{id}/confirm` | 确认收货 |
| GET | `/api/orders/{id}/logistics` | 物流轨迹 |
| GET/POST | `/api/admin/orders`、`/api/admin/orders/{id}/advance`、`/api/admin/orders/{id}/cancel` | 卖家订单管理 |

### 5.4 售后
| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/aftersales`（multipart） | 买家申请售后（上传凭证） |
| GET | `/api/aftersales` | 买家查看自己的售后 |
| POST | `/api/aftersales/{id}/cancel` | 买家取消申请 |
| GET | `/api/admin/aftersales` | 卖家查看售后列表 |
| POST | `/api/admin/aftersales/{id}/refund` | 卖家同意退款 |
| POST | `/api/admin/aftersales/{id}/receive-return` | 卖家确认收到退货 |
| POST | `/api/admin/aftersales/{id}/complete` | 卖家完成结算 |
| GET | `/api/aftersales/{id}/images/{index}`、`/api/admin/aftersales/{id}/images/{index}` | 查看凭证图 |

### 5.5 买家账户与卖家认证
| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/customer/register`、`/api/customer/login` | 注册 / 邮箱密码登录 |
| POST | `/api/customer/login-code`、`/api/customer/login-by-phone` | 手机验证码登录 |
| GET | `/api/customer/me`、`POST /api/customer/logout` | 当前买家 / 退出 |
| GET | `/api/customer/orders` | 买家订单 |
| POST | `/api/auth/login`、`/api/auth/logout`、`GET /api/auth/session`、`POST /api/auth/password` | 卖家认证（`seller_session` Cookie） |
| GET | `/api/admin/customers`、`/api/admin/customers/{id}/orders` | 卖家查看客户与订单 |
| GET | `/uploads/{filename}` | 商品图 / 售后凭证读取（文件名白名单校验） |

---

## 6. 运行配置（环境变量）

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `SHOP_HOST` | `127.0.0.1` | 监听地址（容器内可设 `0.0.0.0`） |
| `SHOP_PORT` | `3000` | 监听端口 |
| `SHOP_DB_FILE` | `./data/shop.db` | SQLite 数据库文件路径（父目录启动时自动创建） |
| `SHOP_UPLOAD_DIR` | `./uploads` | 商品图片与售后凭证目录 |
| `SHOP_DATA_FILE` | `./data.json` | 旧版 JSON 迁移数据来源（库为空时导入） |
| `DEFAULT_SELLER_PASSWORD` | `admin1234` | 首次创建卖家账号的初始密码 |
| `SHOP_AGENT_BASE_URL` | 空（按请求推导） | 对外公网基地址，供发现文档渲染接口 URL |
| `SHOP_AGENT_API_KEY` | 空 | 平台调用智能体接口的 Bearer Key（严禁明文入库） |
| `SHOP_LLM_BASE_URL` | `https://api.siliconflow.cn/v1` | 大模型服务地址（OpenAI 兼容） |
| `SHOP_LLM_MODEL` | `Qwen/Qwen2.5-7B-Instruct` | 商家答疑模型名称 |
| `SHOP_LLM_API_KEY` | 空（自动降级检索问答） | 大模型 API Key（严禁明文入库） |

本地密钥文件：复制 `src/main/resources/application-local.properties.example` 为 `application-local.properties` 并填写真实 Key；该文件已被 `.gitignore` 忽略，仓库不内置任何真实凭证。

---

## 7. 商家智能体与平台接入

> 这是系统的一项可选对外开放能力，不影响上述网页端业务；未配置 API Key / 大模型 Key 时对应功能自动降级。

### 7.1 协议约定

- 版本常量：`API-Version: 2026-11-19`（发现文档外均需校验）
- 鉴权：`Authorization: Bearer <key>`（`SHOP_AGENT_API_KEY`）
- 幂等：`POST` 写接口需 `Idempotency-Key`，同键重放返回原响应并带 `Idempotent-Replayed: true`
- 发现文档 `GET /.well-known/acp.json` 公开、无需鉴权

### 7.2 关键端点

| 能力 | 方法 | 路径 |
| --- | --- | --- |
| 发现文档 | GET | `/.well-known/acp.json` |
| 商品 Feed | GET | `/api/agent/feed`（分页 `page` / `size`） |
| 协议购物车 | POST/GET/PUT | `/carts`、`/carts/{id}`、`/carts/{id}/cancel` |
| 结算会话 | POST/GET | `/checkout_sessions`、`/checkout_sessions/{id}`、`/complete`、`/cancel` |
| 商家答疑 | POST | `/api/agent/chat` |
| 最近浏览 | GET | `/api/agent/recent-views` |

### 7.3 商家答疑（两阶段流水线）

`POST /api/agent/chat` 请求体：

```json
{
  "session_id": "s-123",
  "question": "这款保温杯保冷多久？",
  "context": {
    "product_id": "8",
    "history": [
      { "role": "user", "content": "..." },
      { "role": "assistant", "content": "..." }
    ]
  }
}
```

- `session_id`、`question` 必填；`context.product_id`、`context.history` 可选；不传 `product_id` 即「整店提问」。
- **阶段 1 QuestionAnalyzer**：把问题解析成结构化 JSON（意图、子问题、是否需商品事实、是否需售后政策、未知字段等），超时 3s，失败则回退规则分析。
- **阶段 2 AnswerComposer**：基于装配的证据（商品事实 / 售后政策 / 定制口径）生成回答，超时 6s；结果经后置校验（防编造商品、防虚构价格与规格）。
- 两阶段合计在 10s 总预算内；响应含 `answer`、`products`、`analysis`。
- 未配置大模型 Key 时自动降级为基于系统商品数据的内置检索式回答，不编造事实。

---

## 8. 测试与自测

### 8.1 集成测试

```powershell
.\mvnw.cmd test
```

覆盖：商品分类与库存、订单与支付、售后流程、智能体发现与 Feed、购物车、结算会话与幂等、商家答疑（含两阶段调用与回退）、商品热度与推荐、Schema 升级等。

### 8.2 智能体分阶段自测脚本

需先启动服务并设置 `SHOP_AGENT_API_KEY`：

```powershell
$env:SHOP_AGENT_API_KEY = "你的-Bearer-Key"
python scripts/agent_self_test.py --base-url http://127.0.0.1:3000 --secret-scan . --print-registration
```

| 参数 | 说明 |
| --- | --- |
| `--base-url` | 被测服务地址（必填） |
| `--api-key` | Bearer Key（默认读 `SHOP_AGENT_API_KEY`） |
| `--stages` | 执行的阶段列表，默认 `1,2,3,4` |
| `--buyer-email` | 阶段 2/3 使用的买家邮箱 |
| `--read-only` | 只读模式：跳过会真实下单和扣减库存的步骤 |
| `--secret-scan` | 扫描仓库是否存在明文 API Key |
| `--print-registration` | 输出平台「商家接入」登记字段表 |
| `--output-json` | 将结构化结果写入指定 JSON 文件 |

---

## 9. 项目结构

```
se-course-project-repo/
├── pom.xml                       # Maven 构建（Spring Boot 3.4.5 / Java 17）
├── mvnw / mvnw.cmd               # Maven Wrapper
├── README.md
├── deploy/                       # 部署相关
├── public/                       # 前端静态页面（原生 HTML/CSS/JS）
│   ├── index.html                # 买家首页 / 商品浏览
│   ├── cart.html / orders.html / payment.html / logistics.html
│   ├── favorites.html / addresses.html / after-sales.html
│   ├── customer-login.html / customer-purchases.html
│   ├── register.html                              # 买家注册
│   ├── login.html / admin.html / admin.js          # 卖家后台
│   ├── seller-orders.html / seller-after-sales.html
│   └── customers.html / customers.js
├── scripts/
│   └── agent_self_test.py        # 平台接入分阶段自测脚本
├── src/main/resources/
│   ├── application.properties                 # 主配置（环境变量占位）
│   └── application-local.properties.example   # 本地密钥模板
└── src/main/java/com/coursewise/shopping/
    ├── ShoppingApplication.java   # 入口：启动前创建 DB / 上传目录
    ├── catalog/                   # 商品、分类、图片、热度与浏览去重
    ├── order/                     # 订单、支付、收货地址、物流模拟
    ├── aftersale/                 # 售后申请与结算
    ├── customer/                  # 买家账号、验证码登录、客户名录
    ├── seller/                    # 卖家订单管理
    ├── agent/                     # 对外智能体：发现/Feed/购物车/结算/答疑/鉴权/幂等
    ├── domain/                    # JPA 实体与枚举
    ├── repository/                # JPA 仓储
    └── ...                        # 数据迁移、通用工具
```

---

## 10. 数据目录与安全

- 数据库文件 `./data/shop.db`、图片目录 `./uploads` 均可用环境变量改写；启动时若目录不存在会自动创建。
- `data/`、`uploads/`、`application-local.properties` 已列入 `.gitignore`，不会随代码提交。
- 仓库**不内置任何真实密钥**，API Key / 大模型 Key 只能通过本地配置文件或环境变量注入。
- 卖家后台依赖 `seller_session` Cookie 鉴权；图片接口对文件名做白名单校验，防止路径穿越。
- 金额以「分」为单位的整数传输；订单地址、商品信息在下单时做快照，避免后续变更影响历史订单。
