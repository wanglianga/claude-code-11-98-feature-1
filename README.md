# 晶圆批次派工与开炉执行服务（fab-dispatch）

面向生产调度员、机台操作端、质量人员的派工 / 合炉 / 开炉执行后端。覆盖
**试排 → 确认 → 设备领取 → 开工回执 → 完工回执推进路由** 的完整办理边界，
并处理维护窗、质量冻结 / 炉内暂停 / 处置、人工改排、并发争抢、回执重传、
跨日等候窗口与异常待办。

**本次新增（feature-1）厚度超规晶圆批次的“有限返工授权”闭环**：返工申请 →
工艺工程师授权（可一次预批带中间复测 / 停止条件 / 资源预留的多步计划，也可只批当前一次）
→ 临时路由与机台按授权次数消费 → 每次加工后强制接收新的厚度复测 →
质量员结论“放行 / 继续 / 报废”。硬工艺规则：合格厚度 **90~100**，返工配方仅去除 **3 / 5**，
每批终身最多返工 **2 次**、累计**实际**去除 **≤12**；合格后不得再减薄，预批也不能跳过中间复测。
原订单在返工期间停在 `REWORK_PROCESSING`，全部通过后回到**被中断工序的正确后继**，
失败 / 报废则保留在**质量处置队列**。次数与去除量按批次全寿命累计，重建返工申请不会清零。
详见[第 9 节](#9-厚度超规有限返工feature-1-新增)。

技术栈：**Java 21 字节码 / JDK 25 实测运行、Spring Boot 3.5、Spring JDBC、PostgreSQL 14+（开发实测 18.1）、springdoc-openapi 2.8**。
纯后端 API + 一个零构建的设备模拟单页；OpenAPI 3 文档与 Swagger UI 齐备。

---

## 1. 一分钟启动

### 方式 A：Docker Compose（一键，推荐验收环境）

```bash
docker compose up --build
```

- PostgreSQL 18：容器 `fab-dispatch-db`，宿主机端口 **5433** → 容器 5432
- 应用：<http://localhost:8080>
- 首次启动自动建表（`schema.sql`，幂等）并写入虚构订单 / 路线 / 批次 / 炉管 / 设备 / 账号

> 当前开发容器内没有 docker 守护进程，因此 Compose 文件未在本容器实际构建；
> 已用下方“方式 B”对应用与 PostgreSQL 做了完整真实验证。Dockerfile 为标准
> `maven:3.9-eclipse-temurin-21` 构建 + `eclipse-temurin:21-jre` 运行的多阶段镜像。

### 方式 B：本地直接运行（本工作区的实际验证方式）

工作区已预装 JDK 25、Maven 3.9、PostgreSQL 18。默认配置连接：

```
jdbc:postgresql://127.0.0.1:5432/dispatch98   用户/密码 ccdev/ccdev
```

如库不存在，先建库（当前工作区已建好）：

```bash
PGPASSWORD=ccdev /opt/postgresql-18/bin/psql -h 127.0.0.1 -U ccdev -d ccdev \
  -c 'CREATE DATABASE dispatch98;'
```

启动（二选一）：

```bash
# 1) Maven 开发运行
/opt/maven/bin/mvn spring-boot:run

# 2) 打包后用 JDK 25 运行（已实测）
/opt/maven/bin/mvn -DskipTests package
/opt/jdk-25/bin/java -jar target/fab-dispatch-1.0.0.jar
```

也可用环境变量覆盖数据源：`FAB_DB_URL` / `FAB_DB_USER` / `FAB_DB_PASSWORD`。

启动后：

| 入口 | 地址 |
| --- | --- |
| 设备模拟控制台（同时含调度 / 质量 / 查询页签） | <http://localhost:8080/> |
| Swagger UI | <http://localhost:8080/swagger-ui/index.html> |
| OpenAPI 3 JSON | <http://localhost:8080/v3/api-docs> |

---

## 2. 测试账号

| 角色 | 账号 | 密码 | 权限边界 |
| --- | --- | --- | --- |
| 调度员甲 | `scheduler` | `scheduler123` | 试排、确认、改排、取消、维护窗 |
| 调度员乙（争抢同一炉时段用） | `scheduler2` | `scheduler123` | 同上 |
| 机台操作端 | `operator` | `operator123` | 领取、开工 / 完工回执、维护状态、返工步开工/完工 |
| 质量人员 | `quality` | `quality123` | 冻结、炉内暂停、处置、返工复测接收与放行/继续/报废结论、待办处理 |
| 工艺工程师（本次新增） | `engineer` | `engineer123` | 厚度返工授权（预批计划 / 单次）、撤销尚未开工的返工步骤 |
| 管理员 | `admin` | `admin123` | 全部接口 + 建炉管等主数据 |

登录：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"scheduler","password":"scheduler123"}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')
echo "$TOKEN"
```

之后请求带 `-H "Authorization: Bearer $TOKEN"`。为方便脚本 / curl，
也支持 `-H "X-Actor-No: ACT-SCHED"` 联调头；无任何登录态访问 `/api/**` 返回 401，
角色不符返回 403。

---

## 3. 题目小样例（已内置为种子数据，可直接复算）

炉管 `F-OX-25`：容量 25 片，配方 `OX20`，每炉 20 分钟。
`LOT-A`、`LOT-B` 各 10 片：

- A：就绪（前序实际结束）`2026-11-27 09:00 +08:00`，允许等候 8 分钟 → 最晚开工 **09:08**
- B：就绪 `09:06`，允许等候 14 分钟 → 最晚开工 **09:20**

### 策略一：IMMEDIATE（立即开不足满载炉）

```bash
curl -s -X POST localhost:8080/api/scheduling/trials \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"furnaceNo":"F-OX-25","lotNos":["LOT-A","LOT-B"],"mode":"IMMEDIATE",
       "asOf":"2026-11-26T08:00:00+08:00"}'
```

结果：炉 1 = A，`09:00→09:20`（剩余余量 8m）；炉 2 = B，`09:20→09:40`（余量 0m）。

### 策略二：WAIT_COMPATIBLE（最早截止内等兼容批合炉）

把 `mode` 换成 `WAIT_COMPATIBLE`：

结果：**一炉 A+B，`09:06→09:26`**，A 剩余余量 2m、B 剩余余量 14m。两种都合规。

若通过 `POST /api/master/lots` 再造一个 **09:09 才就绪** 的 B′（截止仍为 09:20），
候选合炉时刻 09:09 已超过 A 的 09:08 截止，算法不会为凑满载牺牲 A：
A 仍在 09:00 单独开，B′ 排在 09:20 第二炉。端到端脚本含该断言。

---

## 4. 调度与合炉策略（可解释，不追求唯一最优）

试排接口 `POST /api/scheduling/trials` 只计算并留痕（`schedule_trial`），不产生确认炉次。

**入炉资格（全部满足才会排入）**

1. 批次 `dispatch_status=READY`：已确认 / 在炉 / `PAUSED_HELD` / 完成 / 报废均不可再派工；
2. 无未关闭质量单、`quality_state≠FROZEN`；
3. 当前工序有配方，且炉管支持该配方（同配方才能合炉）；
4. 前序已实际完工（首工序豁免；其余必须存在 `COMPLETED` 履历）；
5. 候选开工时刻已就绪：`start ≥ prevActualEndAt`；
6. 不突破最晚实际开工：`start ≤ prevActualEndAt + waitLimitMinutes`；
7. 单批不超炉容、合炉总片数不超容量；
8. 与炉管已确认 / 已领取 / 运行中炉次及 `SCHEDULED/IN_PROGRESS` 维护窗不重叠。

**算法**：每轮取截止最早的批次为锚（EDF），在兼容炉管上求可行开炉点：

- `IMMEDIATE`：炉管 + 锚批次最早可行时刻即开，按截止升序贪心装炉、小批填充余容；
- `WAIT_COMPATIBLE`：把每个兼容批次的就绪时刻作为候选开炉点（超过锚截止的等待点丢弃），
  选择装载晶圆数最多（并列比批数、再比最早时刻）的方案。

每个建议炉次输出：炉管 / 配方 / 计划起止 / 利用率 / 每批就绪、截止、
**已消耗等待分钟数与开工后剩余等待余量 `waitMarginMinutes`**，以及中文 `rationale`
解释锚定、候选比较与余量。排不进的批次进入 `unscheduled`，原因码包括
`QUALITY_FROZEN`、`LOT_PAUSED_IN_FURNACE`、`LOT_ALREADY_CONFIRMED`、
`PREDECESSOR_NOT_DONE`、`RECIPE_UNSUPPORTED`、`LOT_EXCEEDS_CAPACITY`、
`MAINTENANCE_CONFLICT`、`MISSED_DEADLINE`、`OUTSIDE_HORIZON` 等。

---

## 5. 状态机与关键一致性设计

### 批次两条独立状态轴

- 派工状态 `dispatch_status`：
  `READY → CONFIRMED → IN_RUN →（完工推进后 READY 进入下一工序）/ COMPLETED`；
  运行中质量暂停：`IN_RUN → PAUSED_HELD`，处置放行后回 `IN_RUN`，
  返工 / 报废在完工回执时落 `READY(同工序返工)` / `SCRAPPED`。
- 质量状态 `quality_state` + `quality_hold` 单：`OK ↔ FROZEN`，
  与派工状态互不覆盖。

### 炉次状态

`CONFIRMED → CLAIMED → RUNNING → COMPLETED`；
异常 / 人工分支：`RESCHEDULED`（旧炉，指向新炉）、`CANCELLED`、`INVALIDATED`
（资格变化后旧指令被开工复核拒绝）。

### 并发安全（已用真并发验证）

- 确认时统一 **先按 id 排序锁全部批次行，再按 id 排序锁全部炉管行**，避免死锁；
  后到事务在锁释放后读到新状态：批次已是 `CONFIRMED` → `LOT_DOUBLE_BOOKED`，
  同时段炉次已存在 → `FURNACE_SLOT_CONFLICT`；
- 数据库再加底层兜底：`furnace_run_lot` 上的**部分唯一索引**
  `WHERE binding_active`，从存储层杜绝一个批次同时有两个有效炉次绑定；
- 炉管时段重叠在炉管行锁内做区间校验（当前 PG 发行版无 `btree_gist`，
  故未使用排他约束；行锁 + 校验已足够并经过双线程 Barrier 并发实测）；
- 冲突时异常待办通过 `REQUIRES_NEW` 独立事务提交，外层确认回滚不影响留痕。

### “确认 ≠ 开工”“无完工回执不释放设备”

- 确认只生成 `CONFIRMED` 炉次，不写实际开工时间；
- 领取时若该炉管存在其它 `CLAIMED/RUNNING` 炉次，直接 `FURNACE_STILL_OCCUPIED`
  （即使计划结束时间已过，也不会按时间自动腾设备）；
- 占用接口以 `occupiedNow` + `currentRunNo` 表达真实占用；
  只有完工回执成功才把绑定 `binding_active=false` 并释放。

### 回执幂等

`furnace_run.start_receipt_no` / `complete_receipt_no` 为唯一列。
相同回执号重传返回 `200 {duplicate:true,...}` 与首次结果，不重复推进履历 / 路由；
同号用于它炉返回 `RECEIPT_NO_CONFLICT`；异号重复开工 / 完工返回 `409`。

### 确认到开工之间的资格漂移

确认时对“炉管 `qual_version` + 各批 `qual_version/open_hold_count/quality_state`”
计算 SHA-256 `qual_token`。新增 / 变更维护窗、质量冻结 / 暂停 / 处置都会提升对应版本。
开工时先做显式资格校验（给出 `QUALITY_CHANGED` / `MAINTENANCE_CHANGED` 精确原因），
再比对指纹：即使异常已恢复，只要确认后资格发生过变化，也返回 `STALE_INSTRUCTION`，
旧炉次置 `INVALIDATED`、批次释放为 `READY`、写异常待办，必须重新试排确认。

### 履历与返工

批次每次进入工序都新插一行 `lot_history` 并取得独立 `historyNo`。
正常完工推进到下一工序并产生下一行 `ENTERED`；质量结论为 `REWORK` 时不推进 seq，
而是为**同一工序**新建 `attempt_no+1、rework=true` 的履历行——
因此工艺路线中 seq10 与 seq30 即使都叫“氧化”，或同名返工再次进入，
都是不同 `historyNo`，不会被当成原工序的重复回执。

---

## 6. 主要接口速览

| 域 | 方法与路径 | 角色 |
| --- | --- | --- |
| 认证 | `POST /api/auth/login`、`POST /api/auth/logout` | 公开 / 登录 |
| 主数据 | `GET /api/master/furnaces`、`/recipes`、`/equipments` | 登录 |
| | `POST /api/master/orders`、`POST /api/master/lots` | SCHEDULER/ADMIN |
| | `POST /api/master/furnaces` | ADMIN |
| 调度 | `POST /api/scheduling/trials` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/trials/{trialNo}` | 登录 |
| | `POST /api/scheduling/confirmations` | SCHEDULER/ADMIN |
| | `POST /api/scheduling/runs/{runNo}/reschedule`、`/cancel` | SCHEDULER/ADMIN |
| | `GET /api/scheduling/runs`、`/runs/{runNo}` | 登录 |
| 设备 | `POST /api/equipment/runs/{runNo}/claim` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/start` | EQUIPMENT/ADMIN |
| | `POST /api/equipment/runs/{runNo}/complete` | EQUIPMENT/ADMIN |
| 质量 | `POST /api/quality/lots/{lotNo}/freeze`、`.../pause` | QUALITY/ADMIN |
| | `POST /api/quality/holds/{holdNo}/disposition`、`GET /api/quality/holds` | QUALITY/ADMIN / 登录 |
| 厚度返工 | `POST /api/rework/requests`、`POST /api/rework/lots/{lotNo}/requests` | QUALITY/ENGINEER/SCHEDULER/ADMIN |
| | `POST /api/rework/requests/{caseNo}/authorizations`（预批 PLAN / 单次 SINGLE） | ENGINEER/ADMIN |
| | `POST /api/rework/steps/{stepNo}/start`、`.../complete` | EQUIPMENT/ADMIN |
| | `POST /api/rework/steps/{stepNo}/measurements`、`POST /api/rework/retests` | QUALITY/EQUIPMENT/ADMIN |
| | `POST /api/rework/cases/{caseNo}/conclusions`（RELEASE/CONTINUE/SCRAP） | QUALITY/ADMIN |
| | `POST /api/rework/steps/{stepNo}/cancel`、`GET /api/rework/cases/{caseNo}/temp-route` | ENGINEER/ADMIN / 登录 |
| | `GET /api/rework/cases/{caseNo}`、`/api/rework/lots/{lotNo}/ledger` | 登录 |
| | `GET /api/rework/disposition-queue`、`POST .../disposition-queue/{dqNo}/resolve` | 登录 / QUALITY/ADMIN |
| | 质量/设备域别名：`/api/quality/rework-requests`、`/api/quality/retests`、`/api/quality/rework-cases/...`、`/api/quality/disposition-queue`、`/api/equipment/rework-steps/...` | 同上 |
| 维护 | `GET/POST /api/maintenances`、`POST /api/maintenances/{maintNo}/status` | 登录 / 调度 |
| 查询 | `GET /api/lots`、`/api/lots/{lotNo}`、`/api/lots/{lotNo}/history` | 登录 |
| | `GET /api/orders`、`/api/orders/{orderNo}/progress` | 登录 |
| | `GET /api/furnaces/occupancy`、`/api/furnaces/{furnaceNo}/occupancy` | 登录 |
| | `GET /api/todos?status=OPEN|RESOLVED|ALL`、`POST /api/todos/{todoNo}/resolve` | 登录 |
| | `GET /api/dashboard` | 登录 |

请求 / 响应均为 JSON，时间字段使用 ISO-8601 带偏移格式（如 `2026-11-27T23:50:00+08:00`），
跨日窗口按真实时刻计算。

---

## 7. 本地验证方式与真实验证结论

### 一键端到端脚本：`./verify.sh`（基线 64 + 返工 70 = 134 个断言）

先按“方式 B”启动服务（或 `docker compose up --build`），然后直接：

```bash
./verify.sh
# 等价于依次执行：
#   python3 e2e-verify.py       # 派工/开炉基线 64 断言
#   python3 rework-verify.py     # 厚度有限返工 70 断言（本次新增）
```

也可单独运行返工脚本：

```bash
python3 rework-verify.py                 # 默认 http://127.0.0.1:8080
FAB_BASE=http://其它主机:8080 python3 rework-verify.py
```

两个脚本都仅用 Python 标准库、可重复执行（每次用时间戳后缀创建独占数据）。
`rework-verify.py` 覆盖：角色边界 401/403、108 预批两次 5→103/98、单次 5 再批 3→100、
首轮实测 99 立即停止减薄、同一复测重传幂等、相同/异回执的迟到完工消息不重复计数且不推进当前授权、
工程师撤销未开工步且只释放其 HELD 预留、旧消息不推进新授权、失败返工留处置队列且重建申请不清零、
三步计划与超 12 去除预算被拒、放行回正确后继 seq=20。

最近一次实际执行（对最新 `target/fab-dispatch-1.0.0.jar`，JDK 25.0.1，PostgreSQL 18.1）：

```
$ ./verify.sh
服务可用：http://127.0.0.1:8080
断言通过 64，失败 0
ALL E2E CHECKS PASSED        # e2e-verify.py 退出码 0
断言通过 70，失败 0
ALL REWORK CHECKS PASSED     # rework-verify.py 退出码 0；verify.sh 总退出码 0
```

此外还做了两项真实验证：

- **全新空库（等价 docker 首次启动）**：另建空库 `fabfresh`，用 Compose 同款环境变量
  `FAB_DB_URL=jdbc:postgresql://127.0.0.1:5432/fabfresh FAB_DB_USER=ccdev FAB_DB_PASSWORD=ccdev SERVER_PORT=8081`
  启动 jar，`schema.sql` 全量建表 + 两个 Seeder 正常（修复了“特性 Seeder 先建工程师账号导致基础 Seeder 跳过”的顺序问题），
  对 `http://127.0.0.1:8081` 跑 `FAB_BASE=... ./verify.sh` 同样 **64 + 70 全部通过**。
- **嵌套/别名联调**：`{"data":{...}}` 嵌套请求体、`/api/quality/lots/.../rework-requests`、
  `/api/quality/rework-cases/...`、`/api/equipment/rework-steps/...`、`/api/quality/disposition-queue`
  等别名路径均实测可用。

> 说明：当前开发容器内没有 docker 守护进程（`docker` 不可用），因此**未在本容器实际执行 `docker compose build/up`**；
> 但 Dockerfile 为标准 `maven:3.9-eclipse-temurin-21` 构建 + `eclipse-temurin:21-jre` 运行，
> 新增代码不引入任何新依赖/新中间件，且已用“全新空 PostgreSQL 库 + 相同 `FAB_DB_*` 环境变量 + 打包 jar”
> 完整验证了容器启动时会发生的建表、种子与接口流程。

实际观察到的关键证据（单号每次运行变化）：

- `IMMEDIATE => A 09:00~09:20(margin8), B 09:20~09:40(margin0)，两炉`
- `WAIT_COMPATIBLE => A+B 09:06~09:26 同炉，margin A=2 B=14，一炉`
- `迟到 B(09:09) 场景：A 仍 09:00 单独开，未突破 09:08 截止`
- `争抢结果：炉次 RUN… 确认成功，另一调度收到 409 FURNACE_SLOT_CONFLICT，待办已生成`
- `批次 L-DBL-… 仅绑定一台炉；并发与串行二次装炉均被 LOT_DOUBLE_BOOKED 拒绝`
- `开工回执重传幂等；无完工回执时即使过了计划结束时刻仍 occupiedNow，下一炉 claim 被拒`
- `暂停批 L-L5-… 保留炉内、不可再派工；REWORK 后生成新履历 HIS…`
- `订单 MO-E2E-… 全工序完成，进度 100%；履历 3 行，每步独立 historyNo`
- `试排后维护 -> 确认 MAINTENANCE_CONFLICT；确认后维护 -> 开工拒绝、RUN… INVALIDATED`
- `跨日窗口计算/确认/回读正确；等不到的兼容批不会突破最早截止`

脚本覆盖的核对面：

1. 未登录 401、跨角色 403、五个测试账号登录；
2. A/B 小样例两种策略的起止、组成、等待余量，以及 B 迟到反例；
3. 两位调度 Barrier 并发确认同一炉时段：恰一成一 409 + 占用只有一炉 + 待办；
4. 同一批次 Barrier 并发装两炉：恰一成一 `LOT_DOUBLE_BOOKED`，再串行试仍 409；
5. 开工回执首传 / 重传 `duplicate=true` / 异号 409，履历回执仅一行；
6. 上一炉 RUNNING 且无完工回执时，下一炉 claim 409、`occupiedNow=true`；完工后释放、重传完工幂等；
7. 炉内暂停 → `PAUSED_HELD` 且不在 READY 列表 → 未处置完工 409 → REWORK 处置 → 完工产生同 seq 新返工履历；
8. 三工序订单（seq10/30 同名“氧化”）三次炉次流转，订单 `COMPLETED`、`progressPct=100`、独立 historyNo；
9. 维护在试排后新增：确认 `MAINTENANCE_CONFLICT`；确认后再新增：开工 `MAINTENANCE_CHANGED/STALE_INSTRUCTION`、炉次 `INVALIDATED`、批次回 READY、待办；
10. 跨日 23:50 / 23:58 就绪场景：23:58 合炉、次日 00:18 结束、余量 22/40，可凭 `trialNo` 整份确认并正确回读；另一组反例验证不会为等 00:09 的批突破 00:08 截止；
11. `/v3/api-docs` 返回 3.x、Swagger UI 200；五类关键异常待办均有留痕。

此外还手工实测了脚本未展开的路径：人工改排（旧炉 `RESCHEDULED` → 新炉 `CONFIRMED` + `reschedule_record`）、
取消释放批次、冻结批次确认被 `QUALITY_FROZEN_BLOCK` 拒绝、处置 `RELEASE` 后可重新确认、
维护单状态流转，均符合预期。

### 手工验证建议顺序（Swagger 或模拟页）

1. 用 `scheduler/scheduler123` 登录 → `POST /api/scheduling/trials` 试排 LOT-A/LOT-B；
2. `POST /api/scheduling/confirmations` 传 `{"trialNo":"TRL…"}` 确认；
3. 用 `operator/operator123` 登录 → 页面“设备模拟端”依次 **领取 → 开工 → 重传开工 → 完工 → 重传完工**；
4. 加工中可换 `quality/quality123` 对批次 **暂停 → REWORK 处置**，再回设备端完工；
5. 调度页可试 **改排 / 取消**；质量页可冻结；调度 / 管理员可建维护窗后再试开工旧指令；
6. “占用/履历/进度/待办”页签核对 `occupiedNow`、`lot_history.historyNo`、订单进度与异常待办。

---

## 8. 目录结构

```
.
├── pom.xml
├── Dockerfile / docker-compose.yml / settings-docker.xml
├── e2e-verify.py                 # 派工/开炉基线 64 断言端到端验证（零三方依赖）
├── rework-verify.py              # 厚度有限返工 70 断言端到端验证（本次新增，零三方依赖）
├── verify.sh                     # 依次运行上述两套验证
└── src/main/
    ├── resources/
    │   ├── application.yml
    │   ├── schema.sql            # 全部表/序列/部分唯一索引（幂等）
    │   └── static/index.html     # 零构建设备模拟控制台
    └── java/com/example/fabdispatch/
        ├── FabDispatchApplication.java
        ├── common/               # 异常、全局处理、Actor、鉴权注解、Ids、Times
        ├── auth/                 # 登录/Token/拦截器
        ├── data/                 # DAO、行锁、炉次视图、Views
        ├── domain/               # Lot/Furnace/Recipe/RouteStep
        ├── masterdata/           # 订单/路线/批次/炉管/配方/设备接口
        ├── seed/DataSeeder.java  # 虚构数据
        ├── scheduling/           # 合炉规划器、试排/确认/改排/取消
        ├── execution/            # 领取/开工/完工回执与路由推进
        ├── quality/              # 冻结/暂停/处置
        ├── rework/               # 厚度有限返工：申请/授权计划/临时路由/机台消费/复测/质量结论/处置队列（本次新增）
        ├── maintenance/          # 维护窗
        ├── todo/                 # 异常待办
        └── query/                # 履历/订单进度/占用/看板
```

---

## 9. 厚度超规有限返工（feature-1 新增）

为“厚度 >100”的晶圆批次办理**可执行且有终止条件**的有限返工。内置可手动体验的种子批次
`LOT-RW-108`（订单 `MO-RW-THK`、路线 `RT-RW-THK`：seq10 厚度成型 → seq20 光刻 → seq30 刻蚀，
初始厚度 108，被中断工序 seq10 的正确后继是 **seq20**）。也可用 `rework-verify.py` 的独占新数据。

### 9.1 虚构工艺硬规则（服务端强制，不依赖前端）

| 规则 | 取值 | 违反时的错误码（HTTP 409/400） |
| --- | --- | --- |
| 合格厚度区间（含边界） | `90 ≤ t ≤ 100` | 不合格不能 `RELEASE`：`THICKNESS_NOT_QUALIFIED` |
| 超厚可减薄 | `t > 100` | `t < 90` 过薄无法去除修复：`THICKNESS_BELOW_MIN_SCRAP_REQUIRED` |
| 返工配方/名义去除量 | 仅 **3（`THK_R3`）/ 5（`THK_R5`）** | `UNSUPPORTED_REWORK_RECIPE` / `REWORK_RECIPE_REQUIRED`（400） |
| 每批终身最多返工次数 | **2 次**（按实际完工步计） | `REWORK_PASS_LIMIT_EXCEEDED`（授权）/ `REWORK_PASS_LIMIT_REACHED`（继续） |
| 累计**实际**去除上限 | **12**（实际值由“上次厚度−本次复测”得到） | `REWORK_REMOVAL_BUDGET_EXCEEDED` / `..._LIMIT_REACHED/BREACHED` |
| 每次加工后必须复测 | 无新测量不能质量结论/不能开下一步 | `MEASUREMENT_REQUIRED` / `PREVIOUS_RETEST_REQUIRED` |
| 合格即终止 | 已在 90~100 不得再减薄/再授权 | `ALREADY_QUALIFIED` / `REWORK_ALREADY_QUALIFIED` |

次数与去除量是**批次寿命口径**：以 `rework_step` 台账汇总（完工回执非空算一次实际加工，
`actual_remove` 汇总实际去除），跨多张 `rework_case`/授权累计。**新建返工申请不会清零**；
对未终结案件重复申请会返回 `200 {duplicate:true, caseNo:原案件}`，报废批次再申请返回
`409 LOT_SCRAPPED`。`GET /api/rework/lots/{lotNo}/ledger` 是核对该不变量的权威台账。

### 9.2 两种授权模式与资源预留

- **预批有限计划 `PLAN`**：一次给出多步（带中间复测与停止条件），如 `{"mode":"PLAN","removals":[5,5]}`。
  每个计划步生成一条 `rework_step` 与一条 `HELD` 资源预留；第 1 步 `READY`，其余 `PLANNED`。
  上一步“完工 → 新复测 → 质量 `CONTINUE`”后，下一步才 `PLANNED→READY`（**预批不能跳过中间复测**）。
  优点是省掉两次加工间的工程师审批等待；代价是要为尚未使用的步骤预占资源并负责撤销。
- **单次授权 `SINGLE`**：如 `{"removeUnits":5}`，只生成 1 步/1 条预留。质量 `CONTINUE` 后案件回到
  `AWAITING_AUTH`，工程师按**最新厚度**决定下一档（3 或 5）再追加授权。资源占用最小，但多一次批准等待。

资源预留状态机 `HELD → IN_USE（开工）→ CONSUMED（完工）`；未开工步骤被撤销或被“合格即停”自动取消时，
只把仍为 `HELD` 的预留置 `RELEASED`，`IN_USE/CONSUMED` 绝不动。工程师可
`POST /api/rework/steps/{stepNo}/cancel` 显式撤销 `PLANNED/READY` 步；已开工步撤销返回
`STEP_ALREADY_STARTED`。

### 9.3 案件状态机与订单路由

```
REQUESTED ──授权──▶ AUTHORIZED ──机台开工──▶ IN_PROCESS ──完工──▶ PENDING_MEASUREMENT
     ▲                  │                       │                    │
     │                  │（预批下一步）           ▼                    ▼
     └── AWAITING_AUTH ◀┴──── 质量 CONTINUE ◀── 复测入账 PENDING_QA ◀─┘
              │（单次模式追加授权 / 或撤销余步后改批）
              └──▶ AUTHORIZED ...
PENDING_QA ──RELEASE──▶ RELEASED（lot 回 seq(interrupted)+1 = 正确后继，dispatch READY/COMPLETED）
           ──SCRAP────▶ SCRAPPED（lot SCRAPPED；处置队列项保持 OPEN/outcome=SCRAPPED）
```

- 申请受理即把 `lot.dispatch_status` 置为新状态 **`REWORK_PROCESSING`**，因此不会出现在
  `GET /api/lots?dispatchStatus=READY`，不能被常规派工/装炉；同时写一条 `OPEN` 的 `disposition_item`。
- 放行时把批次置回 `READY` 并将 `current_step_seq` 设为**被中断工序的下一道路线工序**
  （`dao.nextStep(interruptedSeq)`），按需补一条后继 `ENTERED` 履历；若被中断工序履历仍悬挂为
  `ENTERED/IN_PROCESS` 则补 `COMPLETED`。没有后继工序则批次 `COMPLETED` 并刷新订单进度。
- 放行会把处置队列项置 `RESOLVED/outcome=RELEASED`；**报废/失败则队列项保持 `OPEN`**，即“留在处置队列”。

### 9.4 单号与主要表

案件 `RWC…`（返工申请）、授权 `RWA…`、加工步 `RWS…`、预留 `RRV…`、复测 `RTM…`、处置项 `DPQ…`
（共用 `biz_no_seq`，前缀应用层拼接）。新增表：`rework_recipe`、`rework_resource`、`rework_case`、
`rework_authorization`、`rework_step`、`rework_reservation`、`rework_measurement`、`disposition_item`，
并幂等给 `lot` 增加 `initial_thickness/latest_thickness`（见 `schema.sql` 第 9 节）。

### 9.5 两个题目样例（可直接照做；下例用 admin 免切 token，正式权限见表）

```bash
B=http://127.0.0.1:8080
TOK=$(curl -s -X POST $B/api/auth/login -H 'Content-Type: application/json' \
  -d '{"username":"engineer","password":"engineer123"}' \
  | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')

# 0) 直接用内置 LOT-RW-108（也可 POST /api/rework/lots/<新lot>/requests）
curl -s -X POST $B/api/rework/lots/LOT-RW-108/requests \
  -H "Authorization: Bearer $TOK" -H 'Content-Type: application/json' \
  -d '{"entryThickness":108,"reason":"厚度超上限100"}'
# => caseNo=RWC…, returnStepSeq=20, status=REQUESTED, lot -> REWORK_PROCESSING
```

**路径 A：预批两次 5（108→103→98，累计实际去除 10）**

```bash
C=RWC....   # 替换为上一步 caseNo
curl -s -X POST $B/api/rework/cases/$C/authorize -H "Authorization: Bearer $TOK" \
  -H 'Content-Type: application/json' -d '{"mode":"PLAN","removals":[5,5]}'
# 取返回 steps[0].stepNo / steps[1].stepNo，依次：
#   POST /api/rework/steps/{s1}/start|complete   (operator)
#   POST /api/rework/steps/{s1}/measurements  {"retestNo":"M1","thickness":103}  (quality)
#   POST /api/rework/cases/$C/conclusions {"decision":"CONTINUE"}
#   再对 s2 start|complete，measurements {"thickness":98}
#   conclusions {"decision":"RELEASE"}
# => lot.currentStepSeq=20 READY；ledger lifetimeReworkCount=2 cumulativeActualRemoval=10
```

**路径 B：单次 5 再批 3（108→103→100，累计实际去除 8）**：第一次授权 `{"removeUnits":5}`，
复测 103 + `CONTINUE` 后案件 `AWAITING_AUTH`，再授权 `{"removeUnits":3}`，复测 **100**（合格边界）
后 `RELEASE`。同样回 seq20，但材料少去除 2、全程资源“用一条再预占一条”，工程师多一次批准。

### 9.6 边界场景的确定性行为（`rework-verify.py` 已逐条断言）

- **首轮实测 99**：`qualified=true`（实际去除 9），系统立即把其余 `PLANNED/READY` 步置 `CANCELLED`
  并只释放其 `HELD` 预留（响应字段 `autoCancelledAndReleasedReservations`）；再开被取消步 →
  `STEP_CANCELLED`，再 `CONTINUE`/再授权 → `ALREADY_QUALIFIED`/`REWORK_ALREADY_QUALIFIED`。
- **同一复测重传**：相同 `retestNo`（或同一步相同厚度但无单号）返回 `200 {duplicate:true,applied:false}`，
  只入一条测量、去除量不变；不同复测号用于别的步 → `RETEST_NO_CONFLICT`。
- **迟到 / 重复完工消息**：相同 `complete_receipt_no` 重传 → `duplicate:true, currentAuthorizationAdvanced:false`；
  已完工旧步用“新回执号”再报、对已撤销/未开工步报完工 → `409 STALE_REWORK_MESSAGE`，
  **不推进当前（新）授权的步骤**。返工次数由行锁 + `status='IN_PROGRESS'` 条件更新与
  `lot.rework_count+1` 在首次完工时恰好增加一次。
- **工程师撤销未开工步**：仅 `PLANNED/READY` 可撤，只释放该步仍 `HELD` 的预留；已消费预留保持 `CONSUMED`；
  撤销后无剩余可执行步时案件回 `AWAITING_AUTH`，可按最新厚度改批更小去除量（被撤步计入 `cancelledSteps`
  但不计返工次数）。
- **失败返工**：如 108→104→101（两次实际去除 4+3=7，仍 >100 且次数用尽），`CONTINUE` 返回
  `REWORK_PASS_LIMIT_REACHED`，案件 `continuable=false` 留在 `PENDING_QA` 与 OPEN 处置队列；
  重建申请得到同一案件（不清零）；质量 `SCRAP` 后批次报废、队列项仍 OPEN/outcome=SCRAPPED；
  此后再申请 `LOT_SCRAPPED`，台账仍为 2 次 / 去除 7。

### 9.7 接口兼容性说明

请求体统一为 JSON、时间为 ISO-8601；字段同时接受常见别名（如 `entryThickness|thickness|measuredThickness`、
`decision|verdict`、`retestNo|measurementNo|receiptNo`、`removals|steps|passes+removeUnits`），
并兼容 `{"data":{...}}` / `{"measurement":{...}}` 嵌套包装。案件/台账响应同时给出
`caseNo|requestNo|reworkNo`、`lifetimeReworkCount|reworkCount|usedReworkCount`、
`remainingPasses|remainingReworkCount` 等同义字段，便于不同调用方与脚本核对。
Swagger UI 的 **“10-厚度有限返工”** 与 **“10b-…兼容路径”** 分组下可直接在线调试全部接口。
