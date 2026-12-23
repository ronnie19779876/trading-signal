# REST 接口

可导入的 Postman 集合与环境见 [postman/](postman/README.md)。

所有接口同源提供，无鉴权（只监听回环地址，外部访问走 SSH 隧道）。时间一律 ISO-8601 UTC。

回环地址挡不住本机浏览器（跨站 POST、DNS rebinding），所以另有两条防护（2.0.2 起）：

- `Host` 的主机名必须是 `localhost` / `127.0.0.1` / `[::1]`（端口不限，隧道的本地端口可以与服务端口不同），否则 403 `REQUEST_REJECTED`；
- 非 GET / HEAD / OPTIONS 的请求必须带请求头 `X-Trader-Client`（值任意：前端 `web`、脚本 `script`、Postman 集合 `postman`），否则 403。
  手工调写接口：`curl -X POST -H 'X-Trader-Client: cli' http://127.0.0.1:8083/api/...`。
- **有副作用的 GET 同样要带**（3.1.2 起）：目前只有 `GET /api/account/live`——它会真的向盈透发起常驻订阅并刷新闲置计时，
  「GET 不改状态」对它不成立，属于可被跨站 GET 触发的副作用。3.5.2 起按解码、去分号参数后的路径判定（与路由一致），
  处理方法上也要求这个头：绕过过滤器的请求不带头得 400。前端 axios 与 Postman 集合是实例/集合级默认头，所有请求都带，不受影响。

日线审计新增 `paperBars` 核对未结束纸面交易日线。信号审计新增 `simSetupEvidence`，V21 生效后新建记录缺少证据按关键故障处理。定向补缺作业名为 `BAR_REPAIR`。

## GET /api/system/info

系统信息：版本、环境、数据库、两家网关状态、AI 配置状态。不包含主机、端口、账户号、密钥。

```json
{
  "application": "trading-signal",
  "version": "1.0.0-SNAPSHOT",
  "buildTime": "2026-09-03T01:40:00Z",
  "environment": "DEV",
  "serverTime": "2026-09-03T01:45:12.345Z",
  "database": { "enabled": true, "database": "db_trader_dev", "serverVersion": "18.6", "marker": "DEV", "detail": "OK" },
  "gateways": [
    { "broker": "IBKR", "displayName": "盈透", "role": "持仓账户：资金、持仓盈亏、下单", "state": "DISABLED", "healthy": true, "detail": "未启用（trader.ibkr.enabled=false）", "checkedAt": "..." },
    { "broker": "FUTU", "displayName": "富途", "role": "跟踪与分析：行情、基本面、实时订阅、信号", "state": "DISABLED", "healthy": true, "detail": "...", "checkedAt": "..." }
  ],
  "ai": { "configured": false, "model": "gpt-5.6-sol", "detail": "未配置 trader.ai.api-key，调用模型时会失败" }
}
```

| 字段 | 说明 |
| --- | --- |
| `environment` | 外置配置声明的环境；未声明时为 `未声明` |
| `database.enabled` | `trader.storage.enabled`；为 false 时其余字段为 null |
| `database.marker` | 库内 `app_environment` 标记，应与 `environment` 一致 |
| `gateways[].state` | `DISABLED / DISCONNECTED / CONNECTING / CONNECTED / RECONNECTING / ERROR` |
| `gateways[].healthy` | `CONNECTED` 或 `DISABLED` 为 true |
| `ai.configured` | 是否配置了 API key（不返回 key） |

## 网关（第 1 期）

| 接口 | 说明 |
| --- | --- |
| `GET /api/gateways` | 两家网关的状态视图数组（字段见下） |
| `GET /api/gateways/{broker}` | 单个，`broker` 为 `ibkr` / `futu`（不区分大小写） |
| `POST /api/gateways/{broker}/connect` | 手工发起连接（未启用 → 400） |
| `POST /api/gateways/{broker}/disconnect` | 手工断开并停止重连 |
| `GET /api/gateways/{broker}/accounts` | 账户列表，账户号脱敏；未连接 → 503 |
| `GET /api/gateways/ibkr/instruments?symbol=AAPL` | 合约明细列表，查无此标的返回 `[]`；富途暂不支持 → 400 |
| `GET /api/gateways/events?limit=50` | 最近连接事件（存储未启用时为 `[]`） |

状态视图：

```json
{
  "broker": "IBKR", "displayName": "盈透", "role": "持仓账户：资金、持仓盈亏、下单",
  "enabled": true, "autoConnect": true,
  "state": "CONNECTED", "healthy": true, "detail": "已连接",
  "checkedAt": "…", "connectedSince": "…", "lastHeartbeatAt": "…", "reconnectAttempts": 0,
  "facts": { "accounts": "1", "serverVersion": "223", "farm.usfarm": "OK", "connectivity": "RESTORED" }
}
```

| 字段 | 说明 |
| --- | --- |
| `state` | `DISABLED / DISCONNECTED / CONNECTING / CONNECTED / RECONNECTING / ERROR` |
| `detail` | 人类可读说明，重连时含"N 秒后第 k 次重连" |
| `lastHeartbeatAt` | 最近一次心跳成功时刻（盈透 reqCurrentTime / 富途 getGlobalState） |
| `facts` | 可公开事实；盈透：serverVersion、accounts、nextOrderId、farm.*、connectivity；富途：opendVersion、qotLogined、trdLogined、programStatus、market.US/HK、channel.qot/trd |

账户视图：`{ "broker": "FUTU", "maskedId": "12*****", "kind": "LIVE|PAPER", "markets": ["HK","US"] }`。

事件视图：`{ "id": 1, "broker": "IBKR", "event": "CONNECTED|RECONNECTED|DISCONNECTED|ERROR", "detail": "…", "occurredAt": "…" }`。

错误响应统一为 `{ "code": "...", "message": "..." }`：`PARAM_INVALID` 400、`REQUEST_REJECTED` 403（本机请求防护，见开头）、`NOT_FOUND` 404、`STATE_CONFLICT` 409、`GATEWAY_REJECTED` 502、`GATEWAY_NOT_CONNECTED` 503、`GATEWAY_TIMEOUT` 504。

## 行情数据底座（第 2 期·步骤 1）

只在 `trader.storage.enabled=true` 时存在。跑批接口都是异步：立即返回 `{ "jobId": n }`，进度看 `GET /api/jobs`；同一时刻只跑一个作业，冲突 → 409 `STATE_CONFLICT`。

