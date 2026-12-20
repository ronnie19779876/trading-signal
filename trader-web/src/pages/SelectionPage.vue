<script setup lang="ts">
import { computed, onMounted, ref, useTemplateRef } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageHeader from '../components/PageHeader.vue'
import { selectionApi, simApi, type ScoreView, type SimOverview } from '../api/selection'
import type { AuditReport } from '../api/account'
import { getUniverse } from '../api/marketdata'
import { auditCheckLabel } from '../lib/audit'
import { errMsg, fmtEt, money } from '../lib/format'
import RankingTab from '../components/selection/RankingTab.vue'
import ChangesTab from '../components/selection/ChangesTab.vue'
import SectorsTab from '../components/selection/SectorsTab.vue'
import InputsTab from '../components/selection/InputsTab.vue'
import ScoreDrawer from '../components/selection/ScoreDrawer.vue'
import SimTab from '../components/selection/SimTab.vue'

/**
 * Quant selection page (§25.9, phase 6.3): the score date's summary and audit on top (failed checks only), then
 * five tabs: ranking, rating changes (vs the previous score date), sectors, data and audit, simulated trading
 * (§26). Clicking any row opens the detail drawer.
 * Scoring is read-only; the only write operations are adding a simulated trade (the "simulate" action on the top N
 * of the latest score date's ranking) and closing one.
 * Only trading days that have scores in the database can be selected; the "previous day" of rating changes also
 * comes from the list of score dates, not from the calendar.
 */
const days = ref<string[]>([])
const date = ref<string | null>(null)
const rows = ref<ScoreView[]>([])
const prev = ref<ScoreView[] | null>(null)
const audit = ref<AuditReport | null>(null)
const names = ref(new Map<string, string | null>())
const tab = ref('ranking')
const error = ref<string | null>(null)
const loading = ref(false)
const prevLoading = ref(false)
let loadSeq = 0

const daySet = computed(() => new Set(days.value))
const prevDate = computed(() => {
  if (!date.value) return null
  return days.value.find((d) => d < date.value!) ?? null   // days are sorted newest first
})

const inputsTab = useTemplateRef<{ load: () => void }>('inputsTab')
const simTab = useTemplateRef<{ load: () => void }>('simTab')

// ---- simulated trading: the overview is loaded separately so a failure does not affect scoring
const sim = ref<SimOverview | null>(null)
async function loadSim() {
  try {
    sim.value = await simApi.overview()
  } catch (e) {
    sim.value = null
    ElMessage.error('模拟交易概况取数失败：' + errMsg(e))
  }
}
/** The "simulate" column only appears on the ranking when the latest score date is the one being viewed */
const simTop = computed(() => (sim.value && sim.value.candidates.scoreDate === date.value ? sim.value.candidates.top : null))

async function simAdd(symbol: string) {
  // the preview computes the stop from the score date's bars on the fly (several seconds for the dev database through
  // the tunnel), so show a hint first
  const hint = ElMessage({ message: `正在计算 ${symbol} 的止损与入场日…`, type: 'info', duration: 0 })
  try {
    const p = await simApi.preview(symbol).finally(() => hint.close())
    const s = p.setup
    const legText = s.leg === 'CAP' ? `公式止损 ${s.formulaStop.toFixed(4)} 距离超过 10%，封顶` : s.leg === 'ZONE' ? '支撑区底 − 0.5×ATR' : '收盘 − 2×ATR'
    await ElMessageBox.confirm(
      `${p.symbol}（${p.scoreDate} 第 ${p.rank} 名）加入模拟池：\n` +
        `· 复权刷新（美东）${fmtEt(p.rehabFetchedAt)}\n· 入场：${p.plannedEntryDate} 起的第一个开盘价（开盘已不高于止损则取消）\n` +
        `· 止损 ${s.stop.toFixed(4)}（${legText}；评分日收盘 ${s.close}，ATR ${s.atr.toFixed(4)}）\n` +
        `· 止盈目标：${s.resistance !== null ? `压力区底 ${s.resistance}（开盘已越过则改用 +2R）` : '没有上方压力区，用入场 + 2R'}，到价只提示\n` +
        `· 仓位：等权，按评分日收盘估约 ${p.estimatedShares} 股（${money(p.estimatedNotional)}）；真实股数按入场那天的开盘价与可用现金定`,
      '模拟交易',
      { confirmButtonText: '加入', cancelButtonText: '取消', type: 'info', customStyle: { whiteSpace: 'pre-line', maxWidth: '560px' } },
    )
    await simApi.add(symbol, p.setupFingerprint)
    ElMessage.success(`${symbol} 已加入模拟池，${p.plannedEntryDate} 起第一个开盘入场（收盘后的作业里落账）`)
    await loadSim()
    simTab.value?.load()
  } catch (e) {
    if (e === 'cancel' || e === 'close') return
    ElMessage.error(errMsg(e))
  }
}

