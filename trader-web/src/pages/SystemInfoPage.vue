<script setup lang="ts">
import { accountApi, type QuoteDiagnostics } from '../api/account'
import { fmtEt } from '../lib/format'
import { linkLabels, linkReasons, referenceReasons, recoveryDescription } from '../lib/holdingQuote'
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import PageHeader from '../components/PageHeader.vue'
import OverviewTab from '../components/system/OverviewTab.vue'
import JobsTab from '../components/system/JobsTab.vue'
import MarketDataTab from '../components/system/MarketDataTab.vue'
import EventsTab from '../components/system/EventsTab.vue'
import { useAppStore } from '../stores/app'

/**
 * System page (operations console): overview, batch jobs, market data (the former market-data base page; /marketdata
 * redirects here), connection events. The current tab lives in ?tab=, so refreshing or sharing returns to it.
 */
const diagnostics = ref<QuoteDiagnostics>()
const loading = ref(false)
const failed = ref(false)
async function inspectQuotes() {
  loading.value = true
  failed.value = false
  try { diagnostics.value = await accountApi.quoteDiagnostics() }
  catch { failed.value = true; diagnostics.value = undefined }
  finally { loading.value = false }
}
const route = useRoute()
const router = useRouter()
const app = useAppStore()

const TABS = ['overview', 'jobs', 'marketdata', 'events'] as const
type Tab = (typeof TABS)[number]
const tab = computed<Tab>({
  get: () => (TABS.includes(route.query.tab as Tab) ? (route.query.tab as Tab) : 'overview'),
  set: (t) => void router.replace({ query: { ...route.query, tab: t === 'overview' ? undefined : t } }),
})
</script>

<template>
  <div class="page">
    <PageHeader title="系统" hint="运行状态、网关、巡检、跑批与行情数据">
      <template #actions>
        <el-button size="small" @click="app.refresh()">刷新</el-button>
      </template>
    </PageHeader>
    <el-alert v-if="app.error" type="error" :title="'后端不可达：' + app.error" show-icon :closable="false" />

    <el-tabs v-model="tab">
      <el-tab-pane label="概况" name="overview" lazy><OverviewTab />
        <el-card shadow="never">
          <el-button :loading="loading" @click="inspectQuotes">查看盈透持仓行情诊断</el-button>
          <p v-if="failed">读取行情诊断失败，请重试。</p>
          <template v-if="diagnostics">
            <template v-if="diagnostics.quoteLink">
              <p>账户连接 {{ linkLabels[diagnostics.accountState ?? ''] ?? '未知' }} · 行情连接 {{ linkLabels[diagnostics.quoteLink.state] ?? '未知' }} · 第 {{ diagnostics.quoteLink.generation }} 代</p>
              <p>重建 {{ diagnostics.quoteLink.rebuilds }} 次 · 10 分钟内剩余 {{ diagnostics.quoteLink.remaining }} 次 · 原因 {{ linkReasons[diagnostics.quoteLink.reason ?? ''] ?? '无' }} · 下次重试 {{ fmtEt(diagnostics.quoteLink.nextRetryAt) }}</p>
              <p>美东时间 · 连接 {{ fmtEt(diagnostics.quoteLink.connectedAt) }} · 行情服务器就绪 {{ fmtEt(diagnostics.quoteLink.farmReadyAt) }} · 首次请求 {{ fmtEt(diagnostics.quoteLink.firstSentAt) }}</p>
              <p>本代回调次数 · 最新价 {{ diagnostics.quoteLink.lastTicks }} · 前收 {{ diagnostics.quoteLink.closeTicks }} · 时间戳 {{ diagnostics.quoteLink.timeTicks }} · 成交明细 {{ diagnostics.quoteLink.detailTicks }} · 丢弃 {{ diagnostics.quoteLink.discarded }} · 请求错误 {{ diagnostics.quoteLink.rejected }}</p>
              <p>已收到实时前收 {{ diagnostics.rawCloses }} 只 · 已配对成交时间 {{ diagnostics.tradeTimes }} 只</p>
            </template>
            <p>持仓 {{ diagnostics.holdings }} · 实时价格 {{ diagnostics.verifiedPrices }} · 前收已确认 {{ diagnostics.confirmedCloses }} · 缺成交时间 {{ diagnostics.missingTimes }} · 冲突 {{ diagnostics.conflicts }}</p>
            <p>排队 {{ diagnostics.queued }} · 查询中 {{ diagnostics.inFlight ? 1 : 0 }} · 限频延后 {{ diagnostics.deferred }} 次 · 最近查询 {{ diagnostics.lastDurationMs }} ms · 最近失败 {{ referenceReasons[diagnostics.lastFailure ?? ''] ?? '无' }}</p>
            <div v-if="diagnostics.quotes?.length" class="quote-table">
              <table>
                <thead><tr><th>代码</th><th>模式 / 代次</th><th>尝试</th><th>最新价</th><th>前收</th><th>时间戳</th><th>成交明细</th><th>时间配对</th><th>状态 / 原因</th><th>下次检查（美东）</th><th>丢弃回调</th></tr></thead>
                <tbody><tr v-for="q in diagnostics.quotes" :key="q.symbol">
                  <td>{{ q.symbol }}</td><td>{{ q.subscriptionMode === 'PLAIN' ? '普通' : '增强' }} / {{ q.subscriptionGeneration }}</td>
                  <td>{{ q.subscriptionAttempt }}</td>
                  <td v-for="(ms,i) in [q.firstLastLatencyMs,q.firstCloseLatencyMs,q.firstTimestampLatencyMs]" :key="i">{{ ms == null ? '—' : ms + ' ms' }}</td>
                  <td>{{ q.firstDetailLatencyMs != null ? q.firstDetailLatencyMs + ' ms' : q.tradeDetailReceived ? '已收到' : '—' }}</td>
                  <td>{{ ({ NONE: '待确认', RT_TRADE_VOLUME: '成交明细', LAST_TIMESTAMP: '时间先到', PRICE_FIRST: '价格先到' })[q.pairingStatus] }}</td>
                  <td>{{ recoveryDescription(q) }}</td>
                  <td>{{ fmtEt(q.nextRetryAt) }}</td><td>{{ q.droppedCallbacks }}</td>
                </tr></tbody>
              </table>
              <p>耗时从本次订阅发出起算，横线表示尚未收到。已恢复时保留触发恢复的原因。</p>
            </div>
          </template>
        </el-card></el-tab-pane>
      <el-tab-pane label="跑批" name="jobs" lazy><JobsTab /></el-tab-pane>
      <el-tab-pane label="行情数据" name="marketdata" lazy><MarketDataTab :active="tab === 'marketdata'" /></el-tab-pane>
      <el-tab-pane label="连接事件" name="events" lazy><EventsTab :active="tab === 'events'" /></el-tab-pane>
    </el-tabs>
  </div>
</template>

<style scoped>
.quote-table { max-width: 100%; overflow-x: auto; font-size: 13px; }
.quote-table table { border-collapse: collapse; white-space: nowrap; text-align: left; }
.quote-table th, .quote-table td { padding: 8px; border-bottom: 1px solid var(--el-border-color-lighter); }
</style>
