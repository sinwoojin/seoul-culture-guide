import { StrictMode, useEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { createRoot } from 'react-dom/client'
import './style.css'
import { BOOKING_STORAGE_KEY, changeBookings, loadBookings, productKey, upsertBooking } from './bookings'
import type { Saved } from './bookings'

type Item = {
  source: 'seoul' | 'kopis'; id: string; title: string; category: string; district: string | null;
  venue: string; startDate: string; endDate: string; scheduleText: string; occurrenceStatus: string;
  occurrenceDays: { date: string; status: string; times: string[] }[];
  sourceUrl: string | null; bookingLinks: { name: string; url: string }[]; listed: boolean;
}
type SourceStatus = { status: string; coverage: string; lastSuccessAt?: string | null }
type Sources = Record<Item['source'], SourceStatus>
type Listing = { today: string; events: Item[]; sources: Sources }
type Match = { source: Item['source']; id: string; title: string }

const genres: Record<string, string> = {
  exhibition: '전시', film: '영화', concert: '콘서트', music: '음악회',
  theatre: '연극', musical: '뮤지컬', dance: '무용', other: '기타',
}
const sourceNames = { seoul: '서울문화포털', kopis: 'KOPIS' }
const districts = ['종로구', '중구', '용산구', '성동구', '광진구', '동대문구', '중랑구', '성북구', '강북구', '도봉구',
  '노원구', '은평구', '서대문구', '마포구', '양천구', '강서구', '구로구', '금천구', '영등포구', '동작구', '관악구',
  '서초구', '강남구', '송파구', '강동구']

class RequestError extends Error {
  constructor(readonly code: string, readonly today?: string) { super(code) }
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`/api/v1${path}`, init)
  if (!response.ok) {
    const error = await response.json().catch(() => ({}))
    throw new RequestError(error.code ?? `HTTP ${response.status}`, error.today)
  }
  return response.json()
}

function week(today: string) {
  const day = new Date(`${today}T00:00:00Z`)
  if (day.getUTCDay() === 0) return [today, today]
  day.setUTCDate(day.getUTCDate() + (6 - day.getUTCDay()))
  const saturday = day.toISOString().slice(0, 10)
  day.setUTCDate(day.getUTCDate() + 1)
  return [saturday, day.toISOString().slice(0, 10)]
}

function dateLabel(value: string) {
  return new Intl.DateTimeFormat('ko-KR', { month: 'long', day: 'numeric', weekday: 'short', timeZone: 'UTC' })
    .format(new Date(`${value}T00:00:00Z`))
}