| 接口 | 说明 |
| --- | --- |
| `POST /api/universe/sync?force=false` | 成分股同步作业：Wikipedia 标普 500 + 纳指 100 → instrument / index_constituent（since/until），SPY 交叉核对，富途静态信息解析。**单次退出数守护**：某指数的退出数超过 `max(5, 现有成员 5%)` 时**整个指数跳过、一条都不改**，作业记 PARTIAL 并写明原因；另一指数照常。确认来源无误（例如纳指 12 月年度重构）后带 `force=true` 重跑 |
| `POST /api/universe/import?force=false`（`text/plain`，每行 `index_code,symbol[,name]`） | CSV 导入兜底，同步返回各指数的新增/退出计数。**按指数整体替换**：清单里没有的现任成分股记为退出，所以要给该指数的完整清单。同样受上面的退出数守护——给残缺清单会被整体挡下，`error` 里写明退出数与阈值 |
| `GET /api/universe?index=SP500|NDX100&role=POOL|HOLDING|BENCHMARK` | 标的列表（含所属指数、行业、池角色、K 线覆盖与深度、最近错误）。`barCount` 与 `earliest` / `latest` 取自 `daily_bar` 的真实统计（3.0.7 修；此前取同步状态里的最近一次写入条数，所有标的恒为 6） |
| `GET /api/universe/{symbol}` | 单个标的；不存在 → 404 |
| `GET /api/pool` / `POST /api/pool/{symbol}?role=POOL|BENCHMARK&note=` / `DELETE /api/pool/{symbol}` | 标的池；库里没有的代码（ETF、非成分股 ADR）先向富途解析并建档，富途不认识 → 404；加入后自动排深度回补作业（无法自动时返回提示）；池满 → 409；`role=HOLDING` → 409（HOLDING 由盈透持仓自动维护，见"账户与持仓"） |
| `POST /api/bars/refresh/universe?count=1000` | 全量轮转拉 K 线（零历史额度；1000 首拉 / 10 增量） |
| `POST /api/bars/backfill/{symbol}` / `POST /api/bars/backfill` | 深度回补一只 / 所有待补的池与持仓（占历史额度，额度守卫）。轮转与回补都只写到已收盘落定的交易日，盘中触发时当天那根不写 |
| `POST /api/bars/increment` | 每日增量：交易日历 → 缺口补齐 → 复权因子刷新（池、持仓、基准及未结束纸面交易每日维护日线与复权，启用定时独立复权时普通成分股另行刷新，未启用时保留七天到期轮转） |
| `POST /api/bars/rehab/refresh?all=false` | 复权因子刷新作业：all=true 全量（约 5 分钟）；否则池、持仓、基准、活跃纸面交易（含独立影子）及到期的（同样限量，摘要里写明顺延几只） |
| `GET /api/bars/{symbol}?from&to&adjust=none|forward|backward` | K 线（默认最近 90 天）；复权在读取层计算 |
| `GET /api/bars/{symbol}/rehab` | 复权因子 |
| `POST /api/bars/calendar/backfill` | 交易日历回补作业：券商段（约 2016-09 起）+ 更早的从日 K 线反推。幂等，几秒 |
| `GET /api/bars/calendar?from&to` | 交易日列表（默认最近一年）。`source=FUTU` 券商给的，`DERIVED` 从日 K 线反推 |
| `GET /api/bars/gaps?from&to&limit` | 对照交易日历深扫缺口（默认全历史）。**前收连续性检查查不出这类问题**：券商缺数时它自己的前收与缺口自洽 |
| `POST /api/bars/cleanup/phantom?apply=false` | 幽灵 K 线订正：落在交易日历之外的 K 线（券商在美股假日给过脏数据）。默认只试跑列清单，`apply=true` 才真删。**只删试跑列出来的那些**，一次最多 200 条：`found` 是总数、`listed`（= `bars` 长度）是本次列出也是本次最多会删的条数、`deleted` 只可能是 0 或 `listed`、`remaining` 是删完还剩多少；`found > listed` 时再跑一轮。3.1.2 前三处口径不一：审计按 20 封顶报条数、试跑按 200 封顶列清单、删除却按条件全删 |
| `GET /api/bars/audit?date=` | 日线数据审计（默认最近应有收盘 K 的交易日）：传入的日期若在日历里是休市日，只回一条 `calendar` 检查并判通过；completeness / sanity / continuity / universeSize / resolveDowngrade 为关键项，rehab / syncErrors / incrementJob / calendarCoverage / historyGaps / phantomBars / unsettledBars / gateway 为提示项；`ok` = 关键项全过。`unsettledBars`：收盘落定（美东 16:15）前写入的当天 K 线，可能是盘中价，下一次增量自动重拉覆盖。**`completeness` 的 detail 不管绿不绿都给出分母算式**（3.1.4 改）：`应采 E = 名义 N（成分股 c + 池与持仓另加 p）− 降级 d − 查不到标的行 x；实采 A`，`summary` 对应 `nominalTargets` / `constituentTargets` / `poolExtraTargets` / `downgradedTargets` / `targets`（= 应采）/ `withBarOnDate`（= 实采）。分母悄悄变小是本项目踩过三次的坑（成分股被误删、标的被降级、当天停牌），三次都是**分子分母一起少一、检查照样全绿**，所以算式必须一直摆在明面上。`resolveDowngrade`（3.1.4 加）：名义目标里有多少只**采不了**（非 RESOLVED 或已退市），连同代码一起点名，`summary` 另给 `collectableTargets`；低于名义规模的 95% 判失败。**3.4.0 起** completeness、复权因子新鲜度、同步错误的分母按 `date` 当天有效的成分股（事后新进的不算缺，事后退出的那天仍算）。**3.5.2 起** continuity / historyGaps / unsettledBars 的 `count`、detail 与 `summary`（`recentGapDays`、`unsettledBars`）是总数，`samples` 只是样本（至多 20 条） |
| `GET /api/bars/coverage` | 行数/标的数/最早最新、全量/池/持仓规模、已覆盖数、复权因子覆盖数、未解析数、错误数、历史额度、运行中的作业 |
| `GET /api/bars/quota` | 历史额度（7 天滚动） |
| `GET /api/jobs?limit=` / `GET /api/jobs/{id}` / `POST /api/jobs/cancel` | 作业记录与取消（在下一批边界停下） |

## 基本面（第 2 期·步骤 3）

