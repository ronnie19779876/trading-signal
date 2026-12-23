#!/usr/bin/env python3
"""
Generates the Postman collection and environment files (Collection v2.1). The endpoint list is maintained
only in ENDPOINTS below; when adding/changing a REST endpoint, edit it here and re-run:

    python3 docs/postman/build_collection.py

Output:
    trading-signal.postman_collection.json          the collection (with test assertions for every request)
    trading-signal.dev.postman_environment.json     local dev instance (baseUrl 127.0.0.1:8083)
    trading-signal.prod.postman_environment.json    production instance (local port after the SSH tunnel, default 8093)

WARNING: the environment files hold only baseUrl and example parameters -- never any password, host name or
account number. Do not edit the generated JSON by hand.
"""
import json
import os

OUT_DIR = os.path.dirname(os.path.abspath(__file__))
NAME = "trading-signal"

# Common test-script snippets
T_200 = ['pm.test("HTTP 200", () => pm.response.to.have.status(200));']
T_JSON = ['const body = pm.response.json();']

ENDPOINTS = [
    {
        "folder": "系统",
        "items": [
            {
                "name": "系统信息",
                "method": "GET",
                "path": "/api/system/info",
                "desc": "版本、环境、数据库、两家网关状态、AI 配置状态。所有字段可公开展示。",
                "tests": T_200 + T_JSON + [
                    'pm.test("有版本与环境", () => { pm.expect(body.version).to.be.a("string"); pm.expect(body.environment).to.be.oneOf(["DEV","PROD","未声明"]); });',
                    'pm.test("两家网关", () => { pm.expect(body.gateways).to.have.lengthOf(2); pm.expect(body.gateways[0].broker).to.eql("IBKR"); pm.expect(body.gateways[1].broker).to.eql("FUTU"); });',
                    'pm.test("数据库已启用且标记与环境一致", () => { pm.expect(body.database.enabled).to.eql(true); pm.expect(body.database.marker).to.eql(body.environment); });',
                ],
            },
        ],
    },
    {
        "folder": "网关",
        "items": [
            {
                "name": "网关状态列表",
                "method": "GET",
                "path": "/api/gateways",
                "desc": "两家网关的状态视图：state / detail / 心跳 / 重连次数 / facts。",
                "tests": T_200 + T_JSON + [
                    'pm.test("两家网关", () => pm.expect(body).to.have.lengthOf(2));',
                    'body.forEach(g => pm.test(`${g.broker} 状态合法：${g.state}`, () => pm.expect(g.state).to.be.oneOf(["DISABLED","DISCONNECTED","CONNECTING","CONNECTED","RECONNECTING","ERROR"])));',
                    'body.filter(g => g.enabled).forEach(g => pm.test(`${g.broker} 已启用则应 CONNECTED（当前 ${g.state}：${g.detail}）`, () => pm.expect(g.state).to.eql("CONNECTED")));',
                    'body.filter(g => g.state === "CONNECTED").forEach(g => pm.test(`${g.broker} 心跳在 90 秒内`, () => pm.expect(Date.now() - Date.parse(g.lastHeartbeatAt)).to.be.below(90000)));',
                    'pm.test("facts 不含主机/端口/账户号", () => body.forEach(g => Object.values(g.facts).forEach(v => { pm.expect(String(v)).to.not.match(/\\b(\\d{1,3}\\.){3}\\d{1,3}\\b/); pm.expect(String(v)).to.not.match(/\\bU\\d{7,8}\\b/); })));',
                ],
            },
            {
                "name": "单个网关状态",
                "method": "GET",
                "path": "/api/gateways/{{broker}}",
                "desc": "broker 取 ibkr / futu（环境变量 broker）。",
                "tests": T_200 + T_JSON + [
                    'pm.test("broker 匹配", () => pm.expect(body.broker.toLowerCase()).to.eql(pm.environment.get("broker").toLowerCase()));',
                ],
            },
            {
                "name": "账户列表（脱敏）",
                "method": "GET",
                "path": "/api/gateways/{{broker}}/accounts",
                "desc": "已连接时返回账户数组，账户号脱敏为前两位 + *****；未连接返回 503 GATEWAY_NOT_CONNECTED。",
                "tests": [
                    'pm.test("200 或 503", () => pm.expect(pm.response.code).to.be.oneOf([200, 503]));',
                    'if (pm.response.code === 200) { const body = pm.response.json(); pm.test("至少一个账户且已脱敏", () => { pm.expect(body.length).to.be.above(0); body.forEach(a => pm.expect(a.maskedId).to.match(/^.{2}\\*{5}$/)); }); }',
                    'if (pm.response.code === 503) { pm.test("未连接的错误码", () => pm.expect(pm.response.json().code).to.eql("GATEWAY_NOT_CONNECTED")); }',
                ],
            },
            {
                "name": "合约查询（盈透）",
                "method": "GET",
                "path": "/api/gateways/ibkr/instruments",
                "query": [{"key": "symbol", "value": "{{symbol}}"}],
                "desc": "reqContractDetails：返回 conId、名称、primaryExchange、minTick、时区、交易时段。查无此标的返回 []。",
                "tests": [
                    'pm.test("200 或 503", () => pm.expect(pm.response.code).to.be.oneOf([200, 503]));',
                    'if (pm.response.code === 200) { const body = pm.response.json(); pm.test("有合约且带 conId 与 minTick", () => { pm.expect(body.length).to.be.above(0); pm.expect(body[0].brokerRef).to.be.a("string"); pm.expect(body[0].minTick).to.be.above(0); }); }',
                ],
            },
            {
                "name": "合约查询（查无此标的）",
                "method": "GET",
                "path": "/api/gateways/ibkr/instruments",
                "query": [{"key": "symbol", "value": "ZZZZNOSUCH"}],
                "desc": "盈透错误 200（No security definition）映射为空数组。",
                "tests": [
                    'pm.test("200 或 503", () => pm.expect(pm.response.code).to.be.oneOf([200, 503]));',
                    'if (pm.response.code === 200) { pm.test("空数组", () => pm.expect(pm.response.json()).to.eql([])); }',
                ],
            },
            {
                "name": "合约查询（富途不支持 → 400）",
                "method": "GET",
                "path": "/api/gateways/futu/instruments",
                "query": [{"key": "symbol", "value": "AAPL"}],
                "desc": "本期只有盈透实现参考数据端口。",
                "tests": [
                    'pm.test("HTTP 400", () => pm.response.to.have.status(400));',
                    'pm.test("PARAM_INVALID", () => pm.expect(pm.response.json().code).to.eql("PARAM_INVALID"));',
                ],
            },
            {
                "name": "手工断开",
                "method": "POST",
                "path": "/api/gateways/{{broker}}/disconnect",
                "desc": "断开并停止重连。断开后看「网关状态列表」应为 DISCONNECTED，/actuator/health 为 DEGRADED（HTTP 仍 200）。",
                "tests": T_200 + T_JSON + [
                    'pm.test("状态为 DISCONNECTED 或 DISABLED", () => pm.expect(body.state).to.be.oneOf(["DISCONNECTED","DISABLED"]));',
                ],
            },
            {
                "name": "手工连接",
                "method": "POST",
                "path": "/api/gateways/{{broker}}/connect",
                "desc": "发起连接（异步）。几秒后看「网关状态列表」应回到 CONNECTED；未启用的网关返回 400。",
                "tests": [
                    'pm.test("200 或 400（未启用）", () => pm.expect(pm.response.code).to.be.oneOf([200, 400]));',
                    'if (pm.response.code === 200) { pm.test("状态为 CONNECTING/RECONNECTING/CONNECTED", () => pm.expect(pm.response.json().state).to.be.oneOf(["CONNECTING","RECONNECTING","CONNECTED"])); }',
                ],
            },
            {
                "name": "最近连接事件",
                "method": "GET",
                "path": "/api/gateways/events",
                "query": [{"key": "limit", "value": "20"}],
                "desc": "gateway_event 表最近 N 条：CONNECTED / RECONNECTED / DISCONNECTED / ERROR。",
                "tests": T_200 + T_JSON + [
                    'pm.test("是数组", () => pm.expect(body).to.be.an("array"));',
                    'body.forEach(e => pm.test(`事件类型合法：${e.broker} ${e.event}`, () => pm.expect(e.event).to.be.oneOf(["CONNECTED","RECONNECTED","DISCONNECTED","ERROR"])));',
                ],
            },
            {
                "name": "未知券商 → 400",
                "method": "GET",
                "path": "/api/gateways/xyz",
                "desc": "参数错误的统一响应 { code, message }。",
                "tests": [
                    'pm.test("HTTP 400", () => pm.response.to.have.status(400));',
                    'pm.test("PARAM_INVALID", () => pm.expect(pm.response.json().code).to.eql("PARAM_INVALID"));',
                ],
            },
        ],
    },
    {
        "folder": "行情（第 2 期）",
        "items": [
            {"name": "覆盖统计 + 额度 + 运行中的作业", "method": "GET", "path": "/api/bars/coverage",
             "desc": "K 线行数/标的数/最早最新交易日、全量/池/持仓规模、历史额度、运行中的作业。",
             "tests": T_200 + T_JSON + ['pm.test("有 rows 与 quota", () => { pm.expect(body.rows).to.be.a("number"); pm.expect(body.quota).to.exist; });']},
            {"name": "日线数据审计（收盘后必查）", "method": "GET", "path": "/api/bars/audit",
             "desc": "paperBars 核对纸面交易日线。默认审最近一个应有收盘 K 的交易日：完整性（全量∪池∪持仓当天都有 K 线）、字段合理性、前收连续性（漏日）、复权因子新鲜度、同步错误、增量作业、网关。ok=true 才算过。",
             "tests": T_200 + T_JSON + ['pm.test("审计通过 ok=true（失败时看 checks）", () => pm.expect(body.ok, JSON.stringify(body.checks.filter(c => !c.ok))).to.eql(true));']},
            {"name": "幽灵 K 线订正（先试跑）", "method": "POST", "path": "/api/bars/cleanup/phantom", "query": [{"key": "apply", "value": "false"}],
             "desc": "列出落在交易日历之外的 K 线（券商在美股假日给过脏数据：成交额 0、价格离谱）。apply=false 只试跑，确认清单无误后再改 true 真删。"
                     "只删试跑列出来的那些，一次最多 200 条：found 是总数、listed（= bars 长度）是本次列出也是本次最多会删的条数、"
                     "deleted 只可能是 0 或 listed、remaining 是删完还剩多少；found > listed 时再跑一轮。",
             "tests": T_200 + T_JSON + ['pm.test("试跑不应删除", () => { pm.expect(body.applied).to.eql(false); pm.expect(body.deleted).to.eql(0); });',
                                        'pm.test("三个数字自洽", () => { pm.expect(body.listed).to.eql(body.bars.length); '
                                        'pm.expect(body.found).to.be.at.least(body.listed); pm.expect(body.remaining).to.eql(body.found - body.deleted); });']},
            {"name": "交易日历回补（异步作业）", "method": "POST", "path": "/api/bars/calendar/backfill",
             "desc": "券商只能给到约 2016-09（实测请求 21 年与 27 年返回相同），更早的从池/持仓/基准的日 K 线反推。幂等。",
             "tests": T_200 + T_JSON + ['pm.test("有 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
            {"name": "交易日历", "method": "GET", "path": "/api/bars/calendar", "query": [{"key": "from", "value": "2026-01-01"}, {"key": "to", "value": "2026-12-31"}],
             "desc": "交易日列表；source=FUTU 券商给的，DERIVED 从日 K 线反推。",
             "tests": T_200 + T_JSON + ['pm.test("是数组且来源合法", () => { pm.expect(body).to.be.an("array"); body.forEach(d => pm.expect(d.source).to.be.oneOf(["FUTU","DERIVED"])); });']},
            {"name": "缺口深扫", "method": "GET", "path": "/api/bars/gaps", "query": [{"key": "limit", "value": "20"}],
             "desc": "对照交易日历找缺失的交易日。已知：NBIS 因停牌缺 664 天、SPY 券商缺数 26 天，都补不回来。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "历史额度", "method": "GET", "path": "/api/bars/quota", "desc": "富途历史 K 线额度（7 天滚动）。",
             "tests": T_200 + T_JSON + ['pm.test("used/remain", () => { pm.expect(body.used).to.be.a("number"); pm.expect(body.remain).to.be.a("number"); });']},
            {"name": "同步成分股（异步作业）", "method": "POST", "path": "/api/universe/sync",
             "query": [{"key": "force", "value": "false"}],
             "desc": "Wikipedia 标普 500 + 纳指 100 → instrument / index_constituent，SPY 交叉核对，富途静态信息解析。返回 jobId；已有作业在跑 → 409。"
                     "⚠ 单次退出数守护：某指数退出数超过 max(5, 现有成员 5%) 时整个指数跳过、一条都不改，作业记 PARTIAL。"
                     "确认来源无误（如纳指 12 月年度重构）后改 force=true 重跑。",
             "tests": ['pm.test("200 或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));',
                       'if (pm.response.code === 200) { pm.environment.set("jobId", pm.response.json().jobId); }']},
            {"name": "CSV 导入成分股（兜底，同步执行）", "method": "POST", "path": "/api/universe/import", "body": "",
             "query": [{"key": "force", "value": "false"}],
             "desc": "text/plain，每行 index_code,symbol[,name]，只在 Wikipedia 同步失败时用。⚠ 按指数整体替换：清单里没有的现任成分股会被记为退出，"
                     "所以要给该指数的完整清单。残缺清单会被退出数守护整体挡下（error 里写明退出数与阈值），确认无误后改 force=true。"
                     "示例请求体故意留空（解析不出任何行，什么都不改）。",
             "tests": ['pm.test("200 或 400", () => pm.expect(pm.response.code).to.be.oneOf([200, 400]));']},
            {"name": "作业列表", "method": "GET", "path": "/api/jobs", "query": [{"key": "limit", "value": "10"}],
             "desc": "running = 当前作业与进度；recent = job_run 最近 N 条。",
             "tests": T_200 + T_JSON + ['pm.test("recent 是数组", () => pm.expect(body.recent).to.be.an("array"));']},
            {"name": "作业详情", "method": "GET", "path": "/api/jobs/{{jobId}}", "desc": "按 id 看状态与摘要。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "全量标的列表", "method": "GET", "path": "/api/universe", "query": [{"key": "index", "value": "SP500"}],
             "desc": "index=SP500|NDX100，role=POOL|HOLDING|BENCHMARK 可筛选。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "单个标的", "method": "GET", "path": "/api/universe/{{symbol}}", "desc": "含所属指数、行业、池角色、K 线覆盖。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "加入标的池（触发深度回补）", "method": "POST", "path": "/api/pool/{{symbol}}", "query": [{"key": "role", "value": "POOL"}],
             "desc": "role=POOL|BENCHMARK。HOLDING 由盈透持仓自动维护，手工传 role=HOLDING → 409。加入后自动排深度回补作业（20 年，占 1 个历史额度）；池满或作业冲突 → 409。",
             "tests": ['pm.test("200 / 404 / 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 404, 409]));']},
            {"name": "标的池", "method": "GET", "path": "/api/pool", "desc": "POOL + HOLDING + BENCHMARK 及各自的 K 线覆盖。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "移出标的池", "method": "DELETE", "path": "/api/pool/{{symbol}}", "desc": "K 线保留，只移除池成员。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "全量轮转拉 K 线（异步，约 8 分钟）", "method": "POST", "path": "/api/bars/refresh/universe", "query": [{"key": "count", "value": "1000"}],
             "desc": "订阅 → getKL(count) → 反订阅，零历史额度。count=1000 首拉、10 增量。",
             "tests": ['pm.test("200 或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
            {"name": "深度回补一只（异步，占额度）", "method": "POST", "path": "/api/bars/backfill/{{symbol}}",
             "desc": "requestHistoryKL 2006 年起分页 + 复权因子。",
             "tests": ['pm.test("200 / 404 / 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 404, 409]));']},
            {"name": "深度回补所有待补的池/持仓（异步）", "method": "POST", "path": "/api/bars/backfill", "desc": "按额度依次回补，额度用尽即停并标 PARTIAL。",
             "tests": ['pm.test("200 或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
            {"name": "复权因子刷新（异步；all=true 全量约 5 分钟）", "method": "POST", "path": "/api/bars/rehab/refresh", "query": [{"key": "all", "value": "false"}],
             "desc": "all=false：池、持仓、基准、未结束纸面交易以及到期轮转标的；all=true：全量。限频 60/30s，不占历史额度。",
             "tests": ['pm.test("200 或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
            {"name": "每日增量（异步）", "method": "POST", "path": "/api/bars/increment", "desc": "刷新交易日历 → 补缺口 → 刷新复权因子。活跃纸面交易含独立影子每日维护。定时实例默认另在 16:45、17:10 刷新普通池外复权。",
             "tests": ['pm.test("200 或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
            {"name": "K 线查询（不复权）", "method": "GET", "path": "/api/bars/{{symbol}}",
             "query": [{"key": "from", "value": "2026-08-01"}, {"key": "to", "value": "2026-09-03"}, {"key": "adjust", "value": "none"}],
             "desc": "adjust=none|forward|backward；默认最近 90 天。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));',
                       'if (pm.response.code === 200) { const body = pm.response.json(); pm.test("按日期升序", () => { for (let i = 1; i < body.length; i++) pm.expect(body[i].tradeDate > body[i-1].tradeDate).to.be.true; }); }']},
            {"name": "K 线查询（前复权）", "method": "GET", "path": "/api/bars/{{symbol}}",
             "query": [{"key": "from", "value": "2026-08-01"}, {"key": "to", "value": "2026-09-03"}, {"key": "adjust", "value": "forward"}],
             "desc": "读取层按复权因子计算。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "复权因子", "method": "GET", "path": "/api/bars/{{symbol}}/rehab", "desc": "requestRehab 落库的因子列表。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "取消当前作业", "method": "POST", "path": "/api/jobs/cancel", "desc": "只是置取消标志，作业在下一批边界停下。",
             "tests": T_200},
        ],
    },
    {
        "folder": "实时报价（第 2 期·步骤 2）",
        "items": [
            {"name": "美股交易时段", "method": "GET", "path": "/api/market/session",
             "desc": "美东日历、交易日、交易所与券商计划窗口。具体报价可用性看 priceStatus。",
             "tests": T_200 + T_JSON + ['pm.test("美东交易日历", () => { pm.expect(body.zone).to.eql("America/New_York"); pm.expect(body.calendarReady).to.be.a("boolean"); pm.expect(body.nextTransition).to.be.a("string"); });']},
            {"name": "订阅状态", "method": "GET", "path": "/api/quotes/status",
             "desc": "期望/已订数量、额度、推送统计、priceStatuses 分布、SSE 客户端数。重连或清缓存时 SSE reset 后接收新集合。",
             "tests": T_200 + T_JSON + ['pm.test("有 subscribed 与 totalPushes", () => { pm.expect(body.subscribed).to.be.a("number"); pm.expect(body.totalPushes).to.be.a("number"); });']},
            {"name": "订阅集合（轻量）", "method": "GET", "path": "/api/quotes/subscriptions",
             "desc": "desired / subscribed / paused；额度与推送统计看「订阅状态」。",
             "tests": T_200 + T_JSON + ['pm.test("有 desired/subscribed/paused", () => { pm.expect(body.desired).to.be.a("number"); pm.expect(body.subscribed).to.be.a("number"); pm.expect(body.paused).to.be.a("boolean"); });']},
            {"name": "订阅对账（订池与持仓）", "method": "POST", "path": "/api/quotes/subscriptions/reconcile",
             "desc": "期望 = 池 ∪ 持仓；新增订阅、多余反订阅（未满 1 分钟延后）。网关未连接时 error 字段给出原因。",
             "tests": T_200 + T_JSON + ['pm.test("有 desired/subscribed", () => { pm.expect(body.desired).to.be.a("number"); pm.expect(body.subscribed).to.be.a("number"); });']},
            {"name": "全部报价快照", "method": "GET", "path": "/api/quotes", "desc": "富途时段有效价、sessionVolume、priceStatus 和基准。待确认时不计算涨跌。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));', 'body.forEach(q => pm.test(`${q.instrument.symbol} 时段合法`, () => pm.expect(q.session).to.be.oneOf(["PRE","RTH","AFTER","OVERNIGHT","CLOSED","UNKNOWN"])));', 'body.filter(q => q.change != null).forEach(q => pm.test(`${q.instrument.symbol} 参考价与时段一致`, () => pm.expect(q.referenceClose).to.eql(["PRE","AFTER","OVERNIGHT"].includes(q.session) && !(q.session === "AFTER" && q.priceStatus === "NO_TRADE") ? q.rthPrice : q.lastClose)));']},
            {"name": "单个报价", "method": "GET", "path": "/api/quotes/{{symbol}}", "desc": "同全部报价的单条结构，未订阅或未收到推送 → 404。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "暂停订阅（释放额度）", "method": "POST", "path": "/api/quotes/subscriptions/pause", "desc": "反订阅全部并清空缓存。", "tests": T_200},
            {"name": "恢复订阅", "method": "POST", "path": "/api/quotes/subscriptions/resume", "desc": "重新对账。", "tests": T_200},
        ],
    },
    {
        "folder": "分部估值 SOTP（第 5 期）",
        "items": [
            {"name": "底座（自动带入）", "method": "GET", "path": "/api/valuation/sotp/{{symbol}}/inputs",
             "desc": "现价、三种口径的股数（都给，不替使用者选）、净现金拆解（融资租赁单列、默认不计入）、TTM 营收与净利率、"
                     "近 5 年日 K 市盈率正值中位数、适用性（取不到财报 / 亏损 / 金融业 / REITs 各自给原因）。",
             "tests": T_200 + T_JSON + ['pm.test("有 shares 与 netCash", () => { pm.expect(body.shares).to.be.an("object"); pm.expect(body.netCash).to.be.an("object"); });',
                                        'pm.test("适用性结论合法", () => pm.expect(body.applicability.verdict).to.be.oneOf(["APPLICABLE","CAUTION","NOT_APPLICABLE"]));',
                                        'pm.test("本益比基准要么没有要么为正（0 是无数据不是真值）", () => { if (body.peMedian !== null) pm.expect(body.peMedian).to.be.above(0); });']},
            {"name": "已存的方案", "method": "GET", "path": "/api/valuation/sotp/{{symbol}}",
             "desc": "按更新时间倒序，每套都带底座与算好的结果。asOf 是存下来的估值基准日（原样回显），"
                     "valuedAt 是本次实际折算到的日期 = 现价所属交易日与 asOf 中较晚的那个——现值与它比较的现价要属于同一天。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));',
                                        'pm.test("每套都带 valuedAt 且不早于 asOf", () => body.forEach(m => { '
                                        'pm.expect(m.valuedAt).to.be.a("string"); pm.expect(m.valuedAt >= m.asOf).to.be.true; }));']},
            {"name": "试算（不落库）", "method": "POST", "path": "/api/valuation/sotp/calc/{{symbol}}",
             "body": "{\"name\": \"2030 基准\", \"asOf\": \"2026-09-19\", \"targetYear\": 2030, \"discountRate\": 0.10, \"targetShares\": 4000000000, \"targetNetCash\": 60000000000, \"note\": \"示意假设，不是预测\", \"segments\": [{\"name\": \"主业\", \"scopeNote\": \"只算主业，不与其他业务重复\", \"cases\": {\"BEAR\": {\"volume\": 1800000, \"price\": 38000, \"netMargin\": 0.05, \"pe\": 12}, \"BASE\": {\"volume\": 2200000, \"price\": 40000, \"netMargin\": 0.07, \"pe\": 15}, \"BULL\": {\"volume\": 2600000, \"price\": 42000, \"netMargin\": 0.09, \"pe\": 18}}}]}",
             "desc": "netMargin 与 discountRate 都传小数（百分之七传 0.07，写成 7 直接 400）；三情景缺一不可；scopeNote 必填。",
             "tests": T_200 + T_JSON + ['pm.test("三个情景都有", () => { pm.expect(body.scenarios.BEAR).to.be.an("object"); pm.expect(body.scenarios.BASE).to.be.an("object"); pm.expect(body.scenarios.BULL).to.be.an("object"); });',
                                        'pm.test("折现不可绕过：折今必定低于目标年股价", () => pm.expect(body.scenarios.BASE.presentValue).to.be.below(body.scenarios.BASE.targetPrice));',
                                        'pm.test("敏感度按摆幅倒序", () => { const s = body.sensitivities.map(x => x.swing); pm.expect(s).to.eql(s.slice().sort((a,b) => b-a)); });']},
            {"name": "净利率写成百分数 → 400", "method": "POST", "path": "/api/valuation/sotp/calc/{{symbol}}",
             "body": "{\"asOf\": \"2026-09-19\", \"targetYear\": 2030, \"discountRate\": 0.10, \"targetShares\": 4000000000, \"targetNetCash\": 0, \"segments\": [{\"name\": \"主业\", \"scopeNote\": \"只算主业\", \"cases\": {\"BEAR\": {\"volume\": 1, \"price\": 1, \"netMargin\": 7, \"pe\": 10}, \"BASE\": {\"volume\": 1, \"price\": 1, \"netMargin\": 7, \"pe\": 10}, \"BULL\": {\"volume\": 1, \"price\": 1, \"netMargin\": 7, \"pe\": 10}}}]}",
             "desc": "净利率只收小数，7 会被挡下。",
             "tests": ['pm.test("HTTP 400", () => pm.response.to.have.status(400));',
                       'pm.test("PARAM_INVALID", () => pm.expect(pm.response.json().code).to.eql("PARAM_INVALID"));']},
            {"name": "缺情景 → 400", "method": "POST", "path": "/api/valuation/sotp/calc/{{symbol}}",
             "body": "{\"asOf\": \"2026-09-19\", \"targetYear\": 2030, \"discountRate\": 0.10, \"targetShares\": 4000000000, \"targetNetCash\": 0, \"segments\": [{\"name\": \"主业\", \"scopeNote\": \"只算主业\", \"cases\": {\"BASE\": {\"volume\": 1, \"price\": 1, \"netMargin\": 0.07, \"pe\": 10}}}]}",
             "desc": "期权型业务单点估值没有意义，三情景缺一不可。",
             "tests": ['pm.test("HTTP 400", () => pm.response.to.have.status(400));',
                       'pm.test("PARAM_INVALID", () => pm.expect(pm.response.json().code).to.eql("PARAM_INVALID"));']},
            {"name": "保存 / 更新方案", "method": "POST", "path": "/api/valuation/sotp/{{symbol}}",
             "body": "{\"name\": \"2030 基准\", \"asOf\": \"2026-09-19\", \"targetYear\": 2030, \"discountRate\": 0.10, \"targetShares\": 4000000000, \"targetNetCash\": 60000000000, \"note\": \"示意假设，不是预测\", \"segments\": [{\"name\": \"主业\", \"scopeNote\": \"只算主业，不与其他业务重复\", \"cases\": {\"BEAR\": {\"volume\": 1800000, \"price\": 38000, \"netMargin\": 0.05, \"pe\": 12}, \"BASE\": {\"volume\": 2200000, \"price\": 40000, \"netMargin\": 0.07, \"pe\": 15}, \"BULL\": {\"volume\": 2600000, \"price\": 42000, \"netMargin\": 0.09, \"pe\": 18}}}]}",
             "desc": "按 name 覆盖，同一标的下唯一。⚠ 会写库。",
             "tests": T_200 + T_JSON + ['pm.test("回读到 id 与结果", () => { pm.expect(body.id).to.be.a("number"); pm.expect(body.result).to.be.an("object"); });']},
            {"name": "删除方案", "method": "DELETE", "path": "/api/valuation/sotp/{{sotpModelId}}",
             "desc": "⚠ 会写库。不存在 404。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
        ],
    },
    {
        "folder": "量化选股（第 6 期）",
        "items": [
            {"name": "某天评分全表", "method": "GET", "path": "/api/selection/scores",
             "query": [{"key": "rating", "value": "strong_buy"}],
             "desc": "默认最近一个评分日；按合成分从高到低。rating / sector 可筛；评级强制分布 10/20/40/20/10。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));',
                                        'pm.test("评级合法", () => body.forEach(r => { if (r.rating !== null) pm.expect(r.rating).to.be.oneOf(["STRONG_BUY","BUY","HOLD","SELL","STRONG_SELL"]); }));']},
            {"name": "最近评分日", "method": "GET", "path": "/api/selection/days", "query": [{"key": "limit", "value": "60"}],
             "desc": "从新到旧。前端日期选择与「与上一个评分日对比」用。",
             "tests": T_200 + T_JSON + ['pm.test("是日期数组且从新到旧", () => { pm.expect(body).to.be.an("array"); '
                                        'pm.expect(body).to.eql(body.slice().sort().reverse()); });']},
            {"name": "单只评分历史", "method": "GET", "path": "/api/selection/scores/{{symbol}}",
             "desc": "默认最近一年；sbStreak 是截至当天连续 STRONG_BUY 的交易日数。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "量化选股审计（收盘后必查）", "method": "GET", "path": "/api/selection/audit",
             "desc": "关键项：当天有评分、可评级 ≥ 80%、当天有估值 ≥ 90%、模拟账户复权及结算就绪。影子异常单独提示。ok=true 才算过。",
             "tests": T_200 + T_JSON + ['pm.test("有 checks", () => pm.expect(body.checks).to.be.an("array").that.is.not.empty);']},
            {"name": "重算某一天（异步）", "method": "POST", "path": "/api/selection/score", "query": [{"key": "date", "value": "2026-09-02"}],
             "desc": "只打分，覆盖当天已有结果。⚠ 会写库。",
             "tests": T_200 + T_JSON + ['pm.test("返回 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
            {"name": "历史重放（异步）", "method": "POST", "path": "/api/selection/replay",
             "query": [{"key": "from", "value": "2026-08-01"}, {"key": "to", "value": "2026-08-31"}],
             "desc": "逐个交易日打分落库，sbStreak 顺序接续。2018 起全量约 2200 个交易日。⚠ 会写库。",
             "tests": T_200 + T_JSON + ['pm.test("返回 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
            {"name": "每日作业（异步）", "method": "POST", "path": "/api/selection/daily", "query": [{"key": "date", "value": "2026-09-02"}],
             "desc": "估值快照续接 → 新公告补取 → 打分。手工补跑用。⚠ 会写库、会占券商请求。",
             "tests": T_200 + T_JSON + ['pm.test("返回 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
            {"name": "输入覆盖报告（6.1 验收）", "method": "GET", "path": "/api/selection/inputs",
             "desc": "四个部分的回补状态与没取过的只数、失败与空回明细、盈透日线覆盖、接缝通过数、估值历史 vs 快照同日核对、"
                     "公告日与季报的匹配、季报深度。只读。",
             "tests": T_200 + T_JSON + ['pm.test("四个部分都在", () => ["PRICES","VALUATION","EARNINGS","FINANCIALS"].forEach(p => pm.expect(body.parts[p]).to.be.an("object")));',
                                        'pm.test("范围只数为正", () => pm.expect(body.targets).to.be.above(0));']},
            {"name": "接缝核对明细", "method": "GET", "path": "/api/selection/seams", "query": [{"key": "failedOnly", "value": "false"}],
             "desc": "盈透拆股调整日线与富途不复权日 K 在重叠段逐日比收益（股数变动除权日不比）；不通过的标的在需要盈透段的日子动能记缺。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "输入回补（异步）", "method": "POST", "path": "/api/selection/backfill",
             "query": [{"key": "part", "value": "earnings"}, {"key": "symbols", "value": "{{symbol}}"}, {"key": "force", "value": "false"}],
             "desc": "part 取 types / prices / valuation / earnings / financials；symbols 缺省为全部范围（全量很慢：盈透约 100 分钟、富途三项合计约 3 小时）。"
                     "续跑跳过已完成的，force=true 重取。⚠ 会写库、会占券商请求。",
             "tests": T_200 + T_JSON + ['pm.test("返回 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
            {"name": "范围外的代码 → 400", "method": "POST", "path": "/api/selection/backfill",
             "query": [{"key": "part", "value": "earnings"}, {"key": "symbols", "value": "SPY"}],
             "desc": "只取成分股或池内的普通股；ETF / REITs 与不认识的代码当场拒绝，不提交作业。",
             "tests": ['pm.test("HTTP 400", () => pm.response.to.have.status(400));']},
        ],
    },
    {
        "folder": "量化选股·模拟交易（3.4.0）",
        "items": [
            {"name": "模拟账户概况", "method": "GET", "path": "/api/selection/sim",
             "desc": "规则 sim-v1、现金、持仓（按各笔最近收盘）、已实现与浮动盈亏、SPY 同期、最新评分日前 10 名能否加入。只读。",
             "tests": T_200 + T_JSON + ['pm.test("有规则与候选", () => { pm.expect(body.rules.version).to.be.a("string"); pm.expect(body.candidates.top).to.be.an("array"); });']},
            {"name": "加入前预览", "method": "GET", "path": "/api/selection/sim/preview", "query": [{"key": "symbol", "value": "{{symbol}}"}],
             "desc": "止损（ATR / 支撑区 / 封顶 10%）、压力区、最早入场日、按评分日收盘估的股数。不写库。成功保存 setupFingerprint，未就绪返回 409。",
             "tests": ['pm.collectionVariables.unset("setupFingerprint");', 'if (pm.response.code === 200) pm.collectionVariables.set("setupFingerprint", pm.response.json().setupFingerprint);', 'pm.test("200 / 400 / 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 400, 409]));']},
            {"name": "逐笔", "method": "GET", "path": "/api/selection/sim/trades", "query": [{"key": "status", "value": ""}],
             "desc": "按加入时间倒序；status 取 pending_entry / open / closed / cancelled，空 = 全部。价格为评分日口径。含 setupRehabFetchedAt 和 setupFingerprint，历史可空。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "一笔详情与留痕", "method": "GET", "path": "/api/selection/sim/trades/{{simTradeId}}",
             "desc": "这一笔的全部字段与它的操作留痕。不存在 404。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "操作留痕", "method": "GET", "path": "/api/selection/sim/events", "query": [{"key": "limit", "value": "100"}],
             "desc": "加入、成交、取消、止盈提示、平仓请求、平仓、周报，新的在前。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "逐日权益", "method": "GET", "path": "/api/selection/sim/equity",
             "query": [{"key": "from", "value": ""}, {"key": "to", "value": ""}],
             "desc": "收盘后的现金、持仓市值、权益、持仓笔数。默认最近一年。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "周报列表", "method": "GET", "path": "/api/selection/sim/weekly", "query": [{"key": "limit", "value": "52"}],
             "desc": "新的在前，不带正文（report 为 null）。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "某周周报", "method": "GET", "path": "/api/selection/sim/weekly/2026-10-16",
             "desc": "weekEnd = 该周最后一个交易日；带正文（本周与累计、SPY 与范围等权对照、逐笔与影子配对、周末持仓按周末收盘估值）。没有 404。",
             "tests": ['pm.test("200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "加入模拟池", "method": "POST", "path": "/api/selection/sim/trades", "query": [{"key": "symbol", "value": "{{symbol}}"}, {"key": "setupFingerprint", "value": "{{setupFingerprint}}"}],
             "desc": "先预览同一标的，缺指纹 400，指纹变化 409。只接受最新评分日合成分前 10 名；同一只同时只能一笔、最多 10 笔。点击之后的第一个开盘价入场（收盘后的作业里落账）。⚠ 会写库。",
             "tests": ['pm.test("200 / 400 / 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 400, 409]));']},
            {"name": "平仓或撤销", "method": "POST", "path": "/api/selection/sim/trades/{{simTradeId}}/close", "query": [{"key": "note", "value": ""}],
             "desc": "持有中的按点击之后第一个开盘价平（触及过止盈目标的记 TAKE_PROFIT，否则 MANUAL）；入场开盘之前的直接撤销。⚠ 会写库。",
             "tests": ['pm.test("200 / 404 / 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 404, 409]));']},
            {"name": "重算（异步）", "method": "POST", "path": "/api/selection/sim/update", "query": [{"key": "through", "value": ""}],
             "desc": "把未完结的逐笔算到 through（缺省 = 最近一个已收盘落定的交易日），再补逐日权益。实际交易复权或日线缺失时整批暂停。⚠ 会写库。",
             "tests": T_200 + T_JSON + ['pm.test("返回 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
            {"name": "生成周报（异步）", "method": "POST", "path": "/api/selection/sim/weekly",
             "query": [{"key": "weekEnd", "value": ""}, {"key": "force", "value": "false"}],
             "desc": "缺省 = 最近一个已收盘落定的交易日所在周；已有的不覆盖，force=true 覆盖并留痕。定时任务周六美东 10:00。⚠ 会写库。",
             "tests": T_200 + T_JSON + ['pm.test("返回 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
        ],
    },
    {
        "folder": "基本面（第 2 期·步骤 3）",
        "items": [
            {"name": "基本面审计（收盘后必查）", "method": "GET", "path": "/api/fundamentals/audit",
             "desc": "默认审最近一个应有收盘数据的交易日：估值完整性、合理性（负市盈率是亏损股的真实数据，不算错）、池与持仓的财报陈旧度、估值作业。休市日直接判过。",
             "tests": T_200 + T_JSON + ['pm.test("审计通过 ok=true（失败时看 checks）", () => pm.expect(body.ok, JSON.stringify(body.checks.filter(c => !c.ok))).to.eql(true));']},
            {"name": "覆盖情况", "method": "GET", "path": "/api/fundamentals/coverage",
             "desc": "最新估值日期、当天有估值的标的数、财报期数、池里有财报的只数。",
             "tests": T_200 + T_JSON + ['pm.test("有 targets 与 reports", () => { pm.expect(body.targets).to.be.a("number"); pm.expect(body.reports).to.be.a("number"); });']},
            {"name": "全市场估值（筛选表）", "method": "GET", "path": "/api/fundamentals/valuations",
             "desc": "某一天全部标的的估值，date 缺省取最新有估值的一天；rows 与单只估值同字段。名称、行业、指数从 /api/universe 合并。",
             "tests": T_200 + T_JSON + ['pm.test("有 rows 数组", () => pm.expect(body.rows).to.be.an("array"));']},
            {"name": "单只概览", "method": "GET", "path": "/api/fundamentals/{{symbol}}",
             "desc": "最新估值 + 最近 4 期主要指标 + 公司简介。库里没有这个代码 → 404。",
             "tests": T_200 + T_JSON + ['pm.test("有 symbol", () => pm.expect(body.symbol).to.be.a("string"));']},
            {"name": "估值序列", "method": "GET", "path": "/api/fundamentals/{{symbol}}/valuation", "query": [{"key": "from", "value": "2026-08-01"}, {"key": "to", "value": "2026-09-30"}],
             "desc": "估值时间序列，默认最近 90 天。亏损股的市盈率为负是真实数据。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "财务报表", "method": "GET", "path": "/api/fundamentals/{{symbol}}/reports", "query": [{"key": "statement", "value": "main_index"}, {"key": "limit", "value": "8"}],
             "desc": "statement 取 income / balance_sheet / cash_flow / main_index。注意年报与四季报期末可能同一天，靠 periodText 区分；财年可能领先自然年。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "估值快照刷新（异步作业）", "method": "POST", "path": "/api/fundamentals/valuation/refresh",
             "desc": "全量 ∪ 池 ∪ 持仓，一次 400 只，不占订阅与历史额度。返回 jobId；已有作业在跑 → 409。",
             "tests": T_200 + T_JSON + ['pm.test("有 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
            {"name": "财报刷新（异步作业）", "method": "POST", "path": "/api/fundamentals/financials/refresh", "query": [{"key": "all", "value": "false"}],
             "desc": "all=false 只做池与持仓（约 80 秒，带公司简介）；all=true 做全量成分股（518 只约 41 分钟，不取简介）。返回 jobId。",
             "tests": T_200 + T_JSON + ['pm.test("有 jobId", () => pm.expect(body.jobId).to.be.a("number"));']},
        ],
    },
    {
        "folder": "账户与持仓（第 3 期；实时账户 3.0.2）",
        "items": [
            {"name": "账户审计（收盘后必查）", "method": "GET", "path": "/api/account/audit",
             "desc": "当天快照是否存在（美东 18:30 前缺快照只提示）、对账状态（FAIL 为关键项，WARN 只提示）、缺价、最近一次快照作业。休市日直接判过。",
             "tests": T_200 + T_JSON + ['pm.test("审计通过 ok=true（失败时看 checks）", () => pm.expect(body.ok, JSON.stringify(body.checks.filter(c => !c.ok))).to.eql(true));']},
            {"name": "持仓风险面板（3.5.0）", "method": "GET", "path": "/api/account/holdings-review", "query": [{"key": "days", "value": "10"}],
             "desc": "只读、只查库。只检查用户定的规则、给出数字，不给买卖建议。每只持仓（与池里没持有的）的趋势状态、下次财报、"
                     "最近约 20 季财报后的价格反应、压力情景（历史最大跌幅 × 倍数）、触发的复核条件。比例是百分数的数值。",
             "tests": T_200 + T_JSON + ['pm.test("items 是数组", () => pm.expect(body.items).to.be.an("array"));',
                                        'pm.test("有参数", () => pm.expect(body.params.windowDays).to.be.a("number"));']},
            {"name": "加仓检查（3.5.0）", "method": "GET", "path": "/api/account/add-check/{{symbol}}", "query": [{"key": "shares", "value": "10"}],
             "desc": "按四条规则逐条判定「再买 shares 股」：趋势门、财报窗口、加仓后压力情景是否在亏损预算内（没设预算为 SKIPPED）、不逆势摊低。只读。没有标的 404。",
             "tests": ['pm.test("HTTP 200 或 404（没有这个标的）", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));',
                       'if (pm.response.code === 200) { pm.test("四条规则", () => pm.expect(pm.response.json().rules.length).to.eql(4)); }']},
            {"name": "持仓复核逐日历史（历史验证用）", "method": "GET", "path": "/api/account/holdings-review/history/{{symbol}}",
             "query": [{"key": "from", "value": "2026-01-01"}, {"key": "to", "value": "2026-09-30"}],
             "desc": "逐日的趋势状态与复核条件（active 当天成立、edges 当天刚刚成立），close 为结构口径。供 scripts/research/holdings_review_report.py 统计。",
             "tests": ['pm.test("HTTP 200 或 404（没有这个标的）", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "持仓行情诊断", "method": "GET", "path": "/api/account/quote-diagnostics",
             "desc": "仅读取内存统计，accountState 为账户连接，quoteLink 为独立行情连接的状态、代次、时刻、重建额度和原始回调计数。rawCloses、tradeTimes 统计实时前收和已配对时间。quotes[] 返回逐只订阅模式、代次、尝试、首批耗时（含 firstDetailLatencyMs）、时间配对、丢弃回调及恢复状态。包含价格和前收确认、冲突、额度延后与耗时。不会订阅或续期。",
             "tests": T_200 + T_JSON + ['pm.test("包含双连接状态", () => { pm.expect(body).to.have.property("accountState"); pm.expect(body.quoteLink).to.have.property("state"); }); pm.test("包含诊断统计", () => pm.expect(body).to.have.property("inFlight")); pm.test("逐只订阅", () => pm.expect(body.quotes).to.be.an("array"));']},
            {"name": "实时账户（按需订阅）", "method": "GET", "path": "/api/account/live",
             "desc": "盈透常驻订阅的资金、盈亏、持仓与行情最新价，只读内存，全是盈透原值不做折算。第一次读发起订阅（status=WARMING，约 2 秒到齐），5 分钟没人读自动退订。"
                     "money 为账户汇总（约 3 分钟一推），含 accruedInterest 应计利息（3.1.3 起）；pnl 还没有有效推送时为 null；positions[].last 为盈透行情最新价，quoteConnectionState 为行情连接状态，quoteRecovery 为可空逐只订阅诊断，字段同持仓行情诊断 quotes[]。priceStatus、priceSession、lastTradeSession 标明行情与成交时段。rawClose、closeChangedAt 为原始前收证据。referenceDate、referenceSource、referenceStatus 标明目标日、盈透行情或日线来源及核验结果。tradeEvidenceSource、priceReason 解释成交证据，referenceReason、referenceBasis、referenceCheckedAt、referenceRetryCount、referenceNextRetryAt、referenceConflictSince 解释基准及补偿。仅 referenceReady 为真才计算涨跌。网关未启用 / 未连接时 status=UNAVAILABLE。",
             "tests": T_200 + T_JSON + ['pm.test("status 是四种之一", () => pm.expect(body.status).to.be.oneOf(["LIVE", "WARMING", "DISCONNECTED", "UNAVAILABLE"]));',
                                        'pm.test("账户号只给脱敏形式", () => pm.expect(String(body.accountMask ?? "")).to.not.match(/U\\d{5,}/));',
                                        'pm.test("positions 是数组", () => pm.expect(body.positions).to.be.an("array"));']},
            {"name": "最新账户快照", "method": "GET", "path": "/api/account/snapshots/latest",
             "desc": "资金、本系统估值、对账明细与持仓（priceSource：BAR/SNAPSHOT/NONE）。账户号只给脱敏形式。还没有快照 → 404。"
                     "change.positionPnl 只累加两份快照数量相同的持仓，数量变过的（买卖或拆股/合股）不计、条数在 change.excludedPositions。"
                     "资金含 accruedInterest 应计利息（3.1.3 起采集，更早的快照为 null）——它是恒等式的第四项：现金 + 股票市值 + 应计股息 + 应计利息 = 净值。",
             "tests": ['pm.test("HTTP 200 或 404（还没有快照）", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));',
                       'if (pm.response.code === 200 && pm.response.json().change) { pm.test("change 带排除条数", () => '
                       'pm.expect(pm.response.json().change.excludedPositions).to.be.a("number")); }',
                       'if (pm.response.code === 200) { pm.test("identity 检查项存在", () => pm.expect((pm.response.json().snapshot.recon || [])'
                       '.map(c => c.name)).to.include("identity")); }']},
            {"name": "快照序列", "method": "GET", "path": "/api/account/snapshots", "query": [{"key": "from", "value": "2026-09-01"}, {"key": "to", "value": "2026-09-30"}],
             "desc": "默认最近 90 天，不含持仓明细。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "拍账户快照（异步作业，会写库）", "method": "POST", "path": "/api/account/snapshot", "query": [{"key": "force", "value": "false"}],
             "desc": "只能在快照窗口内拍（交易日美东 16:15 至次日 04:00），窗口外 409；force=true 只在开发环境可用。会写库，不要对生产批量跑。",
             "tests": ['pm.test("HTTP 200（已提交）或 409（窗口外 / 有作业在跑）", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
            {"name": "持仓同步 HOLDING（默认只看计划）", "method": "POST", "path": "/api/account/holdings/sync", "query": [{"key": "apply", "value": "false"}],
             "desc": "按盈透持仓维护池里的 HOLDING。apply=false 只返回计划（ADD / PROMOTE / RETURN_TO_POOL / REMOVE）；apply=true 才改池。盈透未连接 → 503。",
             "tests": ['pm.test("HTTP 200 或 503（盈透未连接）", () => pm.expect(pm.response.code).to.be.oneOf([200, 503]));']},
        ],
    },
    {
        "folder": "入场信号（第 4 期）",
        "items": [
            {"name": "单日四门判定（现场计算）", "method": "GET", "path": "/api/signals/evaluate/{{symbol}}", "query": [{"key": "date", "value": ""}],
             "desc": "返回 rehabReady 和 rehabFetchedAt，复权未就绪仅供试算。判据版本 sentinel-v1。date 缺省取最近收盘落定的交易日；晚于它 409，非交易日 400。返回每道门的判据原文与代入值、支撑区、出场预案、剔除的非交易日 K 线与缺失交易日。只读、不落库。",
             "tests": T_200 + T_JSON + ['pm.test("有判定状态", () => pm.expect(body.evaluation.status).to.be.a("string"));']},
            {"name": "区间回放", "method": "GET", "path": "/api/signals/replay/{{symbol}}", "query": [{"key": "from", "value": "2025-09-01"}, {"key": "to", "value": ""},
             {"key": "trades", "value": "true"}, {"key": "stopAtr", "value": ""}, {"key": "half", "value": "false"}],
             "desc": "逐个交易日判定，按边沿与冷却标出 SIGNAL（历史上没有 AI 结论，不含否决层）。默认最近一年，最长 21 年。trades=true 附纸面交易；stopAtr / half 只改纸面交易的出场（配对比较用）。只读、不落库。",
             "tests": T_200 + T_JSON + ['pm.test("days 是数组", () => pm.expect(body.days).to.be.an("array"));']},
            {"name": "画图用 K 线（折回判定日口径）", "method": "GET", "path": "/api/signals/bars/{{symbol}}",
             "query": [{"key": "asOf", "value": ""}, {"key": "from", "value": ""}, {"key": "to", "value": ""}],
             "desc": "整段结构口径换算后折回 asOf 当天的价格尺度，与当天的信号价位对齐；默认 to = asOf = 收盘落定日、from 往前一年，最长 3 年。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "预览发给模型的输入（不计费）", "method": "GET", "path": "/api/signals/ai-input/{{symbol}}", "query": [{"key": "date", "value": ""}],
             "desc": "代码算好的技术面、估值、财报、公司简介与四门判据，键序固定。不含持仓与账户信息。当天不予判定 409。",
             "tests": ['pm.test("HTTP 200 或 409（当天不予判定）", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
            {"name": "信号审计（收盘后必查）", "method": "GET", "path": "/api/signals/audit",
             "desc": "核对 simSetupEvidence、evaluationRehabReady、evaluationRehabCoverage，rehabRefreshAnomaly 提示异常。收盘巡检第五段：当天评估是否存在（美东 19:00 前缺评估只提示）、按判定日核对覆盖、账本进度及复权。summary.inScope 和 outsideScope 分列范围内外评估数，首次同步前提示近似范围。过期跳过占比、缺日与口径失败、信号与重算不一致、最近一次作业为提示项。",
             "tests": T_200 + T_JSON + ['pm.test("审计通过 ok=true（失败时看 checks）", () => pm.expect(body.ok, JSON.stringify(body.checks.filter(c => !c.ok))).to.eql(true));']},
            {"name": "信号列表", "method": "GET", "path": "/api/signals", "query": [{"key": "from", "value": ""}, {"key": "to", "value": ""},
             {"key": "status", "value": ""}, {"key": "scope", "value": "pool"}, {"key": "origin", "value": ""}],
             "desc": "默认最近 30 天、只看池与持仓（scope=all 含池外）；status 逗号分隔（NEW,ACKNOWLEDGED,DISMISSED,EXPIRED,VETOED）；origin 取 LIVE / BACKFILL。每条附 BASE 变体账本。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "信号详情", "method": "GET", "path": "/api/signals/{{signalId}}",
             "desc": "信号 + 当天评估（含判定明细）+ 指纹核对（fingerprintMatches=false 说明 K 线或因子被重拉改过）+ 两个出场变体的账本。不存在 → 404。",
             "tests": ['pm.test("HTTP 200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "某天的全部评估", "method": "GET", "path": "/api/signals/evaluations", "query": [{"key": "date", "value": ""},
             {"key": "outcome", "value": ""}, {"key": "gate", "value": ""}, {"key": "scope", "value": "all"}],
             "desc": "rehabFetchedAt 为评估时的刷新时间，历史可空。支持 SKIPPED_REHAB_NOT_READY。回答「今天为什么没信号、卡在哪道门」。outcome 取 SIGNAL / NO_SIGNAL / SUPPRESSED_EDGE / SUPPRESSED_COOLDOWN / BLOCKED_BY_AI，也接受 SKIPPED_* 状态名；gate 按首个未过的门过滤（TREND / LOCATION / TRIGGER / RISK）。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "单只评估历史", "method": "GET", "path": "/api/signals/evaluations/{{symbol}}", "query": [{"key": "from", "value": ""}, {"key": "to", "value": ""}],
             "desc": "默认最近 90 天，倒序。rehabFetchedAt 记录评估使用的复权时间。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "纸面账本", "method": "GET", "path": "/api/signals/ledger", "query": [{"key": "variant", "value": "BASE"}, {"key": "status", "value": ""}],
             "desc": "stats 按变体（BASE / STOP_2_5）与来源（LIVE / BACKFILL）分开汇总；pairedMeanReturnDiff = 同一批已平仓信号上 STOP_2_5 − BASE 的收益率均值；entries 按 variant / status 过滤。",
             "tests": T_200 + T_JSON + ['pm.test("有 stats 与 entries", () => { pm.expect(body.stats).to.be.an("array"); pm.expect(body.entries).to.be.an("array"); });']},
            {"name": "提交信号评估（异步作业，会写库）", "method": "POST", "path": "/api/signals/evaluate", "query": [{"key": "date", "value": ""}],
             "desc": "未就绪逐只跳过，最近落定日保留已有判定。date 缺省取收盘落定日；过去的日期记为补跑（信号 origin=BACKFILL）；晚于收盘落定日 409、非交易日 400、有作业在跑 409。",
             "tests": ['pm.test("HTTP 200（已提交）或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
            {"name": "改信号状态", "method": "POST", "path": "/api/signals/{{signalId}}/status", "contentType": "application/json",
             "body": "{\"status\": \"ACKNOWLEDGED\", \"note\": \"\"}",
             "desc": "NEW → ACKNOWLEDGED / DISMISSED；ACKNOWLEDGED → DISMISSED；其余 409。",
             "tests": ['pm.test("HTTP 200、404 或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 404, 409]));']},
        ],
    },
    {
        "folder": "模型第二意见（第 4 期·步骤 4）",
        "items": [
            {"name": "用量与配置", "method": "GET", "path": "/api/ai/usage", "query": [{"key": "from", "value": ""}, {"key": "to", "value": ""}],
             "desc": "settings（是否配置密钥、模型、开关、每日上限、预算、推理强度、提示词版本，不含密钥）+ 按美东自然日的调用次数、失败、跳过、否决与 token。",
             "tests": T_200 + T_JSON + ['pm.test("有 settings 且不含密钥", () => { pm.expect(body.settings).to.be.an("object"); pm.expect(JSON.stringify(body)).to.not.match(/sk-[A-Za-z0-9]/); });']},
            {"name": "分析列表", "method": "GET", "path": "/api/ai/analyses", "query": [{"key": "from", "value": ""}, {"key": "to", "value": ""},
             {"key": "status", "value": ""}, {"key": "symbol", "value": ""}, {"key": "limit", "value": "100"}],
             "desc": "默认最近 7 天（按创建日，美东），倒序。",
             "tests": T_200 + T_JSON + ['pm.test("是数组", () => pm.expect(body).to.be.an("array"));']},
            {"name": "单次分析", "method": "GET", "path": "/api/ai/analyses/{{analysisId}}",
             "desc": "输入、结论、逐条证据核对、裁决、token 与耗时。不存在 404。",
             "tests": ['pm.test("HTTP 200 或 404", () => pm.expect(pm.response.code).to.be.oneOf([200, 404]));']},
            {"name": "手工分析（同步约 15 秒，会计费）", "method": "POST", "path": "/api/ai/analyses", "query": [{"key": "symbol", "value": "{{symbol}}"}, {"key": "date", "value": ""}],
             "desc": "计入每日上限；同一输入已有 OK 结论直接复用不计费。当天不予判定 409。",
             "tests": ['pm.test("HTTP 200 或 409", () => pm.expect(pm.response.code).to.be.oneOf([200, 409]));']},
        ],
    },
    {
        "folder": "Actuator",
        "items": [
            {
                "name": "健康检查",
                "method": "GET",
                "path": "/actuator/health",
                "desc": "总状态 UP；有网关启用但未连接时为 DEGRADED（HTTP 仍 200），明细在 components.gateways。",
                "tests": T_200 + T_JSON + [
                    'pm.test("状态 UP 或 DEGRADED", () => pm.expect(body.status).to.be.oneOf(["UP","DEGRADED"]));',
                    'pm.test("有 gateways 与 db 组件", () => { pm.expect(body.components.gateways).to.exist; pm.expect(body.components.db.status).to.eql("UP"); });',
                ],
            },
            {
                "name": "构建信息",
                "method": "GET",
                "path": "/actuator/info",
                "desc": "build-info：版本与构建时间。",
                "tests": T_200 + T_JSON + ['pm.test("有版本", () => pm.expect(body.build.version).to.be.a("string"));'],
            },
        ],
    },
]


def request(item):
    path = item["path"]
    url = {
        "raw": "{{baseUrl}}" + path + ("?" + "&".join(f'{q["key"]}={q["value"]}' for q in item.get("query", [])) if item.get("query") else ""),
        "host": ["{{baseUrl}}"],
        "path": [p for p in path.strip("/").split("/")],
    }
    if item.get("query"):
        url["query"] = item["query"]
    headers = [
        {"key": "Accept", "value": "application/json"},
        # Sent on every request, reads included. The server answers 403 to write requests without this header
        # (LocalRequestGuardFilter, which blocks cross-site POSTs from a browser on the same machine)
        {"key": "X-Trader-Client", "value": "postman"},
    ]
    req = {"method": item["method"], "header": headers, "url": url, "description": item.get("desc", "")}
    if "body" in item:
        headers.append({"key": "Content-Type", "value": item.get("contentType", "text/plain")})
        req["body"] = {"mode": "raw", "raw": item["body"]}
    return {
        "name": item["name"],
        "request": req,
        "event": [{"listen": "test", "script": {"type": "text/javascript", "exec": item.get("tests", [])}}],
        "response": [],
    }


WRITE_FOLDER = "⚠ 写操作（改状态或触发跑批，别对生产整组跑）"


def folder(f):
    """GETs stay in the folder; every other method goes into the folder's write-operations subfolder, so that
    "run the whole folder" against production cannot trigger them by accident."""
    reads = [request(i) for i in f["items"] if i["method"] in ("GET", "HEAD")]
    writes = [request(i) for i in f["items"] if i["method"] not in ("GET", "HEAD")]
    return {"name": f["folder"], "item": reads + ([{"name": WRITE_FOLDER, "item": writes}] if writes else [])}


def build_collection():
    return {
        "info": {
            "name": NAME,
            "description": "trading-signal REST 接口。先选环境（dev / prod），变量：baseUrl、broker（ibkr|futu）、symbol。"
                           "各组里的 GET 只读；写操作集中在各组的「" + WRITE_FOLDER + "」子文件夹里（不涉及交易，但会改池、写库、触发跑批或断开网关）。"
                           "所有请求都带 X-Trader-Client 头，服务端对缺这个头的写请求返回 403。"
                           "集合由 docs/postman/build_collection.py 生成，勿手改。",
            "schema": "https://schema.getpostman.com/json/collection/v2.1.0/collection.json",
        },
        "item": [folder(f) for f in ENDPOINTS],
        "variable": [],
    }


def build_environment(name, base_url, symbol):
    return {
        "name": f"{NAME} {name}",
        "values": [
            {"key": "baseUrl", "value": base_url, "enabled": True},
            {"key": "broker", "value": "ibkr", "enabled": True},
            # No default symbol in the production environment: add to pool / remove from pool / backfill all take
            # it as a parameter, and a default value would change the real pool with a single click
            {"key": "symbol", "value": symbol, "enabled": True},
            {"key": "jobId", "value": "1", "enabled": True},
            # Likewise no default signal id: changing a signal's status takes it as a parameter
            {"key": "signalId", "value": "1" if name == "dev" else "", "enabled": True},
            {"key": "analysisId", "value": "1" if name == "dev" else "", "enabled": True},
            # Likewise no default model id: deleting a SOTP model takes it as a parameter
            {"key": "sotpModelId", "value": "1" if name == "dev" else "", "enabled": True},
            # Likewise no default simulated-trade id: closing a position takes it as a parameter
            {"key": "simTradeId", "value": "1" if name == "dev" else "", "enabled": True},
        ],
        "_postman_variable_scope": "environment",
    }


def write(name, data):
    path = os.path.join(OUT_DIR, name)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
        f.write("\n")
    print("wrote", path)


if __name__ == "__main__":
    write(f"{NAME}.postman_collection.json", build_collection())
    write(f"{NAME}.dev.postman_environment.json", build_environment("dev", "http://127.0.0.1:8083", "AAPL"))
    write(f"{NAME}.prod.postman_environment.json", build_environment("prod", "http://127.0.0.1:8093", ""))