function downloadCalendar(entry: Saved) {
  const escape = (value: string) => value.replaceAll('\\', '\\\\').replaceAll('\n', '\\n').replaceAll(',', '\\,').replaceAll(';', '\\;')
  const timestamp = (value: Date) => value.toISOString().replace(/[-:]/g, '').split('.')[0] + 'Z'
  const fold = (line: string) => {
    const encoder = new TextEncoder()
    let output = ''
    let length = 0
    for (const character of line) {
      const bytes = encoder.encode(character).length
      if (length + bytes > 75) { output += '\r\n '; length = 1 }
      output += character
      length += bytes
    }
    return output
  }
  const lines = ['BEGIN:VCALENDAR', 'VERSION:2.0', 'PRODID:-//Culture Web//Booking//KO', 'BEGIN:VEVENT',
    `UID:${entry.uid}@culture-web`, `DTSTAMP:${timestamp(new Date())}`,
    `DTSTART:${timestamp(new Date(`${entry.date}T${entry.time}:00+09:00`))}`,
    `SUMMARY:${escape(`${entry.title} · ${entry.kind}`)}`, `URL:${entry.notice}`,
    `DESCRIPTION:${escape(`공식 예매 공지: ${entry.notice}`)}`, 'END:VEVENT', 'END:VCALENDAR', '']
  const url = URL.createObjectURL(new Blob([lines.map(fold).join('\r\n')], { type: 'text/calendar;charset=utf-8' }))
  const link = document.createElement('a')
  link.href = url
  link.download = 'booking.ics'
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function Booking({ active }: { active: boolean }) {
  const [saved, setSaved] = useState<Saved[]>(() => {
    try { return loadBookings() } catch { return [] }
  })
  const [product, setProduct] = useState('')
  const [title, setTitle] = useState('')
  const [kind, setKind] = useState('일반예매')
  const [date, setDate] = useState('')
  const [time, setTime] = useState('')
  const [notice, setNotice] = useState('')
  const [editing, setEditing] = useState<Saved>()
  const editingUid = editing?.uid
  const [candidates, setCandidates] = useState<Match[]>([])
  const [message, setMessage] = useState('')
  const [saving, setSaving] = useState(false)
  const lookupRevision = useRef(0)
  const lookupRequest = useRef<AbortController | undefined>(undefined)

  function invalidateLookup() {
    lookupRevision.current++
    lookupRequest.current?.abort()
  }
  useEffect(() => {
    const update = (event: StorageEvent) => {
      if (event.key !== BOOKING_STORAGE_KEY && event.key !== null) return
      try { setSaved(loadBookings()) } catch { setMessage('저장소에 접근할 수 없습니다.') }
    }
    addEventListener('storage', update)
    return () => {
      removeEventListener('storage', update)
      lookupRevision.current++
      lookupRequest.current?.abort()
    }
  }, [])

  useEffect(() => {
    if (!active) { lookupRevision.current++; lookupRequest.current?.abort() }
  }, [active])

  function changeProduct(value: string) {
    invalidateLookup()
    setProduct(value)
    setCandidates([])
    setTitle('')
    setMessage('')
  }
  async function lookup() {
    invalidateLookup()
    setCandidates([])
    const revision = lookupRevision.current
    const controller = new AbortController()
    lookupRequest.current = controller
    const timeout = setTimeout(() => controller.abort(), 5000)
    try {
      productKey(product)
      const result = await request<{ matches: Match[] }>('/event-link-lookup', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ url: product }), signal: controller.signal,
      })
      if (revision !== lookupRevision.current) return
      const titles = [...new Set(result.matches.map(match => match.title))]
      if (titles.length === 1) setTitle(titles[0])
      if (titles.length > 1) setCandidates(result.matches)
      setMessage(result.matches.length === 1 ? '공개 행사와 연결했습니다.'
        : titles.length === 1 ? '여러 출처에서 같은 행사 제목을 확인했습니다.'
        : titles.length > 1 ? '여러 행사가 검색됐어요. 제목을 선택하거나 직접 입력해 주세요.'
        : '행사 제목을 직접 입력해 저장할 수 있어요.')
    } catch {
      if (revision === lookupRevision.current) setMessage('링크를 확인할 수 없어요. 제목을 직접 입력해도 됩니다.')
    } finally {
      clearTimeout(timeout)
      if (lookupRequest.current === controller) lookupRequest.current = undefined
    }
  }

  function resetForm() {
    invalidateLookup()
    setProduct(''); setTitle(''); setKind('일반예매'); setDate(''); setTime(''); setNotice(''); setEditing(undefined); setCandidates([])
  }

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    invalidateLookup()
    setSaving(true)
    try {
      const uid = Array.from(crypto.getRandomValues(new Uint8Array(16)), byte => byte.toString(16).padStart(2, '0')).join('')
      const next = await changeBookings(current => upsertBooking(current,
        { product, title, kind, date, time, notice }, uid, editing))
      setSaved(next)
      setMessage(editingUid ? '예매 일정을 수정했습니다.' : '이 브라우저에 예매 일정을 저장했습니다.')
      if (editingUid) resetForm()
    } catch (error) { setMessage(error instanceof Error ? error.message : '저장하지 못했습니다.') }
    finally { setSaving(false) }
  }
  async function remove(uid: string) {
    try {
      setSaved(await changeBookings(current => current.filter(entry => entry.uid !== uid)))
      if (uid === editingUid) resetForm()
    } catch { setMessage('저장소에 접근할 수 없습니다.') }
  }
  function edit(entry: Saved) {
    invalidateLookup()
    setEditing(entry); setCandidates([]); setProduct(entry.product); setTitle(entry.title); setKind(entry.kind)
    setDate(entry.date); setTime(entry.time); setNotice(entry.notice); setMessage('')
  }
  return <section className="booking">
    <h2>예매 시작</h2>
    <form onSubmit={save} className="entry-form">
      <label>예매 상품 링크<span className="input-row"><input type="url" required value={product} onChange={e => changeProduct(e.target.value)} placeholder="https://" /><button type="button" onClick={lookup}>행사 찾기</button></span></label>
      <label>행사 제목<input required maxLength={150} value={title} onChange={e => { invalidateLookup(); setCandidates([]); setTitle(e.target.value) }} /></label>
      {candidates.length > 0 && <div aria-label="검색된 행사">{candidates.map(match =>
        <button type="button" key={match.source + ':' + match.id} onClick={() => { setTitle(match.title); setCandidates([]); setMessage('행사 제목을 선택했습니다.') }}>
          {match.title} · {sourceNames[match.source]}
        </button>)}</div>}
      <label>예매 유형<select name="kind" value={kind} onChange={e => setKind(e.target.value)}><option>일반예매</option><option>선예매</option></select></label>
      <div className="input-row"><label>오픈 날짜<input type="date" name="date" required value={date} onChange={e => setDate(e.target.value)} /></label><label>오픈 시각 · 한국<input type="time" name="time" required value={time} onChange={e => setTime(e.target.value)} /></label></div>
      <label>공식 오픈 공지 링크<input type="url" name="notice" placeholder="https://" required value={notice} onChange={e => setNotice(e.target.value)} /></label>
      <button className="primary" disabled={saving}>{editingUid ? '일정 수정' : '일정 저장'}</button>
      {<button type="button" disabled={saving} onClick={() => { resetForm(); setMessage('') }}>{editingUid ? '수정 취소' : '입력 초기화'}</button>}
      {message && <p role="status">{message}</p>}
    </form>
    {[...saved].sort((a, b) => (a.date + a.time).localeCompare(b.date + b.time)).map(entry =>
      <article className="saved" key={entry.uid}><h3>{entry.title}</h3><p>{entry.kind} · {dateLabel(entry.date)} {entry.time}</p>
        <div className="actions"><a href={entry.notice} target="_blank" rel="noreferrer">공식 공지</a>
          <button onClick={() => downloadCalendar(entry)}>캘린더 파일</button><button disabled={saving} onClick={() => edit(entry)}>수정</button><button disabled={saving} onClick={() => remove(entry.uid)}>삭제</button></div>
      </article>
    )}
    {saved.length > 0 && <p className="muted">같은 파일을 다시 가져오면 캘린더 앱에 따라 일정이 중복될 수 있어요.</p>}
  </section>
}

