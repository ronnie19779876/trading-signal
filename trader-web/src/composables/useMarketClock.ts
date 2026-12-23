import { computed, onBeforeUnmount, ref } from 'vue'
import { getSession, type MarketSession, type SessionView } from '../api/quotes'

export type Session = MarketSession
export const SESSION_LABEL: Record<Session, string> = {
  PRE: '盘前', RTH: '盘中', AFTER: '盘后', CLOSED: '休市', OVERNIGHT: '夜盘', UNKNOWN: '时段待确认', WEEKEND: '周末',
}
const ET = 'America/New_York'

interface EtParts {
  date: string
  weekday: number
  minutes: number
  clock: string
}

/**
 * Split an instant into US/Eastern calendar date, weekday and minutes since midnight. Intl does the time-zone and
 * DST conversion; hourCycle h23 avoids the "24:00" that some engines produce for midnight with hour12: false.
 */
function etParts(t: Date): EtParts {
  const f = new Intl.DateTimeFormat('en-CA', {
    timeZone: ET, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit',
    hourCycle: 'h23', weekday: 'short',
  })
  const p = Object.fromEntries(f.formatToParts(t).map((x) => [x.type, x.value]))
  const wd = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'].indexOf(p.weekday)
  return {
    date: `${p.year}-${p.month}-${p.day}`,
    weekday: wd,
    minutes: Number(p.hour) * 60 + Number(p.minute),
    clock: `${p.hour}:${p.minute}:${p.second}`,
  }
}

// One server anchor and one timer across header, dashboard and account.
const view = ref<SessionView | null>(null)
const now = ref(new Date())
let anchor = Date.now()
let sampled = performance.now()
let due = 0
let pending = false
let users = 0
let timer = 0
async function sync() {
  if (pending || document.hidden) return
  pending = true
  try {
    const v = await getSession()
    anchor = Date.parse(v.serverTime)
    sampled = performance.now()
    now.value = new Date(anchor)
    view.value = v
    due = sampled + (v.calendarReady ? 60000 : 10000)
  } catch {
    view.value = null
    due = performance.now() + 5000
  } finally {
    pending = false
  }
}
function tick() {
  if (document.hidden) return
  const t = performance.now()
  now.value = new Date(anchor + t - sampled)
  if (view.value && now.value.getTime() >= Date.parse(view.value.nextTransition)) {
    view.value = null
    due = 0
  }
  if (t >= due) void sync()
}
const events = ['online', 'pageshow', 'focus']
export function useMarketClock() {
  if (++users === 1) {
    void sync()
    timer = window.setInterval(tick, 1000)
    document.addEventListener('visibilitychange', sync)
    events.forEach(e => window.addEventListener(e, sync))
  }
  onBeforeUnmount(() => {
    if (--users) return
    window.clearInterval(timer)
    document.removeEventListener('visibilitychange', sync)
    events.forEach(e => window.removeEventListener(e, sync))
  })
  const et = computed(() => etParts(now.value))
  const session = computed<Session>(() => view.value?.session ?? 'UNKNOWN')
  const nextOpen = computed(() => {
    const t = view.value?.nextRegularOpen
    if (!t) return '—'
    const open = etParts(new Date(t))
    return (open.date === et.value.date ? '今天' : open.date.slice(5)) + ' ' + open.clock.slice(0, 5)
  })
  const halfDay = computed(() => view.value?.halfDay ?? false)
  return { et, session, nextOpen, halfDay, view }
}