估值快照全量每交易日一次，财报只做池与持仓、每周一次。两者都不占订阅额度与历史 K 线额度。

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/fundamentals/valuations?date=` | **全市场估值**（3.0.6）：某一天全部标的的估值快照，`{date, rows[]}`，`rows` 与单只估值同字段、按代码排序；`date` 缺省取最新有估值的一天，库里还没有估值时 `date=null`、`rows=[]`。名称、行业、指数、池角色请从 `GET /api/universe` 合并 |
| `GET /api/fundamentals/{symbol}` | 概览：最新估值 + 最近 4 期主要指标 + 公司简介 |
| `GET /api/fundamentals/{symbol}/valuation?from&to` | 估值时间序列（默认最近 90 天）。**亏损股的市盈率市净率为负是真实数据** |
| `GET /api/fundamentals/{symbol}/reports?statement&limit` | 财报期次与数据项；statement 取 `income`/`balance_sheet`/`cash_flow`/`main_index` |
| `GET /api/fundamentals/coverage` | 覆盖：最新估值日期、当天有估值的只数、财报期数、池里有财报的只数 |
| `GET /api/fundamentals/audit?date=` | 基本面审计；休市日直接判过。**3.4.0 起** `valuationCompleteness` 的分母按 `date` 当天有效的成分股 ∪ 池与持仓 |
| `POST /api/fundamentals/valuation/refresh` | 估值快照作业（全量 ∪ 池 ∪ 持仓，一次 400 只）。只在收盘窗口（交易日美东 16:15 至次日 04:00）内可触发，窗口外 409：盘中取到的是实时价，会覆盖上一交易日按收盘算的估值 |
| `POST /api/fundamentals/financials/refresh?all=false` | 财报作业。`all=false` 只做池与持仓（约 80 秒，带公司简介）；`all=true` 做全量成分股（518 只约 41 分钟，不取简介） |

读这些数据前要知道的三件事：

- ETF 没有市盈率市净率，个股没有净值；两套口径共用一张表，缺的字段是 `null`。
- **富途把美股 REITs 也归为 Trust**，所以 `type=ETF` 的标的里绝大多数其实是房地产信托，它们有完整财报；净值只有真 ETF 才有。
- 年报与四季报的**期末可能是同一天**，靠 `periodText`（如 `2026/FY` 与 `2026/Q4`）区分。
- `fiscalYear` 可能领先自然年，排序与取"最近一期"一律用 `periodEnd`。


K 线字段：`tradeDate, open, high, low, close, lastClose, volume, turnover, turnoverRate(小数), changeRate(百分数), pe, blank`。

## 账户与持仓（第 3 期）

只读盈透。账户号只在服务端内存里，接口只给脱敏形式（`accountMask`），库里存的是带密钥的 HMAC（`accountKey`）。
快照每个交易日美东 18:00 自动拍，21:00 补偿检查兜底；同一账户同一天重拍覆盖。

| 方法与路径 | 说明 |
| --- | --- |
| `POST /api/account/snapshot?force=false` | 账户快照作业：持仓 + 资金汇总 + 按收盘价估值 + 对账。**只能在快照窗口内拍**（交易日美东 16:15 至次日 04:00），窗口外 409——盈透只给当前持仓，过去的日子补不回来。`force=true` 只在开发环境可用，按最近一个已收盘交易日口径拍，用于验证 |
| `GET /api/account/snapshots/latest` | 最新一份快照：`snapshot`（资金含 `accruedInterest` 应计利息（3.1.3 起采集，更早的快照为 null）、本系统估值 `positionValue`、`reconStatus`、`recon` 各项明细）+ `positions` + `change`（与上一份快照相比：`netLiquidationChange` 含出入金；`positionPnl` = Σ 两份快照**数量相同**的持仓 数量 × 价差——数量变过的一律不计，条数记在 `excludedPositions`（拆股/合股与买卖在快照里长得一样，而拆股当天数量与价格同时按比例变，按旧口径 3:1 拆股会给出 `10 × (100 − 300) = −2000` 这种量级错数，3.1.2 修）；`positionsChanged=true` 表示持仓集合或数量变过（买卖，或拆股/合股），只是近似；没有上一份时为 null）；还没有 → 404 |
| `GET /api/account/snapshots?from&to` | 快照序列（默认最近 90 天），不含持仓明细 |
| `POST /api/account/holdings/sync?apply=false` | 按盈透持仓维护池里的 HOLDING。默认只返回计划（`plan.changes` 的 `ADD` / `PROMOTE` / `RETURN_TO_POOL` / `REMOVE`），`apply=true` 才改池，并触发实时订阅对账与深度回补；盈透返回空持仓而池里还有 HOLDING 时不执行（`plan.blocked`）；盈透未连接 → 503 |
| `GET /api/account/audit?date=` | 账户审计（收盘巡检第三段），默认审最近一个已收盘交易日：当天快照是否存在（美东 18:30 前、或从来没有过快照即刚启用时，缺快照只提示）、对账状态（FAIL 为关键项，WARN 只提示）、缺价、最近一次快照作业；休市日直接判过。3.5.0 起审最近一个收盘日时附两条提示项 `earningsAhead`（预警窗口内要发财报的持仓）与 `reviewTriggers`（触发复核条件的持仓），只提示、不影响 `ok`；审过去的日期不附 |
| `GET /api/account/quote-diagnostics` | 盈透持仓行情诊断。按需读取当前内存，返回持仓数、实时与基准确认证据计数、缺时间、冲突、队列、在途、累计限频延后、最近耗时与失败原因，不启动订阅、不刷新闲置时间。 |
| `GET /api/account/live` | **实时账户**（3.0.2）：盈透常驻订阅，只读内存、不落库。**按需**：第一次读发起订阅（`status=WARMING`，通常 2 秒内到齐），5 分钟没人读自动退订。字段见下。**这是唯一一个要带 `X-Trader-Client` 的 GET**（3.1.2 起）——它真的会向盈透发起订阅并刷新闲置计时，「GET 不改状态」对它不成立，不带头是 403 |
| `GET /api/account/holdings-review?days=` | **持仓风险面板**（3.5.0，ARCHITECTURE §29）：只读、只查库。**只检查用户定的规则、给出数字，不给买卖建议。**比例一律是百分数的数值。`snapshotDate` / `netLiquidation` 来自最近一份账户快照；`params`（`windowDays` 预警窗口，`days` 可临时改 1~60；`stressMultiple`；`lossBudgetPct` 用户的亏损预算，没配为 null；`rules` 均线与吊灯参数）。`items[]` 先列快照里的持仓（`role=HOLDING`，现金工具不列），再列池里没持有的（`role=POOL`）：`trend`（判定日 = 该标的最新日 K；`state` UP_STRONG / UP_WEAK / ABOVE_FLAT / BELOW / BROKEN / UNAVAILABLE 与 `stateLabel`，`trendGatePass` = 入场信号的趋势门，距 50 / 200 日均线、连续低于 200 日天数 `belowDays`、`deathCross` 与 `deathCrossSince`、吊灯线与 `chandelierBreach`、距 52 周高点、相对盈透均价 `pnlVsCostPct`）；`earnings.next`（下次财报：`date`、`timing`、`tradingDaysAhead` 为最新日 K 之后第几个交易日、`estimated` 券商未排期时按上次 + 91 天估计、`inWindow`）；`earnings.stats` / `samples`（最近约 20 季的财报后反应：盘前盘中看当天、盘后看次日、时段未知取两种口径里波动更大的一天；`movePct` 收盘、`gapPct` 开盘）；`earnings.scenario`（历史最大跌幅、压力跌幅 = × `stressMultiple`，持仓另有 `historicalLoss` / `stressLoss` 金额与 `stressLossPctOfNav`，`overBudget` 没设预算为 null）；`triggers[]` 触发的复核条件 BREAK_CONFIRMED / DEATH_CROSS / CHANDELIER_BREACH / EARNINGS_OVER_BUDGET（只有持仓有）；`maxWeightPctInBudget` 按预算换算的仓位上限；`problem` 算不出来的原因 |
| `GET /api/account/add-check/{symbol}?shares=` | **加仓检查**（3.5.0）：按用户定的四条规则逐条判定「再买 shares 股」，只读。`rules[]` 依次为 `TREND`（趋势门通过）、`EARNINGS_WINDOW`（预警窗口内没有财报）、`LOSS_BUDGET`（加仓后压力情景亏损 ≤ 预算；没设预算或没有样本为 SKIPPED）、`NO_AVERAGING_DOWN`（持有且现价低于均价时趋势必须通过），`status` PASS / FAIL / SKIPPED；`allPass`、`conclusion`（「满足 / 不满足你设定的加仓条件」）。没有标的 404，`shares ≤ 0` 400 |
| `GET /api/account/holdings-review/history/{symbol}?from&to` | 逐日的趋势状态与复核条件（历史验证用，`scripts/research/holdings_review_report.py`）：`[{date, close, state, active[], edges[]}]`，`close` 为结构口径（跨拆股连续）、`edges` 为当天**刚刚**成立的条件 |

实时账户 `GET /api/account/live` 的字段。**全部是盈透原值，不做任何折算**（3.0.3 起；与盈透 App 一致），各部分自带更新时间，本来就不同步：
- `status`：`LIVE` 数据在推送；`WARMING` 刚订阅；`DISCONNECTED` 网关断了，保留断线前最后收到的数据；`UNAVAILABLE` 取不到（网关未启用 / 未连接 / 选不出账户），`detail` 说明原因。
- `accountMask`、`currency`、`startedAt`（本次订阅开始时间）、`lastError`（订阅被券商拒绝时的说明，例如账户汇总超出每客户端 2 个的上限 322）。
- `money`：盈透账户汇总——`netLiquidation`（净值）、`totalCash`、`availableFunds`、`buyingPower`、`excessLiquidity`、`grossPositionValue`、`stockMarketValue`、`accruedDividend`、`accruedInterest`（应计利息，3.1.3 起）、`updatedAt`。**约 3 分钟才推一次**（实测），可能比盈透 App 晚几分钟。
- `pnl`：盈透账户盈亏 `daily`（当日）、`unrealized`（浮动）、`realized`（当日已实现）、`updatedAt`；按变化秒级推送，盘前盘后盈透用扩展时段价重算。**还没收到有效推送时整个为 null**（首条推送不对、被丢弃；10 秒没有有效值网关会重订，最多 3 次）。核对口径（3.4.6）：当天没有平仓时与逐只当日之和比，有平仓时与逐只浮盈之和比。
- `positions[]`：`symbol`（类别股已换成点，如 `BRK.B`）、`conId`、`securityType`、`quantity`、`averageCost`；`last` / `lastAt` / `lastDelayed` 为盈透行情最新价（与 App「最新价」同源，行情未到时为 null，`lastDelayed=true` 表示降级成延迟行情）；`priorClose` 为行情前收（与 App「PRIOR CLOSE」同值）；
  `tradeEvidenceSource` 可为 RT_TRADE_VOLUME、LAST_TIMESTAMP、PRICE_FIRST、NONE。`priceReason` 区分 PREVIOUS_SESSION、NO_TRADE_TIME、INCOMPLETE、CALENDAR 或行情状态。`referenceReason` 说明缺失、等待落定、冲突、限频、权限、超时或重试上限等原因。`referenceBasis` 为 UNKNOWN、MATCHED 或 CONFLICT。`referenceCheckedAt`、`referenceNextRetryAt`、`referenceConflictSince` 均为可空时间，`referenceRetryCount` 为首次请求后的发送次数。
  `positions[].quoteConnectionState` 表示独立行情连接状态。诊断接口的 `accountState` 为账户网关状态，`rawCloses`、`tradeTimes` 为原始前收和已配对时间的持仓数。`quoteLink` 包含以下字段，不暴露连接参数。

  | 字段 | 含义 |
  |---|---|
  | state | IDLE、CONNECTING、WAITING_FARM、CONNECTED、RECONNECTING、COOLDOWN 或 CONFLICT |
  | generation、rebuilds、remaining | 连接代次、进程累计重建次数、十分钟内剩余额度 |
  | reason、nextRetryAt | 恢复原因和下次尝试时刻，无值时为空 |
  | connectedAt、farmReadyAt、firstSentAt | 本代握手、行情就绪及首次发送时刻 |
  | lastTicks、closeTicks、timeTicks、detailTicks | 本代 SDK 最新价、前收、成交时间和成交明细回调次数，包含重复和无效值 |
  | discarded、rejected | 未匹配或过期回调数、请求错误回调数 |

  3.5.5 的 `positions[].quoteRecovery` 与 `GET /api/account/quote-diagnostics` 的 `quotes[]` 共用以下字段。快照或尚未建立行情时前者可空，后者可为空数组。
  - `symbol`、`subscriptionMode`（ENHANCED / PLAIN）、`subscriptionGeneration`（进程内代次）、`subscriptionAttempt`（本轮 0～3）。重建间隔内暂停计算涨跌。
  - `lastReceived`、`closeReceived`、`timestampReceived`、`tradeDetailReceived` 记录当前订阅的回调，`firstLastLatencyMs`、`firstCloseLatencyMs`、`firstTimestampLatencyMs`、`firstDetailLatencyMs` 为发送至首次接收的毫秒数，未收到为 null。收到时间戳仍需检查 `pairingStatus`（同 tradeEvidenceSource）。
  - `recoveryStatus` 为 LOADING / READY / WAITING / RECOVERING / RECOVERED / DEGRADED / COOLDOWN / RESTRICTED，`recoveryReason` 为 NONE / NO_TYPE / NO_LAST / NO_CLOSE / NO_TIME / UNPAIRED / FARM / PACING / PERMISSION / REJECTED / SEND_FAILED / NON_REALTIME。`nextRetryAt` 为下一次行情检查或尝试时刻，`droppedCallbacks` 为当前持仓订阅中识别的过期回调数，不含已无处理器的报文。行情恢复状态不代表前收日期核验通过。

  3.5.5 增加 `lastTradeSession`（成交所属美东时段）、`rawClose`（盈透 CLOSE 原值）、`closeChangedAt`（最近数值变化时间，仅诊断）、`referenceDate`（目标常规交易日）、`referenceSource`（IBKR_CLOSE 行情、IBKR_VERIFIED_CLOSE 同一交易日已核实的盈透缓存或 null）、`referenceStatus`（CONFIRMED、PENDING、MISSING、MISMATCH、STALE）。基准状态独立于价格。仅两者都通过时 `referenceReady=true`。后台按合约和日期异步校验，缺失时只复用当前交易日已经与落定日线核对的 CLOSE，`priorClose` 返回所用前收或待核实的行情原值。无数据库写入。
  3.5.4 增加 `priceStatus`、`marketDataType`（1 实时、2 冻结、3 延迟、4 延迟冻结）、`priceSession`、`referenceReady`。
  `lastAt` 与 `lastReceivedAt` 只记录 LAST 接收时间，`lastTradeAt` 来自盈透成交时间，`closeReceivedAt` 为 CLOSE 接收时间，`pnlReceivedAt` 为逐只盈亏接收时间。缺少时段或前收证据时保留原值，`change/changePct` 返回 null。
  与 App 同口径的派生项（3.0.4）：`change` = last − priorClose、`changePct`、`costBasis` = averageCost × quantity（App 的 Cost Basis）、`portfolioPct` = marketValue ÷ money.netLiquidation × 100（App 的 % of Portfolio），缺输入时为 null，均两位小数；
  `marketValue`、`dailyPnl`、`updatedAt` 来自盈透逐只盈亏；**`averageCost`（及 `costBasis`）与 `unrealizedPnl` 在生产实例取盈透账户更新推送**（3.4.6，与 App 同源，约 3 分钟一批；
  加仓当天持仓接口与逐只盈亏会按加仓前的成本给，见 ARCHITECTURE §20.8），数量与持仓不一致或推送没到时退回持仓接口 / 逐只盈亏的原值；开发实例始终用后者。盈透的市值按它自己的估值价算，**不一定等于 last × quantity**（实测 GOOG 估值 344.41、最新价 346.08）。
  `cashEquivalent`；`positionsUpdatedAt` 为持仓列表最近一次变化。金额保留两位小数（格式化，不是计算）。

持仓同步规则：持有而池里没有的加为 HOLDING（库里也没有的先向富途解析建档）；池里是 POOL 的升为 HOLDING、清仓后回 POOL；
池里是 BENCHMARK 的不动（基准不因买卖改变）；其余 HOLDING 清仓后移出池（K 线与基本面保留）；现金管理工具与非美股持仓不算。
快照作业每次都会先同步再对账；生产实例在盈透连上 60 秒后也同步一次（开发实例不自动同步）。

持仓的 `priceSource`：`BAR` 当日 K 线收盘；`SNAPSHOT` 富途快照价（库里没有当日 K 线的持仓兜底；收盘后快照价冻结在当日收盘，只在下一个交易日 04:00 前采用）；`NONE` 缺价。
`cashEquivalent=true` 是配置里的现金管理工具：计入市值，不进池、不参与持仓集合核对。

对账四项，`reconStatus` 取最差：

- `identity`：现金 + 股票市值 + 应计股息 + **应计利息** = 净值，差 ≤ 1 美元 OK、≤ 净值 0.1% WARN、否则 FAIL。缺项按 0 计并在 detail 里注明，净值缺了才判无法核对；detail 会把四项数字都打出来。**应计利息是 3.1.3 补的第四项**：此前现金余额小、它一直是 0，三项相加正好成立，2026-09-28 现金涨到两万多后它变成 1.49，等式差的就是这一项，对账因此误判 WARN、作业记 PARTIAL，而数据本身没错。**已知边界**：盈透分类账还有 13 类其它资产（债券、期权、基金、货币基金、外汇现金、TBill/TBond、认股权证、加密），当前账户全为 0；账上一旦出现其中任意一类，这条等式会以同样方式少算一项；
- `marketValue`：Σ 数量 × 收盘价 对比盈透股票市值，≤ 0.2% OK、≤ 1% WARN、否则 FAIL；有持仓缺价时 WARN；
- `holdings`：持有的股票与池里的 HOLDING 角色一致（基准与现金管理工具不参与），不一致或库里没有该标的时 WARN；快照作业先同步再对账，正常应为 OK；
- `otherAssets`：非股票持仓不参与估值，有就 WARN。

## 入场信号（第 4 期）

判据版本 `sentinel-v1`（四门：趋势 / 定位 / 触发 / 风控，设计见 ARCHITECTURE §18）。每个交易日美东 18:10 评估判定日成分股 ∪ 当前池与持仓（去掉基准），22:00 补偿检查。仅补账本时可补取复权，不调用模型。

3.5.3 起，单只只读试算返回 `rehabReady` 和 `rehabFetchedAt`，未就绪时仅供参考。评估列表、历史及信号详情的评估行保存当时的 `rehabFetchedAt`，历史无证据或从未获取时为空。正式评估要求时间严格晚于判定日美东 16:15，包括历史补跑。否则写 `SKIPPED_REHAB_NOT_READY`，结果、四门、指标和止损为空，不调模型、不发信号。审计关键项 `evaluationRehabReady` 检查跳过，`evaluationRehabCoverage` 核对已判定行的时间。旧记录无证据只计入 `summary.rehabEvidenceUnknown`，`rehabRefreshAnomaly` 提示刷新异常。
价量口径是**结构口径**：以判定日为基准前复权，价格调拆股、合股、送股、分拆、特别股息，不调普通分红；成交量只按股数比例调。

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/signals/evaluate/{symbol}?date=` | 单日判定。`date` 缺省取最近收盘落定的交易日，晚于它 409，非交易日 400。返回 `evaluation`（`status`、`gates[]` 每道门的 `verdict` PASS/FAIL/UNAVAILABLE、`criteria` 判据原文、`values` 代入值；`indicators`、`zones` 支撑区、`hitZone`、`exitPlan` 出场预案、`bonus` 加分项）、`droppedNonTradingDays`（交易日历之外被剔除的 K 线）、`missingTradingDays`、`thresholds` 参数全集 |
| `GET /api/signals/replay/{symbol}?from&to&trades=false&stopAtr&half=false` | 区间回放，默认最近一年、最长 21 年。`days[]` 每天的状态、通过门数、首个未过的门、`outcome`（按边沿与冷却：SIGNAL / NO_SIGNAL / SUPPRESSED_EDGE / SUPPRESSED_COOLDOWN；历史上没有 AI 结论，不含否决层）、收盘、ATR、RVOL、命中区底、止损与止损距离，`gates` 为四门缩写（P 通过 / F 不过 / U 不可判定）；另给 `statusCounts` / `outcomeCounts`。`trades=true` 附每条信号的纸面交易 `trades[]`（次日开盘入场，`reason` STOP / CHANDELIER / TIME / OPEN，`r` 为 R 倍数、未平仓为 null，`mfeR` / `maeR`；价格为收盘落定日口径）；`stopAtr`（默认 2.0）与 `half`（+1R 减半仓）只改纸面交易的出场、不改判定，供同一批信号配对比较，`exitVariant` 写明所用变体 |
| `POST /api/signals/evaluate?date=` | 提交评估作业（写库），返回 `{jobId}`。`date` 缺省取收盘落定日；过去的日期为补跑，产生的信号 `origin=BACKFILL`；晚于收盘落定日 409、非交易日 400、有作业在跑 409。最近落定日重跑保留已判定行。历史补跑可覆盖评估，复权未就绪时保留已有判定，已发信号不动 |
| `GET /api/signals?from&to&status&scope=pool&origin` | 信号列表，默认最近 30 天、只看池与持仓（`scope=all` 含池外），`status` 逗号分隔。每条是 `{signal, base}`：`signal` 的价位为判定日口径（`close`、`stop`、`stopLeg` ATR/ZONE、`riskPerShare`、`plusOneR`、`chandelierStop`、`target`、`rewardRisk`、命中区、`bonus`），`status` NEW / ACKNOWLEDGED / DISMISSED / EXPIRED / VETOED，`expiresOn` 为判定日后第 2 个交易日（该日评估后 NEW 与 ACKNOWLEDGED 过期）；`base` 是 BASE 变体的账本行 |
| `GET /api/signals/{id}` | 信号详情：`signal`、`evaluation`（当天评估行，`detail` 为判定明细）、`fingerprintMatches`（按当前库里数据重算的输入指纹与存档一致与否）、`recomputed`（存档没有明细时现场重算）、`tracks`（两个出场变体）；不存在 404 |
| `POST /api/signals/{id}/status` | body `{"status": "ACKNOWLEDGED" \| "DISMISSED", "note": "..."}`。NEW → ACKNOWLEDGED / DISMISSED、ACKNOWLEDGED → DISMISSED，其余 409 |
| `GET /api/signals/evaluations?date&outcome&gate&scope=all` | 某天的全部评估（回答"为什么没信号"）：状态、`outcome`、`gates` 缩写、通过门数、首个未过的门、`role`（POOL / HOLDING / UNIVERSE）、收盘、ATR、RVOL、区底、止损、`inputFingerprint`；`detail` 只给池与持仓、至少过三门、结果不是 NO_SIGNAL 的存，其余为 null（用单日判定接口现场看）。`outcome` 也接受 SKIPPED_* 状态名，`gate` 按首个未过的门过滤 |
| `GET /api/signals/evaluations/{symbol}?from&to` | 单只评估历史，默认最近 90 天，倒序 |
| `GET /api/signals/ledger?variant&status` | 纸面账本。`stats[]` 按变体（`BASE` 止损 2.0×ATR、`STOP_2_5` 止损 2.5×ATR，都不减半仓）、来源、模型裁决（`ai`：VETO 被否决 / ALLOW 调过模型并放行 / NONE 没有模型结论）分开：总数、未平、待入场、已平、胜率、每笔 R、每笔收益率；`pairedCount` / `pairedMeanReturnDiff` 为同一批已平仓信号上 STOP_2_5 − BASE 的收益率差；`entries[]` 为 `{signal, track}`。账本行 `status` PENDING_ENTRY / OPEN / CLOSED，`exitReason` STOP / CHANDELIER / TIME，价格为判定日口径，未平仓每天从信号日整段重算，`updatedThrough` 为算到的日期。**持有中的行另给当前价与浮动盈亏**（3.1.4 加）：`lastClose` 当前价（与 `entryPrice` 同为判定日口径，由同一个换算折回，持有期间拆股也可直接相减）、`lastCloseDate` 那根 K 线的日期、`unrealizedR` 浮动盈亏 ÷ R。三者只有 `status=OPEN` 才有值——待入场没有成本，已平仓看 `exitPrice` / `rMultiple`。**`lastCloseDate` 可能早于 `updatedThrough`**：标的停牌或缺 K 线时当前价会滞后，所以展示必须连日期一起给。`unrealizedR` 的 R = 判定日收盘 − **本变体**止损，故 BASE 与 STOP_2_5 通常不同（止损由区底腿决定时才相同）；浮动收益率两个变体则必然相同 |
| `GET /api/signals/audit?date=` | 信号审计（收盘巡检第五段）：`evaluationExists` / `coverage`（3.4.0 起按 date 当天有效的目标核对，缺的在 `samples` 里点名）/ `ledgerCurrent` / `trackRehabReady`（待结算标的复权与日线）为关键项（美东 19:00 前缺评估只提示）；`summary.inScope` 和 `summary.outsideScope` 分别给出范围内外评估数，`evaluations` 仍为总数。提示项包括 `approximateScope`（早于首次同步）、`outsideScope`（旧记录保留）、`staleData`（超过目标 2% 才判不过）、`dataQuality`、`signalConsistency`（当天信号与重算后的评估不一致，信号保留）、`aiAnalyses`（当天模型分析里没有结论的次数与原因、证据核对不通过的条数）、`evaluationJob` 为提示项；休市日直接判过 |
| `GET /api/signals/ai-input/{symbol}?date=` | 预览发给模型的输入（不调模型、不计费）：`meta`（行业、所属指数）、`signal`（四门判据原文、支撑区、止损、出场预案）、`technicals`（均线距离、ATR%、RVOL、20/60/250 日涨跌与相对 SPY 超额、52 周位置、最近 15 根日 K）、`valuation`（估值快照、静态市盈率 5 年分位）、`financials`（最近 8 个单季与 3 个年度的白名单科目，金额为百万美元 `*UsdM`；判定日早于今天 7 天以上时只给判定日已公布的期，口径同量化选股的可用日）、`calendarHint`（3.4.8 起以券商财报公告日为准：`source` BROKER_CALENDAR / PERIOD_END_RULE；`lastAnnounced` 判定日收盘价已反映的最近一次公告、`nextScheduled` 之后的第一次（`period`、`date`、`timing`、`tradingDaysAgo` / `tradingDaysAhead`；判定日当天盘前与盘中算已反映，盘后与时段未知算尚未反映、`tradingDaysAhead`=0）；`latestQuarterEnd`、`daysSinceLatestQuarterEnd`；`latestAnnouncedInFinancials` 为 false 表示刚公布的那一季报表还没进库；`note` 文字说明。没有公告日的标的（ETF、选股范围之外）按期末推算并注明）、`profile`、`caveats`。不含任何持仓与账户信息。当天不予判定 409 |
| `GET /api/signals/bars/{symbol}?asOf&from&to` | 画图用的日 K：整段按结构口径换算（跨拆股连续），再折回 `asOf` 那天的价格尺度，与当天的信号价位（止损、+1R、支撑区）对齐。默认 `to` = 收盘落定日、`asOf` = `to`、`from` = `asOf` 往前一年，区间最长 3 年；`asOf` 当天没有 K 线时取之前最近一根定尺度。返回 `[{tradeDate, open, high, low, close, volume}]` |