async function load() {
  // Taken before the first await, and checked in catch/finally too: an older load that fails or finishes last
  // must not overwrite the newer one's error or clear its spinner (found in the 2026-10-31 review).
  const seq = ++loadSeq
  loading.value = true
  error.value = null
  try {
    if (!days.value.length) {
      const ds = await selectionApi.days(5000)
      if (seq !== loadSeq) return
      days.value = ds
      if (!date.value) date.value = ds[0] ?? null
    }
    if (!date.value) {
      rows.value = []
      prev.value = null
      prevLoading.value = false
      const a = await selectionApi.audit()
      if (seq !== loadSeq) return
      audit.value = a
      return
    }
    // The previous score date is only used by "rating changes", so it is loaded separately and does not block the current
    // day (dev database through the tunnel: 494 rows a day, about 360 kB). loadSeq (taken at the top of load()) discards
    // responses from superseded loads, so a slow earlier date cannot overwrite a newer one.
    const p = prevDate.value
    prev.value = null
    prevLoading.value = !!p
    if (p) {
      selectionApi.scores(p)
        .then((pr) => { if (seq === loadSeq) prev.value = pr })
        .catch((e) => { if (seq === loadSeq) error.value = '上一评分日取数失败：' + errMsg(e) })
        .finally(() => { if (seq === loadSeq) prevLoading.value = false })
    }
    const [r, a] = await Promise.all([selectionApi.scores(date.value), selectionApi.audit(date.value)])
    if (seq !== loadSeq) return
    rows.value = r
    audit.value = a
  } catch (e) {
    if (seq === loadSeq) error.value = errMsg(e)
  } finally {
    if (seq === loadSeq) loading.value = false
  }
}

async function refresh() {
  days.value = []
  await Promise.all([load(), loadSim()])
  inputsTab.value?.load()
  simTab.value?.load()
}

async function pickDate(d: string | null) {
  date.value = d
  await load()
}

const summary = computed(() => (audit.value?.summary ?? {}) as Record<string, number | string | undefined>)
const failed = computed(() => (audit.value?.checks ?? []).filter((c) => !c.ok).map((c) => ({ ...c, label: auditCheckLabel(c.name) })))
const strongBuy = computed(() => rows.value.filter((r) => r.rating === 'STRONG_BUY').length)

const drawer = ref(false)
const opened = ref<ScoreView | null>(null)
function open(row: ScoreView) {
  opened.value = row
  drawer.value = true
}

onMounted(() => {
  void load()
  void loadSim()
  getUniverse().then((u) => (names.value = new Map(u.map((i) => [i.symbol, i.nameCn ?? i.name])))).catch(() => { /* Chinese names are just a nice-to-have */ })
})
</script>

