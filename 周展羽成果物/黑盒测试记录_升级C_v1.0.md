# 升级C 黑盒测试记录（第五次迭代）V1.0

| 项目 | 内容 |
|---|---|
| 被测 | projectc4 分支（fe989fd）本地构建 |
| 环境 | http://127.0.0.1:3000，全新 SQLite 库 |
| 执行 | Python 3.13 标准库 urllib 逐条发请求 |
| 结果 | **PASS 61 / FAIL 0 / 共 61** |

| 编号 | 结果 | 说明 |
|---|---|---|
| C5-B-01 | PASS | seller login=200 session=200 |
| C5-B-02 | PASS | A register=201 login=200 me=200 |
| C5-B-03 | PASS | B register=201 login=200 me=200 |
| C5-B-04 | PASS | no-session /api/addresses -> 401 |
| C5-B-05 | PASS | publish codes=[201, 201, 201, 201, 201] |
| C5-B-06 | PASS | no-price publish -> 400 |
| C5-B-07 | PASS | zero->offline=True, restock->recovered=True, detail=200 |
| C5-B-08 | PASS | withdraw=200, offline after withdraw=True, still offline after stock10=True, buyer404=True |
| C5-B-09 | PASS | reg place auto-in-book: 4 items=4, exactly one default: [41] |
| C5-B-10 | PASS | switch default -> [45] |
| C5-B-11 | PASS | delete default A3 -> falls to recent remaining A2: [44] |
| C5-B-14 | PASS | preview 200, default address auto-filled (A2 is default here) |
| C5-B-15 | PASS | submit=201 order=48, 2 details, status placed |
| C5-B-16 | PASS | P1 stock 5->4 |
| C5-B-17 | PASS | cart empty after submit (0 left) |
| C5-B-19 | PASS | order address snapshot = A1 text |
| C5-B-21 | PASS | payment options, 4 channels present |
| C5-B-22 | PASS | start payment -> pending_payment |
| C5-B-23 | PASS | pay fail -> stays pending |
| C5-B-24 | PASS | pay success -> paid, channel=alipay |
| C5-B-25 | PASS | repeat pay -> 200 (idempotent/rejected), order stays paid with single channel |
| C5-B-26 | PASS | weixin/bank_card/credit_card all paid & channel recorded |
| C5-B-27 | PASS | seller advance unpaid order -> 409 |
| C5-B-28 | PASS | unpaid cancel -> cancelled, stock 4->5, refund receipt refunded=False |
| C5-B-29 | PASS | paid cancel -> cancelled, refund receipt refunded=True/channel recorded, stock 4->5 |
| C5-B-30 | PASS | repeat cancel -> 409 (no double refund) |
| C5-B-32 | PASS | skip=400, back=409 both rejected |
| C5-B-33a | PASS | paid -> confirmed |
| C5-B-33b | PASS | confirmed -> stocked |
| C5-B-34 | PASS | ship without trackingNo rejected -> 400 |
| C5-B-35 | PASS | ship with trackingNo -> shipped, SF123456789 recorded |
| C5-B-31 | PASS | customer cancel shipped -> 409 |
| C5-B-40 | PASS | shipped logistics ok (200); not-shipped returns issued=false (design-consistent) |
| C5-B-39 | PASS | B access A order/logistics -> 404/404 (404/404) |
| C5-B-36 | PASS | confirm receipt -> completed |
| C5-B-36b | PASS | repeat confirm idempotent, still completed |
| C5-B-37 | PASS | seller advance/cancel completed -> 409/409 |
| C5-B-38 | PASS | seller filter by product & customer contain O1 |
| C5-B-18 | PASS | rename ok=True, order snapshot keeps old name |
| C5-B-41 | PASS | apply 201 pending, order status unchanged |
| C5-B-42 | PASS | apply without title -> 400 |
| C5-B-43 | PASS | apply on paid(not shipped) order -> 409 |
| C5-B-44 | PASS | duplicate pending on same item -> 409 |
| C5-B-45 | PASS | 11 images=400, fake png=400, 2 png ok=201 |
| C5-B-46 | PASS | withdraw -> closed, list shows closed |
| C5-B-46b | PASS | re-apply after withdraw -> 201 (201) |
| C5-B-47 | PASS | refund-only: after-sale completed, order completed, stock 4->4 |
| C5-B-49 | PASS | return(completed order): stock 0->1, order stays completed |
| C5-B-50 | PASS | exchange completed: after-sale done, order unchanged, stock 3->3 |
| C5-B-51 | PASS | closed as process=409; no negotiation fields; B cannot see A after-sales=True |
| C5-B-52 | PASS | stock0 blocked with paid order=409; stock2 ok=200 |
| C5-B-53 | PASS | withdraw blocked with paid order -> 409 |
| C5-B-60 | PASS | seller cancel paid -> cancelled, refund receipt refunded=True |
| C5-B-61 | PASS | seller cancel unpaid -> cancelled, refund receipt refunded=False |
| C5-B-54 | PASS | after shipped, stock0 ok=200, product offline=True |
| C5-B-43b | PASS | 11img=400 fake=400 normal(2img)=201 |
| C5-B-48 | PASS | return(shipped order): stock 0->1, order -> cancelled |
| C5-B-55 | PASS | concurrent results={'B': 201, 'A': 409}, stock=0 (no oversell) |
| C5-B-57 | PASS | list/search/detail 200 |
| C5-B-58 | PASS | favorite/cart basic ops ok |
| C5-B-59 | PASS | DEF-01 fixed: history rows=8 sourced from orders table (terminal orders=7), snapshot names present |