`status` 取值：`EVALUATED`；`SKIPPED_INSUFFICIENT_BARS`（窗口 600 自然日内少于 260 根）；`SKIPPED_STALE_DATA`（判定日没有 K 线）；
`SKIPPED_DATA_GAP`（对照交易日历缺超过 3 个交易日，停牌空 K 也算缺）；`SKIPPED_CORPORATE_ACTION`（股数变动事件缺比例，等复权因子重拉）。

## 模型第二意见（第 4 期·步骤 4）

模型只有否决权（设计与实测见 ARCHITECTURE §18.8）。18:10 评估作业里，对过了边沿与冷却的候选调用（只在 `trader.ai.signal-veto-enabled=true` 的实例、且是实盘判定；补跑不调）。
否决 = 立场 BEARISH / AVOID 且把握不是 LOW 且至少 2 条核对通过的看空证据；否决的信号状态为 `VETOED`、评估结果为 `BLOCKED_BY_AI`，照样进纸面账本。
失败、拒答、截断、结构非法、预算跳过都按没有结论（`ABSENT`）放行。发给模型的输入不含持仓与账户信息（预览见 `GET /api/signals/ai-input/{symbol}`）。

| 方法与路径 | 说明 |
| --- | --- |
| `POST /api/ai/analyses?symbol&date=` | 手工分析（**同步约 15 秒，会计费**；计入每日上限；同一标的、判定日、提示词、模型、输入哈希已有 OK 的直接复用）。当天不予判定 409。返回落库的一行 |
| `GET /api/ai/analyses?from&to&status&symbol&limit=100` | 按创建日（美东）过滤，默认最近 7 天，倒序 |
| `GET /api/ai/analyses/{id}` | 一次分析：`purpose`（SIGNAL_VETO / MANUAL）、`signalId`、`promptVersion`、`model`、`reasoningEffort`、`inputHash`、`input`（发给模型的 JSON）、`status`（OK / REFUSED / TRUNCATED / INVALID / FAILED / SKIPPED_BUDGET / FAILED_DATA）、`judgment`（`stance`、`confidence`、`summary`、`bullEvidence[]` / `bearEvidence[]` 每条 `{field, value, point}`、`risks`、`dataGaps`、`vetoReason`）、`outputText`、`verdict`（VETO / ALLOW / ABSENT）与 `verdictReason`、`checks`（逐条证据核对）、`verifiedBear`（3.5.2 起是核对通过的看空证据里**不同字段**的个数，不是条数）/ `unverified`、`error`、token 用量（输入含缓存命中、输出含推理）与耗时；不存在 404 |
| `GET /api/ai/usage?from&to` | `settings`（是否配置密钥、模型、开关、每日上限、作业时长预算、推理强度、提示词版本；不含密钥）+ `days[]` 按美东自然日汇总：行数、实际调用次数、OK、失败、预算跳过、否决、各类 token |