<template>
  <div class="page">
    <PageHeader title="量化选股" hint="四因子评分（估值、成长、盈利、动能，模型 F1）：每个交易日美东 18:30 给标普 500 与纳指 100 的普通股打分，板块内排名、强制分布评级。只记录，不触发信号、不下单">
      <template #actions>
        <el-date-picker :model-value="date" type="date" value-format="YYYY-MM-DD" size="small" style="width: 140px" :clearable="false"
                        :disabled-date="(d: Date) => !daySet.has(d.toLocaleDateString('sv-SE'))" @update:model-value="pickDate" />
        <el-button size="small" :loading="loading" @click="refresh">刷新</el-button>
      </template>
    </PageHeader>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" />
    <el-alert v-if="!loading && !error && !days.length" type="info" show-icon :closable="false"
              title="还没有评分。输入补齐后跑一次重放（POST /api/selection/replay），或等每日 18:30 的评分作业" />

    <section v-if="audit && date" class="panel">
      <div class="panel__head">
        <h3>{{ date }} 概况</h3>
        <el-tag size="small" :type="audit.ok ? 'success' : 'danger'" effect="plain">审计{{ audit.ok ? '通过' : '不通过' }}</el-tag>
        <span class="panel__src">模型 {{ summary.model ?? 'F1' }}<template v-if="prevDate"> · 上一评分日 {{ prevDate }}</template></span>
      </div>
      <div class="kv-grid">
        <div class="kv"><label>打分 / 范围</label><b class="num">{{ summary.scored ?? rows.length }} / {{ summary.targets ?? '—' }}</b></div>
        <div class="kv"><label>评级</label><b class="num">{{ summary.rated ?? '—' }}</b></div>
        <div class="kv"><label>强烈买入</label><b class="num up">{{ strongBuy }}</b></div>
        <div class="kv"><label>排除</label><b class="num">{{ rows.filter((r) => r.exclusion).length }}</b></div>
      </div>
      <div v-if="failed.length" class="issues">
        <div v-for="c in failed" :key="c.name" class="issue" :class="{ 'issue--critical': c.critical }">
          <el-tag size="small" :type="c.critical ? 'danger' : 'warning'">{{ c.critical ? '关键' : '提示' }}</el-tag>
          <b>{{ c.label }}</b><span>{{ c.detail }}</span>
        </div>
      </div>
    </section>

    <el-tabs v-model="tab" v-loading="loading && !rows.length">
      <el-tab-pane label="评分榜" name="ranking" lazy>
        <RankingTab :rows="rows" :names="names" :sim-top="simTop" @open="open" @sim-add="simAdd" />
      </el-tab-pane>
      <el-tab-pane label="评级变动" name="changes" lazy>
        <div v-loading="prevLoading || loading">
          <ChangesTab v-if="!prevLoading && !loading" :rows="rows" :prev="prev" :prev-date="prevDate" :names="names" @open="open" />
        </div>
      </el-tab-pane>
      <el-tab-pane label="板块" name="sectors" lazy>
        <SectorsTab :rows="rows" />
      </el-tab-pane>
      <el-tab-pane label="数据与审计" name="inputs" lazy>
        <InputsTab ref="inputsTab" :audit="audit" />
      </el-tab-pane>
      <el-tab-pane name="sim" lazy>
        <template #label>模拟交易<el-badge v-if="sim?.targetAlerts" :value="sim.targetAlerts" type="warning" class="tab-badge" /></template>
        <SimTab ref="simTab" :overview="sim" :names="names" @changed="loadSim" />
      </el-tab-pane>
    </el-tabs>

    <ScoreDrawer v-model="drawer" :row="opened" :name="opened ? names.get(opened.symbol) ?? null : null" />
  </div>
</template>

<style scoped>
.up { color: var(--tr-up); }
.tab-badge { margin-left: 4px; }
.tab-badge :deep(.el-badge__content) { position: static; transform: none; }
.issues { margin-top: 10px; display: flex; flex-direction: column; gap: 6px; }
.issue { display: flex; align-items: baseline; gap: 8px; flex-wrap: wrap; font-size: 13px; }
.issue--critical b { color: var(--el-color-danger); }
</style>