function SourceNotice({ source, status }: { source: Item['source']; status: SourceStatus }) {
  const name = sourceNames[source]
  return <>
    {status.coverage !== 'complete' && <p className="muted">{name} · 조회 기간 일부가 미수집 상태예요.</p>}
    {status.status === 'stale' && <p className="muted">{name} · 이전 수집 데이터를 표시하고 있어요.{status.lastSuccessAt ? ` 마지막 수집: ${new Date(status.lastSuccessAt).toLocaleString('ko-KR', { timeZone: 'Asia/Seoul' })}` : ''}</p>}
  </>
}

function Details({ item, sourceStatus }: { item: Item; sourceStatus?: SourceStatus }) {
  const uncertain = item.occurrenceDays.some(day => day.status === 'checkOfficial')
  const state = { notScheduled: '선택한 날짜에 관람 일정 없음', notCollected: '선택한 날짜의 수집 기록 없음',
    checkOfficial: '공식 일정 확인 필요', confirmed: uncertain ? '일부 관람 일정 확인 필요' : '관람 일정 확인' }[item.occurrenceStatus]
  return <article className="detail">
    <div className={`art art-${item.category}`}><span>{genres[item.category]}</span></div>
    <p className="muted">{sourceNames[item.source]}</p>
    <h2>{item.title}</h2>
    <p>{item.venue}{item.district ? ` · ${item.district}` : ''}</p>
    <p>{dateLabel(item.startDate)} ~ {dateLabel(item.endDate)}</p>
    <p>{state}</p>
    {sourceStatus && <SourceNotice source={item.source} status={sourceStatus} />}
    {(item.occurrenceStatus === 'checkOfficial' || uncertain) && item.scheduleText && <p className="muted">공식 안내 시간: {item.scheduleText}</p>}
    {item.occurrenceDays.map(day => <p key={day.date}>{dateLabel(day.date)} {day.status === 'checkOfficial' ? '공식 일정 확인 필요' : day.times.join(' · ')}</p>)}
    {!item.listed && <p>최근 목록에서 확인되지 않음</p>}
    <p className="muted">예매 오픈 시각 미확인</p>
    <div className="actions">
      {item.sourceUrl && <a href={item.sourceUrl} target="_blank" rel="noreferrer">공식 안내</a>}
      {item.bookingLinks.filter(link => link.url !== item.sourceUrl).map(link =>
        <a key={link.url} href={link.url} target="_blank" rel="noreferrer">{link.name}</a>)}
      {item.venue && <a target="_blank" rel="noreferrer" href={`https://map.naver.com/p/search/${encodeURIComponent(item.venue)}`}>지도 열기</a>}
    </div>
  </article>
}