## 分部估值 SOTP（第 5 期）

把一家公司按业务线拆开估值：每条业务线 量 × 价 = 营收 → × 净利率 = 净利 → × 本益比 = 业务价值；
目标年股价 =（Σ 业务价值 + 目标年净现金）÷ 目标年股数，再按要求回报率**折回基准日**才能和现价比。
设计与实测见 ARCHITECTURE §21。

**这组接口不预测、不给建议，也不联动入场信号与纸面账本。** 券商只给合并报表，没有分部量价、没有一致预期，
所以各业务线的假设必须使用者自己填；系统负责自动带入公司级底座、做算术、做一致性核对（净利率口径、单因子敏感度、反推）。

口径约定：`netMargin` 与 `discountRate` 都收**小数**（7% 传 0.07），写成百分数直接 400；
三个情景 `BEAR` / `BASE` / `BULL` 缺一不可（期权型业务单点估值没有意义）；每条业务线的 `scopeNote` 必填，用来挡重复计算。

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/valuation/sotp/{symbol}/inputs` | 自动带入的底座：现价与日期；`shares` **三种口径都给、不替使用者选**（券商流通股、市值 ÷ 现价、归母净利 ÷ 稀释每股收益；2026-09-19 实测 TSLA 39.5 亿 vs 35 亿对不上，差额未核实）；`netCash`（现金及短投 − 短期借款 − 长期借款，**融资租赁单列、默认不计入**，带取自哪一期）；TTM 营收与归母净利（只认期别带 `/Q` 的四个季报——年报与四季报期末是同一天）；`netMarginTtm`（小数）；`peMedian`（近 5 年日 K 市盈率**正值**中位数，0 是无数据不是真值）；`applicability`（APPLICABLE / CAUTION / NOT_APPLICABLE + 逐条原因：取不到财报、亏损、金融业该用 PB+ROE、REITs 该用 FFO）|
| `GET /api/valuation/sotp/{symbol}` | 该标的已存的方案，按更新时间倒序，每套都带底座与算好的结果。`asOf` 是存下来的估值基准日（原样回显），`valuedAt` 是**本次实际折算到的日期** = 现价所属交易日与 `asOf` 中较晚的那个；3.1.2 前一律按冻结的 `asOf` 折现却拿今天的现价比涨跌幅，两个日期对不上，方案存得越久偏差越大 |
| `POST /api/valuation/sotp/calc/{symbol}` | 试算，**不落库**。请求体同下 |
| `POST /api/valuation/sotp/{symbol}` | 保存 / 更新（按 `name` 覆盖，同一标的下唯一）。请求体：`{name, asOf, targetYear, discountRate, targetShares, targetNetCash, note, segments:[{name, scopeNote, cases:{BEAR:{volume,price,netMargin,pe}, BASE:{…}, BULL:{…}}}]}` |
| `DELETE /api/valuation/sotp/{id}` | 删一套；不存在 404 |

返回的 `result`：`horizonYears` / `discountFactor`；`scenarios` 三个情景各给逐业务线价值、业务价值合计、股权价值、
目标年股价、**折回基准日的股价**与相对现价的涨跌幅；`sensitivities` 单因子敏感度（只动一条、其余保持基准，按摆幅倒序）；
`marginCheck`（基准情景的隐含合并净利率 vs 最近一期实际，偏离超过 10 个百分点 `ok=false`）；
`reverse` 反推（现价按要求回报率隐含的目标年股价、市值、按本益比基准倒推的所需净利与所需年化增长）——**缺本益比基准时整个为 null，不硬编倍数**。

## 量化选股（第 6 期）

按估值、成长、盈利能力、动能四个因子，在 GICS 板块内按百分位给 521 只里的普通股打分（设计见 ARCHITECTURE §25）。
**独立功能，与入场信号互不相干**：表以 `selection_` 开头，不读写信号的任何数据。模型版本 `F1`（参数随版本固定在代码里）。

| 方法与路径 | 说明 |
| --- | --- |
| `POST /api/selection/backfill?part=&symbols=&force=` | 输入回补（异步作业 `SELECTION_BACKFILL`，返回 `{jobId}`）。`part` 取 `types`（盈透合约明细的证券类型 stockType：COMMON / ADR / REIT / NY REG SHRS；ADR、NY REG SHRS、REIT 与查不到的不纳入打分）/ `prices`（盈透拆股调整日线 2016 起 + 与富途日 K 的接缝核对；富途日 K 已早于 2016 的标的记 SKIPPED）/ `valuation`（富途估值历史 PE、PB、PS，`Year10`）/ `earnings`（富途财报公告日，只有最近 20 季、含未来预定日期）/ `financials`（富途季报 × 50 期：利润表、资产负债表、现金流量表，写进共用财报表）。`symbols` 逗号分隔、缺省为全部范围（成分股 ∪ 池 ∪ 持仓里的普通股），给了范围外的代码直接 400；逐只记进度，**续跑跳过 OK / EMPTY / SKIPPED、只重取 FAILED、PENDING（暂时取不了，如富途日 K 还没到）与没取过的**，`force=true` 全部重取；周作业每周对各部分跑一次「只补缺的」，新进成分股由此补齐。网关断线时整批停下（作业记 PARTIAL），不把后面的都记成失败 |
| `GET /api/selection/inputs` | 输入覆盖报告（6.1 验收用）：范围只数；四个部分各状态的只数与「没取过」的只数；FAILED / EMPTY 明细；盈透日线覆盖；接缝通过数；估值覆盖与**估值历史 vs 估值快照**同日核对（PE、PB 各自不一致的条数与样本）；公告日与季报的匹配（近 4 年季报期数、对上的期数、晚于法定期限规则的期数与样本、期末到公告的天数中位数）；季报深度（最早一季早于 2016-03-31 的只数、不够深的样本） |
| `GET /api/selection/scores?date=&sector=&rating=` | 某天全表（默认最近一个评分日），按合成分从高到低、未评级的排后面。每行：板块、`exclusion`（SECURITY_TYPE / NO_SECTOR / SECTOR_TOO_SMALL / PRICE_BELOW_MIN / NO_PRICE / INSUFFICIENT_HISTORY）与说明、四个因子分、合成分、合成分百分位、`rating`（STRONG_BUY / BUY / HOLD / SELL / STRONG_SELL，强制分布 10/20/40/20/10）、`sbStreak`（连续 STRONG_BUY 的交易日数）、`metrics`（JSON：`{指标: [原值, 板块内百分位]}`）、`fingerprint`（输入指纹） |
| `GET /api/selection/days?limit=` | 最近的评分日，从新到旧（默认 60 个，上限 5000）；前端日期选择与「与上一个评分日对比」用 |
| `GET /api/selection/scores/{symbol}?from=&to=` | 单只历史，默认最近一年；不在范围内的代码 404 |
| `GET /api/selection/audit?date=` | 量化选股审计（统一审计结构，`check-daily.sh` 第六段）：关键项 `scored`（当天有评分）、`ratedShare`（可评级 ≥ 当天评分只数的 80%）、`valuationFresh`（当天评分的标的有估值 ≥ 90%；3.5.2 起分母是当天实际评分的集合，不再是今天的范围）；附评级分布、排除原因、各板块评级只数、接缝通过数、已知偏差 3.4.6 起另有非关键项 `financialsComplete`（季报到齐：公告后 45 天内未齐的续取个数；超过 45 天仍缺的逐只列出缺哪几类报表）。 |
| `POST /api/selection/score?date=` | 重算某一天（异步作业 `SELECTION_SCORE`，只打分）。不是交易日或还没收盘落定的日子 400 |
| `POST /api/selection/replay?from=&to=` | 历史重放（异步 `SELECTION_REPLAY`）：逐个交易日打分落库，`sbStreak` 按日期顺序接续，只到已收盘落定的那天 |
| `POST /api/selection/daily?date=` | 每日作业（异步 `SELECTION_DAILY`）：估值快照续接 → 近 6 天发了财报的补取最近 4 季季报与近 3 个月估值 → 打分 → 模拟交易重算；定时任务美东 18:30，22:30 缺评分才补跑全套，只有模拟交易落后时仅补算模拟 |
| `GET /api/selection/seams?failedOnly=` | 接缝核对明细：盈透 conId、盈透与富途各自起止、重叠天数、比较对数、达标对数、最大单日收益差、是否通过。通过 = 比较 ≥ 60 对且 ≥ 95% 的对收益差 < 0.1%（股数变动除权日不比） |

### 量化选股·模拟交易（3.4.0）

验证选股准不准用的纸面账户（设计见 ARCHITECTURE §26）：**不下单、不连网关**，只用收盘后的日 K 记账。规则版本 `sim-v1`，写死在代码里：
模拟资金 50 万美元；**等权**（每笔名义 = (初始资金 + 已实现盈亏) ÷ 10，受可用现金限制，整股）；只有最新评分日合成分前 10 名能加，同一只同时一笔、最多 10 笔（含待成交）；
入场 = 点击之后的第一个开盘价（开盘已不高于止损则取消）；止损 = 入场信号第四门的公式，距离超过 10% 封顶；盘中触及 +1R 后启用吊灯止损；
**收盘 ≤ 有效止损时按收盘自动平仓**；止盈目标 = 上方最近压力区的区底，没有或开盘已越过时 = 入场 + 2R，**到价只提示**；手动平仓 = 点击之后的第一个开盘价；不计成本、价格不含普通分红。
价格都是评分日口径（持有期拆股时价与股数同比换算，金额不变）。比例字段为小数。

| 方法与路径 | 说明 |
| --- | --- |
| `GET /api/selection/sim` | 概况：`rules`（规则原文）、`account`、`startDate`（第一笔入场日）、`cash`、`positionsValue`（各笔最近收盘）、`equity`、`realized`、`unrealized`、`totalReturn`、`spySinceStart`、`markedThrough`（持仓估值里最早的收盘日）、各状态笔数、`targetAlerts`（已触及止盈目标、还没请求平仓的笔数）、`candidates`（最新评分日前 10 名：`state` 为 AVAILABLE / ACTIVE / FULL）；**3.4.1 起**有 `criteria`（「稳定盈利」判据，ARCHITECTURE §26.8，按逐日权益表最近一个收盘算：`start`、`asOf`、`days`、`accountReturn`、`annualized`（天数为 0 时 null）、`spyReturn`、`annualizedMet`（≥ 6%）、`beatSpy`（打平不算，SPY 缺失为 null）、`observationMet`、`observationEnds`、`verdict` = NOT_STARTED / OBSERVING / PASS / FAIL / UNDETERMINED） |
| `GET /api/selection/sim/preview?symbol=` | 加入前预览（不写库），成功返回 `rehabReady=true`、`rehabFetchedAt`、`setupFingerprint`。评分日未落定或复权未就绪返回 409。其他字段：`setup`（评分日收盘、ATR、公式止损、实际止损与来源 `leg` = ATR / ZONE / CAP、压力区底）、`plannedEntryDate`、按评分日收盘估的股数与名义。不在前 10 名 400，已在池或池满 409，评分日判定不了（K 线不足、缺口、口径换算失败）409 |
| `POST /api/selection/sim/trades?symbol=&setupFingerprint=` | 使用预览指纹加入（PENDING_ENTRY）。缺参数 400，事务内重算不一致 409，需重新预览。返回这一笔 |
| `POST /api/selection/sim/trades/{id}/close?note=` | 持有中的：记平仓请求，点击之后的第一个开盘价成交，`closeKind` = TAKE_PROFIT（触及过止盈目标）或 MANUAL；入场开盘之前的：直接撤销（CANCELLED）；已过入场开盘、作业还没记成持有的：记平仓请求。重复请求、已平仓或已取消 409 |
| `GET /api/selection/sim/trades?status=` | 逐笔，含加入时的 `setupRehabFetchedAt` 和 `setupFingerprint`（旧记录可空），按加入时间倒序；`status` 取 pending_entry / open / closed / cancelled。字段：加入时的评分（日期、名次、评级、合成分）、定下的价位（`setupClose`、`setupAtr`、`formulaStop`、`stop`、`stopLeg`、`resistance`）、入场（日期、价、股数）、`plusOneR`、`target` 与 `targetSource`（RESISTANCE / FALLBACK_2R）、`targetHitDate`、`activeStop` 与 `chandelierActive`、平仓请求、结果（`exitReason` = STOP / CHANDELIER / TAKE_PROFIT / MANUAL、`pnl`、`returnPct`、`rMultiple`、`mfeR`、`maeR`）、持有中的 `lastClose` / `lastCloseDate` / `unrealizedPnl`、`spyReturn` 与 `excessReturn`（SPY 同一持有期）、影子变体（不做手动平仓、只按止损走：`shadowStatus`、`shadowPnl` 等）、`updatedThrough` |
| `GET /api/selection/sim/trades/{id}` | `{trade, events}`：一笔与它的留痕。不存在 404 |
| `GET /api/selection/sim/events?limit=` | 留痕（ADDED / FILLED / CANCELLED / TARGET_HIT / CLOSE_REQUESTED / CLOSED / WEEKLY_REPORT / WEEKLY_REGENERATED），新的在前 |
| `GET /api/selection/sim/equity?from=&to=` | 逐日权益（收盘后的现金、持仓市值、权益、持仓笔数），默认最近一年 |
| `GET /api/selection/sim/weekly?limit=` | 周报列表，新的在前，不带正文（`report` 为 null） |
| `GET /api/selection/sim/weekly/{weekEnd}` | 某周周报（`weekEnd` = 该周最后一个交易日），`report` 是 JSON 对象：周初 / 周末权益、本周盈亏与收益、累计收益、本周已实现与周末浮动、SPY 本周与自开始以来、范围等权本周（`universeCount` 只数）、最大回撤、本周平仓逐笔（含影子）、累计已平仓汇总（`n`、胜负、平均收益、平均超额、手动平仓 − 影子的配对差与配对数）、周末持仓（**按周末那天的收盘估值**）、`generatedThrough`、固定说明；**3.4.1 起**带 `criteria`（截至周末，字段同概况；之前生成的周报没有）。没有 404 |
| `POST /api/selection/sim/weekly?weekEnd=&force=` | 生成周报（异步 `SELECTION_SIM_WEEKLY`）：先重算到最近收盘落定日；缺省为最近一个已收盘落定的交易日所在周，那周还没结束 400；已有的不覆盖，`force=true` 覆盖并留痕。定时任务周六美东 10:00 |
| `POST /api/selection/sim/update?through=` | 重算（异步 `SELECTION_SIM`）：未完结的逐笔（含影子还没平仓的）从加入时的价位整段重算到 `through`（缺省 = 最近一个已收盘落定的交易日），**只往前走**；待成交的轮到入场日按等权定股数（同一天按请求先后分现金，买不起 1 股的取消并说明）；再补逐日权益。每日作业（18:30）打分之后也会跑一次，22:30 补偿检查发现没算到当天会补跑 |

结算时检查 `simRehabReady`（实际账户关键项）。复权或落定日线不足则整批暂停，不更新交易、事件或权益。独立影子只更新影子数据与进度，`shadowRehabReady` 和 `shadowUpdated` 为提示项。

审计：`GET /api/selection/audit` 增加 `simUpdated`（有需要算的笔数时为关键项：持有中的与入场日不晚于审计日的待成交都已算到审计日；3.4.2 起入场日在后的待成交不计入）与 `simTargetHits`（提示项：触及止盈目标、等你决定是否平仓的笔数与清单）。

## 实时报价（第 2 期·步骤 2，不落库）

报价里有三个价格字段，别混用：`price` 是按时段取的有效价，`rthPrice` 是常规时段价（盘前盘后冻结在上个收盘），
`lastClose` 是券商给的"昨收"。**盘前盘后 `lastClose` 不随时段推进**，仍是上一个常规时段的前收，
展示基准用 `referenceClose`。常规时段按 `lastClose`，扩展时段按最近常规收盘 `rthPrice`。夜盘价量明确为零且收盘日匹配时显示无成交，涨跌为零。夜盘缺子结构、时段证据不足或基准冲突时涨跌为空。盘前、盘后无成交且收盘日匹配时延续原规则，盘前涨跌为零，盘后保留常规收盘相对昨收的涨跌。

`GET /api/market/session`（3.5.4）返回美东时区 `zone`、`serverTime`、`marketDate`、`session`、`sessionTradeDate`、`lastRegularTradeDate`、`lastRegularClose`、`nextRegularOpen`、`nextTransition`、`halfDay`、`calendarReady`、`exchangeSession`、`futuSession`、`ibkrSession`、`sessionStart`、`ibkrStart`。时间为绝对时刻，日期按美东。夜盘归入相邻的下一交易日，半日标志随该交易日。日历不可用返回 UNKNOWN。盈透 WEEKEND 仅是观察窗口。

报价的 `source` 为 FUTU，`marketState` 是富途原始状态，`sessionTradeDate` 为时段归属日，`sessionVolume` 与常规量 `volume` 分开。推送接收时间 `receivedAt`、基础报价时间 `quoteTime`、有效性确认时间 `confirmedAt` 含义不同。两家共用 `priceStatus` 枚举 LIVE、NO_TRADE、UNCONFIRMED、STALE、SUSPENDED、UNAVAILABLE、DELAYED、FROZEN、DELAYED_FROZEN。

| 接口 | 说明 |
| --- | --- |
| `GET /api/quotes` | 缓存里的全部最新报价 |
| `GET /api/quotes/{symbol}` | 单个；未订阅或尚未收到推送 → 404 |
| `GET /api/quotes/stream` | SSE：`event: quotes`（数组，只含上一帧后变过的）每秒最多一帧；`event: status` 每 15 秒；移除报价触发 `event: reset`，清空旧集合后接收剩余全量，空集合不再发 quotes。连接 30 分钟超时，客户端自动重连 |
| `GET /api/quotes/status` | enabled / paused / desired / subscribed / deferredUnsubscribe / quota（usedQuota、remainQuota、byType）/ cached / totalPushes / pushesLastMinute / lastPushAt / streamClients / priceStatuses（按状态计数）/ lastError |
| `GET /api/quotes/subscriptions` | 轻量的订阅集合状态：desired / subscribed / paused（不含额度与推送统计，那些看 `/status`） |
| `POST /api/quotes/subscriptions/reconcile` | 对账：期望 = 池 ∪ 持仓；返回 desired / subscribed / added / removed / deferred / error |
| `POST /api/quotes/subscriptions/pause` / `resume` | 暂停（反订阅全部、清缓存）/ 恢复 |

报价字段：`instrument, session(PRE|RTH|AFTER|OVERNIGHT|CLOSED|UNKNOWN), price, change, changeRate(百分数), open, high, low, rthPrice, lastClose, volume, turnover, preMarket{price,change,changeRate,volume}, afterMarket{…}, overnight{…}, quoteTime, receivedAt, suspended`。`price/change/changeRate` 是按时段取的有效价。

## Actuator

- `GET /actuator/health` — `{"status":"UP"}`，含各组件明细；组件 `gateways` 在有网关启用但未连接时为 `DEGRADED`，总状态随之为 `DEGRADED`，HTTP 仍是 200。
- `GET /actuator/info` — build-info（版本、构建时间）。
- `POST /actuator/shutdown` — 仅本机开发与生产外置配置开启，供 `run-local.sh stop` / `bin/trader.sh stop` 使用。
