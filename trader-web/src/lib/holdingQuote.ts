import type { LivePosition, LiveView } from '../api/account'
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

export function holdingQuote(p: LivePosition) {
  const quality = qualityLabel[p.priceStatus]
  const period = SESSION_LABEL[p.priceSession]
  const priceLabel = p.priceStatus === 'LIVE' ? (p.priceSession === 'RTH' ? '' : period) : quality
  const priceHint = [
    '盈透', period, quality, '成交 ' + fmtEt(p.lastTradeAt), '报价接收 ' + fmtEt(p.lastReceivedAt),
    '前收接收 ' + fmtEt(p.closeReceivedAt), p.referenceReady ? '基准已确认' : '涨跌基准待确认',
    '盈亏接收 ' + fmtEt(p.pnlReceivedAt),
  ].join(' · ')
  return { priceLabel, priceHint }
}
