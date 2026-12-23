import type { LivePosition, LiveView, QuoteRecovery } from '../api/account'
import { qualityLabel } from '../api/quotes'
import { SESSION_LABEL } from '../composables/useMarketClock'
import { fmtEt } from './format'

export function holdingSource(status?: LiveView['status']) {
  switch (status) {
    case 'DISCONNECTED': return '盈透已断线 · 显示最后收到的数据'
    case 'WARMING': return '盈透数据预热中'
    case 'LIVE': return '盈透实时'
    default: return '盈透实时暂不可用'
  }
}

export const referenceReasons: Record<string, string> = {
  SETTLING: '等待常规收盘落定', WAIT_CLOSE: '等待前收', CHECKING: '正在核实前收日期',
  VERIFIED: '已与盈透日线核对', REUSED: '沿用本交易日已核实前收', BASIS_UNKNOWN: '公司行动或前收口径待核实',
  CONFLICT: '前收冲突', PACING: '等待历史行情额度', TIMEOUT: '历史行情超时',
  INVALID_BAR: '日线日期或数据无效', PERMISSION: '历史行情权限不足', FAILED: '历史查询失败',
  EXHAUSTED: '已达到本日补偿上限', UNAVAILABLE: '等待有效行情',
}

export const linkLabels: Record<string, string> = {
  CONNECTED: '已连接', CONNECTING: '连接中', WAITING_FARM: '等待行情服务器',
  IDLE: '闲置', DISCONNECTED: '已断开', ERROR: '异常', RECONNECTING: '重连中',
  COOLDOWN: '等待重试', CONFLICT: '客户端身份冲突',
}
export const linkReasons: Record<string, string> = {
  DISCONNECTED: '连接中断', CONNECT_FAILED: '连接失败', FARM_TIMEOUT: '等待行情服务器超时',
  MISSING_BATCH: '多只行情持续缺失', IDENTITY_CONFLICT: '客户端身份冲突', BUDGET: '等待重连额度',
}

export const recoveryLabels = {
  LOADING: '行情加载中', READY: '正常', WAITING: '等待行情', RECOVERING: '行情恢复中',
  RECOVERED: '已恢复', DEGRADED: '普通行情运行', COOLDOWN: '行情暂不完整', RESTRICTED: '行情受限',
}
export const recoveryReasons: Record<string, string> = {
  NONE: '', NO_TYPE: '未收到行情类型', NO_LAST: '最新价待获取', NO_CLOSE: '前收待获取',
  NO_TIME: '缺少成交时间', UNPAIRED: '成交时间待确认', FARM: '等待行情服务器',
  PACING: '等待行情额度', PERMISSION: '行情权限不足', REJECTED: '订阅被拒绝',
  SEND_FAILED: '行情请求发送失败', NON_REALTIME: '延迟或冻结行情',
}

export function recoveryDescription(q: QuoteRecovery) {
  const detail = recoveryReasons[q.recoveryReason]
  const recovered = q.recoveryStatus === 'RECOVERED' || q.recoveryStatus === 'DEGRADED'
  return recoveryLabels[q.recoveryStatus] + (detail ? (recovered ? '（重订前：' + detail + '）' : ' · ' + detail) : '')
}

export function holdingQuote(p: LivePosition) {
  const quality = qualityLabel[p.priceStatus]
  const period = SESSION_LABEL[p.priceSession]
  let priceLabel = p.priceStatus === 'LIVE' ? (p.priceSession === 'RTH' ? '' : period) : quality
  const traded = SESSION_LABEL[p.lastTradeSession]
  if (p.priceStatus === 'UNCONFIRMED') {
    if (!p.lastTradeAt) priceLabel = '成交时间待确认'
    else if (p.priceReason === 'PREVIOUS_SESSION' && ['PRE', 'AFTER', 'OVERNIGHT', 'RTH'].includes(p.lastTradeSession)) priceLabel = traded + '价'
  }
  const reference = {
    CONFIRMED: '前收已确认', MISSING: '前收缺失', PENDING: '前收日期待核实',
    MISMATCH: '前收与盈透日线不一致', STALE: '前收暂不可用',
  }[p.referenceStatus] ?? (p.referenceReady ? '前收已确认' : '前收待核实')
  const source = p.referenceSource === 'IBKR_VERIFIED_CLOSE' ? '盈透缓存' : '盈透行情'
  const evidence = { RT_TRADE_VOLUME: '成交明细', LAST_TIMESTAMP: '配对时间', PRICE_FIRST: '价格先到配对', NONE: '等待成交证据' }[p.tradeEvidenceSource]
  const q = p.quoteRecovery
  if (q && p.priceReason !== 'PREVIOUS_SESSION' && p.priceStatus !== 'STALE') {
    if (q.recoveryStatus === 'WAITING' || q.recoveryStatus === 'RECOVERING') priceLabel = '行情恢复中'
    if (q.recoveryStatus === 'LOADING' && !p.referenceReady)
      priceLabel = p.last == null ? '行情加载中' : p.rawClose == null ? '前收待获取' : '成交时间待确认'
    if (q.recoveryStatus === 'COOLDOWN') priceLabel = recoveryLabels.COOLDOWN
    if (q.recoveryStatus === 'RESTRICTED' && q.recoveryReason !== 'NON_REALTIME') priceLabel = recoveryLabels.RESTRICTED
  }
  const link = p.quoteConnectionState
  if (link && link !== 'CONNECTED' && link !== 'IDLE') priceLabel = linkLabels[link] ?? '行情连接中'
  else if (q?.recoveryStatus === 'COOLDOWN') {
    priceLabel = p.last == null ? '暂无报价' : p.rawClose == null ? '前收待获取' : '成交时间待确认'
  } else if (p.priceStatus === 'LIVE' && !p.referenceReady && p.referenceStatus === 'PENDING') priceLabel = p.referenceReason === 'TIMEOUT' ? '前收核验超时' : p.referenceReason === 'PACING' ? '等待核验额度' : '前收核验中'
  if (p.referenceStatus === 'MISMATCH') priceLabel = [priceLabel, '前收冲突'].filter(Boolean).join(' · ')
  const priceHint = [
    '盈透', priceLabel || period, quality, evidence, '成交 ' + fmtEt(p.lastTradeAt), '报价接收 ' + fmtEt(p.lastReceivedAt),
    q && q.subscriptionAttempt > 0 && (q.subscriptionMode === 'PLAIN' ? '普通行情' : '增强行情') + ' 第 ' + q.subscriptionAttempt + ' 次',
    q && recoveryDescription(q),
    q?.nextRetryAt && '行情检查 ' + fmtEt(q.nextRetryAt),
    '前收基准日 ' + (p.referenceDate ?? '—'), reference, referenceReasons[p.referenceReason],
    p.referenceCheckedAt && '核验 ' + fmtEt(p.referenceCheckedAt),
    p.referenceNextRetryAt && '下次检查 ' + fmtEt(p.referenceNextRetryAt),
    source + '前收 ' + (p.priorClose?.toFixed(2) ?? '—'),
    '前收接收 ' + fmtEt(p.closeReceivedAt), '盈亏接收 ' + fmtEt(p.pnlReceivedAt),
  ].filter(Boolean).join(' · ')
  return { priceLabel, priceHint }
}
