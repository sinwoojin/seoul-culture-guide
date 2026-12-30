export type Saved = {
  key: string; uid: string; title: string; kind: string; date: string;
  time: string; notice: string; product: string;
}

export const BOOKING_STORAGE_KEY = 'culture-bookings-v1'

export function safeUrl(value: string) {
  const url = new URL(value)
  if (value.length > 2048 || url.protocol !== 'https:' || url.username || url.password) {
    throw new Error('HTTPS 링크를 확인해 주세요.')
  }
  return url
}

export function productKey(value: string) {
  const url = safeUrl(value)
  url.hash = ''
  if (!url.port && url.hostname === 'nol.yanolja.com' && url.pathname.startsWith('/ticket/products/')) {
    const id = url.pathname.slice('/ticket/products/'.length).replace(/\/$/, '')
    if (!/^[a-z0-9]{1,32}$/i.test(id)) throw new Error('상품 번호를 확인해 주세요.')
    return `nol:${id.toUpperCase()}`
  }
  if (!url.port && url.hostname === 'ticket.interpark.com' && url.pathname.toLowerCase() === '/ticket/goods/goodsinfo.asp') {
    const matches = [...url.searchParams].filter(([key]) => key.toLowerCase() === 'goodscode')
    if (matches.length !== 1 || !/^[a-z0-9]{1,32}$/i.test(matches[0][1])) throw new Error('상품 번호를 확인해 주세요.')
    return `nol:${matches[0][1].toUpperCase()}`
  }
  return url.href
}

function validDate(date: string) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) return false
  const value = new Date(`${date}T00:00:00Z`)
  return !Number.isNaN(value.getTime()) && value.toISOString().slice(0, 10) === date
}

function isSaved(value: unknown): value is Saved {
  if (!value || typeof value !== 'object') return false
  const entry = value as Record<keyof Saved, unknown>
  try {
    return typeof entry.key === 'string' && typeof entry.uid === 'string' && /^[a-f0-9]{32}$/.test(entry.uid)
      && typeof entry.title === 'string' && entry.title.trim().length > 0 && entry.title.length <= 150
      && (entry.kind === '일반예매' || entry.kind === '선예매')
      && typeof entry.date === 'string' && validDate(entry.date)
      && typeof entry.time === 'string' && /^(?:[01]\d|2[0-3]):[0-5]\d$/.test(entry.time)
      && typeof entry.notice === 'string' && !!safeUrl(entry.notice)
      && typeof entry.product === 'string' && productKey(entry.product) === entry.key
  } catch { return false }
}

export function parseBookings(raw: string | null): Saved[] {
  try {
    const value: unknown = JSON.parse(raw ?? '[]')
    if (!Array.isArray(value)) return []
    const seen = new Set<string>()
    return value.filter((entry): entry is Saved => {
      if (!isSaved(entry) || seen.has(entry.uid)) return false
      seen.add(entry.uid)
      return true
    })
  } catch { return [] }
}

export function loadBookings(): Saved[] {
  return parseBookings(localStorage.getItem(BOOKING_STORAGE_KEY))
}

export function upsertBooking(current: Saved[], input: Omit<Saved, 'uid' | 'key'>, newUid: string, editing?: Saved): Saved[] {
  const key = productKey(input.product)
  const match = editing
    ? current.find(entry => entry.uid === editing.uid)
    : current.find(entry => entry.key === key && entry.kind === input.kind && entry.date === input.date && entry.time === input.time)
  if (editing && !match) throw new Error('다른 탭에서 삭제된 일정입니다. 새 일정으로 저장해 주세요.')
  if (editing && match && (Object.keys(editing) as (keyof Saved)[]).some(field => editing[field] !== match[field])) {
    throw new Error('다른 탭에서 수정된 일정입니다. 최신 일정을 다시 열어 주세요.')
  }
  if (editing && current.some(entry => entry.uid !== editing.uid && entry.key === key
    && entry.kind === input.kind && entry.date === input.date && entry.time === input.time)) {
    throw new Error('같은 예매 일정이 이미 있습니다. 날짜 또는 시각을 확인해 주세요.')
  }
  const entry = { ...input, title: input.title.trim(), notice: safeUrl(input.notice).href,
    product: safeUrl(input.product).href, key, uid: match?.uid ?? newUid }
  if (!isSaved(entry)) throw new Error('행사 제목과 예매 날짜·시각을 확인해 주세요.')
  return [...current.filter(item => item.uid !== entry.uid), entry]
}

export async function changeBookings(change: (current: Saved[]) => Saved[]): Promise<Saved[]> {
  const write = () => {
    const next = change(loadBookings())
    localStorage.setItem(BOOKING_STORAGE_KEY, JSON.stringify(next))
    return next
  }
  // Serialize cross-tab read/modify/write when Web Locks is available.
  // Older browsers still read the latest storage at the moment of the action.
  return navigator.locks ? navigator.locks.request(BOOKING_STORAGE_KEY, write) : write()
}