function App() {
  const [route, setRoute] = useState(location.pathname + location.search)
  const [data, setData] = useState<Listing>()
  const [item, setItem] = useState<Item>()
  const [sourceStatus, setSourceStatus] = useState<SourceStatus>()
  const [error, setError] = useState<RequestError>()
  const [sharedRoute, setSharedRoute] = useState<string>()
  const [retry, setRetry] = useState(0)
  const [periodBusy, setPeriodBusy] = useState(false)
  const [failedPeriod, setFailedPeriod] = useState<boolean>()
  const periodRequest = useRef<AbortController | undefined>(undefined)
  const shareRevision = useRef(0)
  const detail = route.match(/^\/events\/(seoul|kopis)\/([a-zA-Z0-9]+)(?:\?|$)/)
  const booking = route.startsWith('/booking')
  const filters = new URLSearchParams(route.split('?')[1])
  useEffect(() => {
    const update = () => { shareRevision.current++; setSharedRoute(undefined); setFailedPeriod(undefined); periodRequest.current?.abort(); setRoute(location.pathname + location.search) }
    addEventListener('popstate', update)
    return () => removeEventListener('popstate', update)
  }, [])
  useEffect(() => {
    if (booking) return
    const controller = new AbortController()
    const options = { signal: controller.signal }
    setData(undefined); setItem(undefined); setSourceStatus(undefined); setError(undefined)
    const onError = (failure: unknown) => {
      if (!controller.signal.aborted) setError(failure instanceof RequestError ? failure : new RequestError('UNAVAILABLE'))
    }
    if (detail) {
      const dates = new URLSearchParams()
      for (const key of ['from', 'to']) if (filters.has(key)) dates.set(key, filters.get(key) ?? '')
      request<{ event: Item; sourceStatus: SourceStatus }>(`/events/${detail[1]}/${detail[2]}?${dates}`, options).then(r => {
        if (!controller.signal.aborted) { setItem(r.event); setSourceStatus(r.sourceStatus) }
      }).catch(onError)
    } else {
      request<Listing>(`/events?${filters}`, options).then(result => { if (!controller.signal.aborted) setData(result) }).catch(onError)
    }
    return () => controller.abort()
  }, [route, retry])
  function navigate(path: string) {
    if (route === path) return
    history.pushState(null, '', path)
    shareRevision.current++
    setSharedRoute(undefined)
    setFailedPeriod(undefined)
    periodRequest.current?.abort()
    setRoute(path)
  }
  function filter(key: string, value: string) {
    if (value) filters.set(key, value)
    else filters.delete(key)
    navigate(`/?${filters}`)
  }
  function choosePeriod(today: string, weekend: boolean) {
    const [from, to] = weekend ? week(today) : [today, today]
    filters.set('from', from); filters.set('to', to)
    const path = `/?${filters}`
    if (path === route) setRetry(value => value + 1)
    else navigate(path)
  }
  async function refreshPeriod(weekend: boolean) {
    periodRequest.current?.abort()
    const controller = new AbortController()
    periodRequest.current = controller
    setPeriodBusy(true)
    setFailedPeriod(undefined)
    setError(undefined)
    const query = new URLSearchParams(filters)
    query.delete('from'); query.delete('to')
    try {
      const fresh = await request<Listing>(`/events?${query}`, { signal: controller.signal })
      if (!controller.signal.aborted) choosePeriod(fresh.today, weekend)
    } catch (failure) {
      if (!controller.signal.aborted) {
        setFailedPeriod(weekend)
        setError(failure instanceof RequestError ? failure : new RequestError('UNAVAILABLE'))
      }
    } finally {
      if (periodRequest.current === controller) { periodRequest.current = undefined; setPeriodBusy(false) }
    }
  }
  function recoverDate(today: string) {
    if (detail) {
      const [from, to] = week(today)
      const dates = new URLSearchParams({ from, to })
      navigate(`/events/${detail[1]}/${detail[2]}?${dates}`)
    } else choosePeriod(today, true)
  }
  async function share() {
    const revision = ++shareRevision.current
    const url = location.href
    try {
      await navigator.clipboard.writeText(url)
      if (revision === shareRevision.current && location.href === url) setSharedRoute(route)
    } catch { if (revision === shareRevision.current) setSharedRoute(undefined) }
  }
  const today = data?.today ?? error?.today
  return <main>
    <header className="shell-header"><a href="/" className="wordmark" onClick={e => { e.preventDefault(); navigate('/') }}>서울 문화생활</a><button onClick={share}>{sharedRoute === route ? '복사됨' : '링크 공유'}</button></header>
    <nav aria-label="화면 선택"><button aria-current={!booking ? 'page' : undefined} onClick={() => navigate('/')}>관람하기</button>
      <button aria-current={booking ? 'page' : undefined} onClick={() => navigate('/booking')}>예매 시작</button></nav>
    <div hidden={!booking}><Booking active={booking} /></div>
    {!booking && <>
      {detail ? item && <Details item={item} sourceStatus={sourceStatus} /> : <>
        <section className="heading"><h1>이번엔 어디 갈까요?</h1><p>서울의 전시와 공연을 날짜별로 찾아보세요.</p></section>
        <div className="filters">
          <button disabled={periodBusy} onClick={() => refreshPeriod(false)}>오늘</button>
          <button disabled={periodBusy} onClick={() => refreshPeriod(true)}>이번 주말</button>
          <select aria-label="자치구" value={filters.get('district') ?? ''} onChange={e => filter('district', e.target.value)}>
            <option value="">서울 전체</option>{districts.map(d => <option key={d}>{d}</option>)}
          </select>
          <select aria-label="장르" value={filters.get('category') ?? ''} onChange={e => filter('category', e.target.value)}>
            <option value="">전체 장르</option>{Object.entries(genres).map(([key, value]) => <option value={key} key={key}>{value}</option>)}
          </select>
        </div>
        {filters.has('district') && <p className="muted">자치구가 확인되지 않은 공연은 서울 전체에서 볼 수 있어요.</p>}
        {data && Object.entries(data.sources).map(([key, value]) => <SourceNotice key={key} source={key as Item['source']} status={value} />)}
        {data?.events.length === 0 && Object.values(data.sources).every(value => value.coverage === 'complete') &&
          <p className="muted">선택한 조건에 해당하는 행사가 없어요.</p>}
        <section className="event-grid" aria-label="행사 목록">
          {data?.events.map(event => {
            const [from, to] = filters.has('from') && filters.has('to')
              ? [filters.get('from')!, filters.get('to')!] : week(data.today)
            const href = `/events/${event.source}/${event.id}?from=${from}&to=${to}`
            return <a className="card" key={`${event.source}:${event.id}`} href={href} onClick={e => { e.preventDefault(); navigate(href) }}>
              <div className={`art art-${event.category}`}><span>{genres[event.category]}</span></div>
              <div className="card-body"><p className="muted">{sourceNames[event.source]}</p><h2>{event.title}</h2>
                <p>{event.venue}</p><p>{event.occurrenceDays.map(day => dateLabel(day.date)).join(' · ')}</p>
                {(event.occurrenceStatus === 'checkOfficial' || event.occurrenceDays.some(day => day.status === 'checkOfficial')) && <p className="muted">공식 일정 확인 필요</p>}</div>
            </a>
          })}
        </section>
      </>}
      {!error && !data && !item && <p role="status">행사를 불러오는 중이에요.</p>}
      {error && <section className="notice" role="status">
        <p>{error.code === 'DATE_OUT_OF_RANGE' ? '이 링크의 관람 날짜가 조회 범위를 벗어났어요.' : '행사를 불러오지 못했어요.'}</p>
        {failedPeriod !== undefined
          ? <button disabled={periodBusy} onClick={() => refreshPeriod(failedPeriod)}>다시 시도</button>
          : error.code === 'DATE_OUT_OF_RANGE' && today
          ? <button onClick={() => recoverDate(today)}>이번 주말로 이동</button>
          : <button onClick={() => setRetry(value => value + 1)}>다시 시도</button>}
      </section>}
    </>}
  </main>
}

createRoot(document.getElementById('root')!).render(<StrictMode><App /></StrictMode>)
