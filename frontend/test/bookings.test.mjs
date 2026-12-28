import assert from 'node:assert/strict'
import test from 'node:test'
import { parseBookings, upsertBooking, productKey } from '../src/bookings.ts'

const id = n => n.toString(16).padStart(32, '0')
const input = (overrides = {}) => ({
  product: 'https://nol.yanolja.com/ticket/products/12345',
  title: '가상 공연', kind: '일반예매', date: '2027-01-10', time: '12:00',
  notice: 'https://example.invalid/notice', ...overrides,
})

test('preserves opening rounds with distinct dates and stable calendar IDs', () => {
  const first = upsertBooking([], input(), id(1))
  const second = upsertBooking(first, input({ date: '2027-01-20', time: '18:00' }), id(2))
  assert.deepEqual(second.map(entry => entry.uid), [id(1), id(2)])
  const edit = upsertBooking(second, input({ date: '2027-01-11' }), id(3), first[0])
  assert.equal(edit.length, 2)
  assert.equal(edit.find(entry => entry.uid === id(1)).date, '2027-01-11')
  assert.throws(() => upsertBooking([], input(), id(3), first[0]), /삭제된 일정/)
})

test('identical round is updated and presale is independent', () => {
  const first = upsertBooking([], input(), id(1))
  const same = upsertBooking(first, input({ title: '수정 제목' }), id(2))
  assert.equal(same.length, 1)
  assert.equal(same[0].uid, id(1))
  assert.equal(same[0].title, '수정 제목')
  const presale = upsertBooking(same, input({ kind: '선예매' }), id(3))
  assert.equal(presale.length, 2)
})

test('malformed storage never prevents recovering valid bookings', () => {
  const entry = upsertBooking([], input(), id(1))[0]
  for (const malformed of ['{', '{}', 'null', '1']) assert.deepEqual(parseBookings(malformed), [])
  assert.deepEqual(parseBookings(JSON.stringify([{}, entry, { ...entry, date: '2027-02-30' }, entry])), [entry])
  assert.throws(() => upsertBooking([], input({ notice: 'javascript:alert(1)' }), id(1)))
  assert.equal(productKey('https://ticket.interpark.com/Ticket/Goods/GoodsInfo.asp?GoodsCode=12345'), entry.key)
})

test('rejects stale edits, deletion and occupied slots without overwriting originals', () => {
  const first = upsertBooking([], input(), id(1))
  const second = upsertBooking(first, input({time: '18:00'}), id(2))
  assert.throws(() => upsertBooking(second, input({time: '18:00'}), id(3), first[0]), /이미 있습니다/)
  const changed = upsertBooking(first, input({time: '19:00'}), id(3), first[0])
  assert.throws(() => upsertBooking(changed, input({title: '오래된 수정'}), id(4), first[0]), /다른 탭에서 수정/)
  assert.throws(() => upsertBooking([], input(), id(4), first[0]), /삭제된 일정/)
  assert.equal(changed[0].time, '19:00')
  assert.equal(changed[0].uid, id(1))
})
