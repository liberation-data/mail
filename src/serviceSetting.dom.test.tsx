// @vitest-environment happy-dom
import { act, cleanup, renderHook } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { serviceSetting } from './serviceSetting'

/* One value for every copy of a setting (#496), each answer of the service's given when the test says. */

interface Two {
  readonly a: boolean
  readonly b: boolean
}

describe('a setting the service keeps', () => {
  afterEach(() => {
    cleanup()
    vi.useRealTimers()
  })
  const made = () => {
    const asks: { give: (v: Two | null) => void; fail: () => void }[] = []
    const puts: { change: Partial<Two>; give: (v: Two | null | string) => void }[] = []
    const setting = serviceSetting<Two>(
      () => new Promise((give, no) => asks.push({ give, fail: () => no(new Error('away')) })),
      change => new Promise(give => puts.push({ change, give })),
    )
    return { asks, puts, setting }
  }
  const settle = (f: () => void) => act(async () => f())

  it('is one value for every copy, as pressed until answered, then as the service says', async () => {
    const { asks, puts, setting } = made()
    const one = renderHook(() => setting.use())
    const other = renderHook(() => setting.use())
    expect(one.result.current).toBeNull()
    await settle(() => asks.forEach(a => a.give({ a: true, b: true })))
    let said: Promise<string | null> | undefined
    await settle(() => void (said = setting.save({ a: false })))
    expect([one.result.current, other.result.current]).toEqual([{ a: false, b: true }, { a: false, b: true }])
    await settle(() => puts[0]!.give({ a: false, b: false }))
    expect(await said).toBeNull()
    expect([one.result.current, other.result.current]).toEqual([{ a: false, b: false }, { a: false, b: false }])
  })

  it('refused, goes back to what is kept, with what else is still being saved as pressed', async () => {
    const { asks, puts, setting } = made()
    const { result } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    let first: Promise<string | null> | undefined
    await settle(() => {
      first = setting.save({ a: false })
      void setting.save({ b: false })
    })
    await settle(() => puts[0]!.give('No.'))
    expect(await first).toBe('No.')
    expect(result.current).toEqual({ a: true, b: false })
    await settle(() => puts[1]!.give('No.'))
    expect(result.current).toEqual({ a: true, b: true })
  })

  it('kept though its answer was lost, shows as the service has it, asked until it says', async () => {
    vi.useFakeTimers()
    const { asks, puts, setting } = made()
    const { result } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    let said: Promise<string | null> | undefined
    await settle(() => void (said = setting.save({ a: false })))
    await settle(() => puts[0]!.give('Mail couldn’t reach its service.'))
    expect(await said).toBe('Mail couldn’t reach its service.')
    expect(result.current).toEqual({ a: true, b: true })
    expect(asks).toHaveLength(2)
    await settle(() => asks[1]!.fail())
    expect(asks).toHaveLength(2)
    await act(() => vi.advanceTimersByTimeAsync(1000))
    expect(asks).toHaveLength(3)
    await settle(() => asks[2]!.give({ a: false, b: true }))
    expect(result.current).toEqual({ a: false, b: true })
    await act(() => vi.advanceTimersByTimeAsync(60_000))
    expect(asks).toHaveLength(3)
  })

  it('asks no more what it has once another change is made, and shows that one’s answer', async () => {
    vi.useFakeTimers()
    const { asks, puts, setting } = made()
    const { result } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    await settle(() => void setting.save({ a: false }))
    await settle(() => puts[0]!.give('No.'))
    await settle(() => void setting.save({ b: false }))
    // From before that change, or after: not to be known.
    await settle(() => asks[1]!.give({ a: true, b: true }))
    expect(result.current).toEqual({ a: true, b: false })
    await settle(() => puts[1]!.give({ a: false, b: false }))
    expect(result.current).toEqual({ a: false, b: false })
    await act(() => vi.advanceTimersByTimeAsync(60_000))
    expect(asks).toHaveLength(2)
  })

  it('asks no more either when that change is made, and answered, between two tries', async () => {
    vi.useFakeTimers()
    const { asks, puts, setting } = made()
    const { result } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    await settle(() => void setting.save({ a: false }))
    await settle(() => puts[0]!.give('No.'))
    await settle(() => asks[1]!.fail())
    await settle(() => void setting.save({ b: false }))
    await settle(() => puts[1]!.give({ a: false, b: false }))
    await act(() => vi.advanceTimersByTimeAsync(60_000))
    expect(asks).toHaveLength(2)
    expect(result.current).toEqual({ a: false, b: false })
  })

  it('a change made stays, whatever was asked while it was being saved, and whichever is answered first', async () => {
    const { asks, puts, setting } = made()
    const { result } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    // Asked as another copy comes up, and answered from before the change.
    await settle(() => void setting.save({ a: false }))
    renderHook(() => setting.use())
    await settle(() => asks[1]!.give({ a: true, b: true }))
    await settle(() => puts[0]!.give({ a: false, b: true }))
    expect(result.current).toEqual({ a: false, b: true })
    await settle(() => void setting.save({ a: true }))
    renderHook(() => setting.use())
    await settle(() => puts[1]!.give({ a: true, b: true }))
    await settle(() => asks[2]!.give({ a: false, b: true }))
    expect(result.current).toEqual({ a: true, b: true })
  })

  it('sends changes one at a time in the order made, a first one at once; one refused holds up none after it', async () => {
    const { asks, puts, setting } = made()
    const { result } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    void setting.save({ a: false })
    expect(puts.map(p => p.change)).toEqual([{ a: false }])
    await settle(() => {
      void setting.save({ b: false })
      void setting.save({ a: true })
    })
    expect(puts).toHaveLength(1)
    expect(result.current).toEqual({ a: true, b: false })
    await settle(() => puts[0]!.give('No.'))
    expect(puts.map(p => p.change)).toEqual([{ a: false }, { b: false }])
    await settle(() => puts[1]!.give({ a: true, b: false }))
    await settle(() => puts[2]!.give({ a: true, b: false }))
    expect(puts).toHaveLength(3)
    expect(result.current).toEqual({ a: true, b: false })
  })

  it('tells those who watch it with no copy open: at once, and again when it is refused', async () => {
    const { asks, puts, setting } = made()
    const told: Two[] = []
    setting.watch(v => told.push(v))
    const { unmount } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    void setting.save({ a: false })
    expect(told.at(-1)).toEqual({ a: false, b: true })
    unmount()
    await settle(() => puts[0]!.give('No.'))
    expect(told.at(-1)).toEqual({ a: true, b: true })
  })

  it('keeps what was known when it can’t be asked again; none any more, is none', async () => {
    const { asks, setting } = made()
    const { result } = renderHook(() => setting.use())
    await settle(() => asks[0]!.give({ a: true, b: true }))
    renderHook(() => setting.use())
    await settle(() => asks[1]!.fail())
    expect(result.current).toEqual({ a: true, b: true })
    renderHook(() => setting.use())
    await settle(() => asks[2]!.give(null))
    expect(result.current).toBeNull()
  })
})
