import { describe, expect, it } from 'vitest'
import { isGlide } from './swipe'

describe('isGlide', () => {
  it('sees a steady decay as momentum', () => {
    const glide = [30, 28, 26.5, 25, 23.6, 22.3]
    expect(isGlide(glide)).toBe(true)
  })
  it('leaves wobbling fingers alone', () => {
    expect(isGlide([8, 12, 9, 14, 11, 10])).toBe(false)
  })
  it('needs enough steps', () => {
    expect(isGlide([20, 18, 16])).toBe(false)
  })
  it('a speeding-up swipe is fingers', () => {
    expect(isGlide([5, 7, 10, 14, 19])).toBe(false)
  })
  it('a sudden stop is not a glide', () => {
    expect(isGlide([20, 19, 18, 17, 2])).toBe(false)
  })
  it('reads either direction', () => {
    expect(isGlide([-30, -28, -26.5, -25, -23.6])).toBe(true)
  })
})

import { lockAxis, newGesture, spend } from './swipe'

describe('lockAxis', () => {
  const row = {}
  it('a vertical scroll that starts with a sideways blip stays a scroll (the Magic Mouse hair trigger)', () => {
    const g = newGesture()
    expect(lockAxis(g, 48, 0, 0, row)).toBeNull()
    expect(lockAxis(g, 0, -290, 0, row)).toBe('y')
    expect(lockAxis(g, 144, -721, 30, row)).toBe('y')
  })
  it('two clearly sideways steps are a swipe, and the first step counts', () => {
    const g = newGesture()
    expect(lockAxis(g, 40, 0, 0, row)).toBeNull()
    expect(lockAxis(g, 40, 0, 11, row)).toBe('x')
    expect(g.dx).toBe(80)
  })
  it('in whole notches, a swipe only from three notches on, all of them counting: two are a stray flick (#488)', () => {
    const g = newGesture()
    expect(lockAxis(g, 48, 0, 0, row)).toBeNull()
    expect(lockAxis(g, 48, 0, 11, row)).toBeNull()
    expect(lockAxis(g, 48, 0, 22, row)).toBe('x')
    expect(g.dx).toBe(144)
    // Three notches' travel in two steps (one of two notches, give or take NOTCH_SLACK) is a swipe at the second.
    const h = newGesture()
    expect(lockAxis(h, 48, 0, 1000, row)).toBeNull()
    expect(lockAxis(h, 94, 0, 1011, row)).toBe('x')
    // Two stray notches, then nothing: a pause, and the next gesture starts afresh.
    const s = newGesture()
    lockAxis(s, 48, 0, 0, row)
    lockAxis(s, 48, 0, 11, row)
    expect(lockAxis(s, 48, 0, 500, row)).toBeNull()
    // A step that isn't a notch never waits: the gesture isn't in notches.
    const t = newGesture()
    expect(lockAxis(t, 48, 0, 0, row)).toBeNull()
    expect(lockAxis(t, 30, 0, 11, row)).toBe('x')
    // A scroll that starts with two sideways notches (42 px each after wheelStep) scrolls at its first notch down, the
    // stray ones moving nothing.
    const v = newGesture()
    expect(lockAxis(v, 42, 0, 0, row, 48)).toBeNull()
    expect(lockAxis(v, 42, 0, 11, row, 48)).toBeNull()
    expect(lockAxis(v, 0, 48, 22, row, 0)).toBe('y')
  })
  it('after a commit, only a new gesture the same way within the glide’s time is past the three notches: turned back, or long after, two are stray still (#488)', () => {
    const committed = () => {
      const g = newGesture()
      lockAxis(g, -48, 0, 0, row)
      lockAxis(g, -96, 0, 11, row)
      spend(g, -1)
      return g
    }
    // Turned back at once: a new gesture, but two notches the other way are as stray as any; three decide.
    const back = committed()
    expect(lockAxis(back, 48, 0, 100, row)).toBeNull()
    expect(lockAxis(back, 48, 0, 111, row)).toBeNull()
    expect(lockAxis(back, 48, 0, 122, row)).toBe('x')
    expect(back.dx).toBe(144)
    const later = committed()
    expect(lockAxis(later, 48, 0, 10_000, row)).toBeNull()
    expect(lockAxis(later, 48, 0, 10_011, row)).toBeNull()
    expect(lockAxis(later, 48, 0, 10_022, row)).toBe('x')
  })
  it('a gesture that sent its row away moves no other row, through any pause, until a new swipe speeds up', () => {
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -40, 0, 0, row)
    expect(lockAxis(g, -40, 0, 16, row)).toBe('x')
    spend(g, -1)
    // The glide goes on, slowing, past any pause (a step after one carries all that was missed): still the old row.
    let t = 16
    for (const [gap, d] of [[16, -36], [16, -34], [600, -900], [16, -12], [32, -22], [16, -10]] as const) expect(lockAxis(g, d, 0, (t += gap), next)).toBe('x')
    expect(g.row).toBe(row)
    // Fingers again: slow at first, then faster. The swipe starts once it is clearly faster, two steps in a row, and
    // counts its steps from the slowest on. The pause before them could be a stall the glide comes back from, so they
    // must be clearly faster than the glide would have slowed to by then (0.67 px/ms, 0.998 a ms over 120 ms and
    // more, 1.25 times that): -14 (0.69 px/ms over two steps) and -20 (1.06) are.
    lockAxis(g, -2, 0, (t += 120), next)
    lockAxis(g, -8, 0, (t += 16), next)
    lockAxis(g, -14, 0, (t += 16), next)
    expect(g.row).toBe(row)
    expect(lockAxis(g, -20, 0, (t += 16), next)).toBe('x')
    expect(g.row).toBe(next)
    expect(g.spent).toBeNull()
    expect(g.dx).toBe(-42)
  })
  it('a spent glide that stalls and comes back with a frame’s travel is still the old gesture (#220)', () => {
    // As recorded on a Magic Mouse: 132 px a frame, 101 ms with nothing, then 104 px and on, slowing.
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -150, 0, 0, row)
    lockAxis(g, -140, 0, 17, row)
    spend(g, -1)
    let t = 17
    for (const [gap, d] of [[17, -129], [9, -67], [18, -132], [101, -104], [34, -192], [16, -87], [17, -88], [24, -122], [16, -76], [8, -37], [16, -74]] as const) expect(lockAxis(g, d, 0, (t += gap), next)).toBe('x')
    expect(g.row).toBe(row)
    expect(g.spent).not.toBeNull()
  })
  it('...and so is one whose stall comes just after a frame the page missed (#220)', () => {
    // The same, but the frame before the 101 ms stall came late, with two frames' travel: 101 ms is not 4 times 33.
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -150, 0, 0, row)
    lockAxis(g, -140, 0, 17, row)
    spend(g, -1)
    let t = 17
    for (const [gap, d] of [[17, -129], [9, -67], [33, -250], [101, -104], [34, -192], [16, -87], [17, -88], [24, -122], [16, -76], [8, -37], [16, -74]] as const) expect(lockAxis(g, d, 0, (t += gap), next)).toBe('x')
    expect(g.row).toBe(row)
    expect(g.spent).not.toBeNull()
  })
  it('...and so is one back from a short stall with the same travel as its last frame: a smooth glide, not notches (#220)', () => {
    // Whole px, as a Magic Mouse's glide sends them: 40 px an 8 ms frame, 52 ms with nothing, then 40 px again (only a
    // frame's worth, the rest lost), and on, slowing. The same size twice is not a swipe in whole notches.
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -44, 0, 0, row)
    lockAxis(g, -43, 0, 8, row)
    spend(g, -1)
    let t = 8
    for (const [gap, d] of [[8, -42], [8, -41], [8, -40], [52, -40], [8, -39], [8, -38], [8, -38], [8, -37], [8, -36], [8, -36]] as const) expect(lockAxis(g, d, 0, (t += gap), next)).toBe('x')
    expect(g.row).toBe(row)
    expect(g.spent).not.toBeNull()
  })
  it('...and so is one whose short stall comes after two frames the page missed in a row (#220)', () => {
    // 16 ms frames, then two of 32 ms (each with two frames' travel), then 40 ms with only a frame's worth: over the
    // shorter of the two steps before it, 40 ms is no stall, but it is over the frames the glide had before them.
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -16, 0, 0, row)
    lockAxis(g, -16, 0, 16, row)
    spend(g, -1)
    let t = 16
    for (const [gap, d] of [[16, -15], [16, -15], [32, -29], [32, -27], [40, -13], [16, -12], [16, -11], [16, -11], [16, -11], [16, -10], [16, -10]] as const) expect(lockAxis(g, d, 0, (t += gap), next)).toBe('x')
    expect(g.row).toBe(row)
    expect(g.spent).not.toBeNull()
  })
  it('...and so is one that slows less than GLIDE_DECAY, long after its stall (#220)', () => {
    // 5 px/ms in 8 ms frames, slowing by 0.9984 a ms (recorded glides slow by 0.9979 to 0.9986), 52 ms with nothing
    // just after the commit, then on with a frame’s travel. About 560 ms on it is 1.25 times faster than a
    // 0.998 glide would be: that only counts as a rise just after the stall (PAUSE_MS).
    const row = {}
    const next = {}
    const g = newGesture()
    let t = 0
    let v = 5
    let rem = 0
    const step = (dt: number, r: object) => {
      v *= 0.9984 ** dt
      const d = Math.round(v * 8 + rem)
      rem += v * 8 - d
      return lockAxis(g, -d, 0, (t += dt), r)
    }
    for (let i = 0; i < 6; i++) step(8, row)
    spend(g, -1)
    expect(step(52, next)).toBe('x')
    while (v * 8 > 2.5) expect(step(8, next)).toBe('x')
    expect(g.row).toBe(row)
    expect(g.spent).not.toBeNull()
  })
  it('a gentle swipe slower than the glide, a step of it a frame late, is a swipe (#220)', () => {
    // 24 px an 8 ms frame, slowing by 0.998 a ms, to 12; 48 ms with nothing, then fingers: 17 px 24 ms on (8 ms late,
    // all its travel: no stall), then speeding up from 0.7 px/ms to 1.2, slower than the glide was.
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -24, 0, 0, row)
    lockAxis(g, -24, 0, 8, row)
    spend(g, -1)
    let t = 8
    for (let i = 1; i <= 48; i++) expect(lockAxis(g, -Math.round(24 * 0.998 ** (8 * i)), 0, (t += 8), next)).toBe('x')
    for (const [gap, d] of [[48, -3], [24, -17], [8, -7], [8, -6], [8, -7], [8, -7], [8, -8], [8, -8], [8, -8], [8, -9], [8, -9], [8, -9], [8, -10]] as const) lockAxis(g, d, 0, (t += gap), next)
    expect(g.row).toBe(next)
  })
  it('a spent glide whose steps come two at once, or out of order, is still the old gesture', () => {
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -20, 0, 0, row)
    lockAxis(g, -20, 0, 16, row)
    spend(g, -1)
    // A frame's travel in two events at one time, one a little back, then the glide goes on as before.
    for (const [t, d] of [[24, -10], [24, -10], [40, -20], [39, -1], [56, -19], [72, -19], [88, -18]] as const) expect(lockAxis(g, d, 0, t, next)).toBe('x')
    expect(g.row).toBe(row)
    expect(g.spent).not.toBeNull()
  })
  it('a spent gesture is over 2.5 s after it committed: the next step across starts a swipe', () => {
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -40, 0, 0, row)
    lockAxis(g, -40, 0, 16, row)
    spend(g, -1)
    lockAxis(g, -20, 0, 2000, next)
    expect(g.row).toBe(row)
    lockAxis(g, -10, 0, 2600, next)
    expect(g.spent).toBeNull()
    expect(g.row).toBe(next)
  })
  it('a spent gesture that turns the other way is a new one at once', () => {
    const row = {}
    const g = newGesture()
    lockAxis(g, -40, 0, 0, row)
    lockAxis(g, -40, 0, 16, row)
    spend(g, -1)
    lockAxis(g, 20, 0, 32, row)
    expect(g.spent).toBeNull()
  })
  it('a spent gesture scrolls at once, and stays spent: its glide may go down too', () => {
    const row = {}
    const next = {}
    const g = newGesture()
    lockAxis(g, -40, 0, 0, row)
    lockAxis(g, -40, 0, 16, row)
    spend(g, -1)
    expect(lockAxis(g, -30, 10, 32, row)).toBe('x')
    // A notch down and none across (mousetouch glides each axis on its own), then the glide goes on across.
    expect(lockAxis(g, 0, 50, 48, next)).toBe('y')
    expect(g.spent).not.toBeNull()
    for (const [t, d] of [[64, -26], [200, -50], [216, -20], [232, -18]] as const) expect(lockAxis(g, d, 0, t, next)).toBe('x')
    expect(g.row).toBe(row)
  })

  it('a pause starts a new gesture', () => {
    const g = newGesture()
    lockAxis(g, 0, -100, 0, row)
    expect(lockAxis(g, 30, 0, 500, row)).toBeNull()
    expect(lockAxis(g, 30, 0, 510, row)).toBe('x')
  })
  it('small trackpad steps decide once they add up', () => {
    const g = newGesture()
    expect(lockAxis(g, 4, 0, 0, row)).toBeNull()
    expect(lockAxis(g, 5, 1, 8, row)).toBeNull()
    expect(lockAxis(g, 8, 0, 16, row)).toBe('x')
  })
})

describe('lockAxis, a mouse in whole notches (#220)', () => {
  // Through mousetouch, fingers send whole notches (48 px and multiples) and the glide after them smooth steps.
  const swipe = () => {
    const row = {}
    const g = newGesture()
    let t = 0
    for (const [gap, d] of [[0, 48], [23, 96], [21, 192], [12, 96], [11, 144], [22, 240], [12, 240]] as const) lockAxis(g, d, 0, (t += gap), row)
    // ...and its glide, the commit coming during it: five steps that aren't notches, each a steady fraction of the last,
    // show the mouse's glide is smooth.
    for (const d of [75, 132, 128, 126, 121, 117]) lockAxis(g, d, 0, (t += 16), row)
    expect(g).toMatchObject({ notched: true, smooth: true })
    spend(g, 1)
    return { g, t }
  }
  it('a glide back after a stall at what reads as a rise moves no other row (capture-24’s 14th commit)', () => {
    const played = swipe()
    const { g } = played
    let { t } = played
    const next = {}
    // As recorded: slowing, then 107 ms with nothing, then 16, 48 and 31 px: over the stall, a rise.
    for (const [gap, d] of [[17, 58], [17, 52], [17, 52], [16, 46], [16, 44], [16, 44], [16, 42], [24, 60], [107, 16], [24, 48], [16, 31], [16, 30], [17, 29], [16, 27]] as const) expect(lockAxis(g, d, 0, (t += gap), next)).toBe('x')
    expect(g.spent).not.toBeNull()
    expect(g.row).not.toBe(next)
  })
  it('...nor does one that passes through 48, 48 as it slows, after a stall', () => {
    const played = swipe()
    const { g } = played
    let { t } = played
    const next = {}
    for (const [gap, d] of [[16, 87], [16, 82], [135, 192], [16, 60], [16, 56], [16, 54], [16, 52], [16, 50], [16, 48], [16, 48], [16, 44]] as const) lockAxis(g, d, 0, (t += gap), next)
    expect(g.spent).not.toBeNull()
  })
  it('fingers again, in notches after a pause, start a new swipe at once', () => {
    const played = swipe()
    const { g } = played
    let { t } = played
    const next = {}
    for (const [gap, d] of [[16, 58], [16, 52], [16, 46], [16, 40]] as const) lockAxis(g, d, 0, (t += gap), next)
    lockAxis(g, 48, 0, (t += 700), next)
    expect(g.spent).not.toBeNull()
    lockAxis(g, 96, 0, (t += 23), next)
    expect(g.spent).toBeNull()
    expect(g.row).toBe(next)
    expect(g.notched).toBe(true)
    // The same way within the glide's time: past MOVE_NOTCHES, so 126 px decide (#488).
    expect(lockAxis(g, 30, 0, (t += 11), next)).toBe('x')
  })
  // Committed, then px at a time: [ms since the step before, px].
  const after = (steps: readonly (readonly [number, number])[], played = swipe()) => {
    const { g } = played
    let { t } = played
    const next = {}
    for (const [gap, d] of steps) lockAxis(g, d, 0, (t += gap), next)
    return { g, next }
  }
  const GLIDE = [[16, 58], [16, 52], [16, 46], [16, 40]] as const
  it('a notch after a pause that follows a notch (fingers, no glide) takes the next step with it, whatever its shape', () => {
    const { g, next } = after([[22, 240], [12, 192], [700, 96], [16, 60]])
    expect(g.spent).toBeNull()
    expect(g.row).toBe(next)
  })
  it('...but after a glide, one notch and a smooth step don’t', () => {
    expect(after([...GLIDE, [700, 48], [16, 40]]).g.spent).not.toBeNull()
  })
  it('a smooth step after a pause, then a notch, isn’t fingers again', () => {
    expect(after([...GLIDE, [700, 30], [16, 48]]).g.spent).not.toBeNull()
  })
  it('two smooth steps after the notch drop it: a later notch doesn’t count with it', () => {
    expect(after([...GLIDE, [700, 48], [16, 40], [16, 36], [16, 48]]).g.spent).not.toBeNull()
  })
  it('the second notch counts though another pause comes before it', () => {
    const { g, next } = after([...GLIDE, [700, 48], [300, 48]])
    expect(g.spent).toBeNull()
    expect(g.row).toBe(next)
  })
  it('fingers again count their travel from the notch after the pause, not from the glide’s slowest', () => {
    // The glide ends a little faster than its slowest, so the steps since that are still being counted at the pause.
    const { g } = after([...GLIDE, [16, 30], [16, 20], [16, 12], [16, 7], [16, 4], [16, 3], [16, 2], [16, 2], [16, 3], [300, 96], [22, 48]])
    expect(g.spent).toBeNull()
    expect(g.dx).toBe(144)
  })
  it('a glide frame that comes in two pieces at once is still read as a smooth glide', () => {
    const g = newGesture()
    let t = 0
    for (const [gap, d] of [[0, 48], [23, 96], [21, 192], [16, 132], [16, 128], [16, 126], [0, 6], [16, 121], [16, 117]] as const) lockAxis(g, d, 0, (t += gap), {})
    expect(g.smooth).toBe(true)
  })
  // Notched, and no smooth glide seen: a mouse whose glide comes in notches too.
  const notches = () => {
    const g = newGesture()
    let t = 0
    for (const [gap, d] of [[0, 48], [23, 96], [21, 192], [12, 240], [11, 240]] as const) lockAxis(g, d, 0, (t += gap), {})
    spend(g, 1)
    for (const d of [240, 192, 144, 96]) lockAxis(g, d, 0, (t += 16), {})
    return { g, t }
  }
  it('with no smooth glide seen, two notches after a pause go by speed, and are forgotten once a glide shows', () => {
    const slow = [[300, 48], [22, 48]] as const
    expect(after(slow, notches()).g).toMatchObject({ notched: true, smooth: false, spent: expect.anything() })
    // Smooth steps slowing: the fifth shows the mouse's glide is smooth, and the two notches before are long gone.
    const { g } = after([...slow, [16, 40], [16, 36], [16, 32], [16, 29], [16, 26]], notches())
    expect(g).toMatchObject({ smooth: true, spent: expect.anything() })
  })
  it('with no smooth glide seen, smooth steps that speed up still start a new swipe', () => {
    // From 400 ms after the commit on (FLOOR_MS), the stroke begun 150 ms after it or more (REACT_MS, #497).
    const { g, next } = after([...Array.from({ length: 25 }, () => [16, 40] as const), [16, 20], [16, 40], [16, 80], [16, 130]], notches())
    expect(g.row).toBe(next)
  })
  it('...but a stroke begun less than 150 ms after the commit is the push that made it, however late it rises (#497)', () => {
    // Begun 16 ms after the commit, held, and rising only 450 ms after it: past FLOOR_MS, still the same push.
    const held = Array.from({ length: 25 }, () => [16, 22] as const)
    const rise = [[16, 40], [16, 80], [16, 130], [16, 130]] as const
    expect(after([[16, 20], ...held, ...rise], notches()).g.spent).not.toBeNull()
    // Begun 160 ms after the commit (its slowest there), it is a stroke of its own. A commit at the wheel's end comes
    // 120 ms after its last step: the 150 ms count from then.
    const steps = [...Array.from({ length: 9 }, () => [16, 40] as const), [16, 20], ...held, ...rise] as const
    const atLast = notches()
    spend(atLast.g, 1)
    expect(after(steps, atLast).g.spent).toBeNull()
    const late = notches()
    spend(late.g, 1, late.t + 120)
    expect(after(steps, late).g.spent).not.toBeNull()
  })
  it('nothing starts again within 400 ms of the commit, whatever restarted the stroke (FLOOR_MS, #506)', () => {
    // A stroke begun 160 ms after the commit (past REACT_MS) that rises at once: not before 400 ms.
    const steps = [...Array.from({ length: 9 }, () => [16, 40] as const), [16, 20], [16, 40], [16, 80], [16, 130], [16, 130]] as const
    expect(after(steps, notches()).g.spent).not.toBeNull()
  })
  it('fingers again after a real pause still start a new swipe: they send little over it, a stall’s batch much (BATCH, #506)', () => {
    // Against capture 55's 1192 px after 268 ms (swipeStress.dom.test.tsx), the hand moving all through the stall.
    expect(after([[15, 96], [11, 96], [62, 96], [8, 48], [450, 96], [11, 96], [11, 144]]).g.spent).toBeNull()
  })
  it('over a stall in whole notches, a step must also be 1.5 times the stall’s own speed', () => {
    // 4 px/ms, then 70 ms and 240 px (3.4 px/ms): 4.7 px/ms is past the slowed glide, but not 1.5 times the stall's own.
    const g = newGesture()
    const next = {}
    let t = 0
    for (let i = 0; i < 4; i++) lockAxis(g, 48, 0, (t += 12), {})
    spend(g, 1)
    for (const [gap, d] of [[12, 48], [12, 48], [70, 240], [12, 144], [12, 144]] as const) lockAxis(g, d, 0, (t += gap), next)
    expect(g.spent).not.toBeNull()
  })

  // A wheel that counts in whole lines or clicks can send whole notches too (3 lines of 16 px, 2 clicks of 120), mixed
  // with steps that aren't (16, 32, 120): those are no smooth glide, and its second swipe goes by speed, as before.
  for (const [device, sizes] of [
    ['a tilt wheel in 16 px lines', [48, 16, 48, 32, 48, 16]],
    ['a wheel in 120 px clicks', [120, 240, 120, 240, 240, 120]],
    ['a mouse whose glide comes in whole notches too', [48, 96, 48, 144, 48, 96]],
  ] as const)
    it(`${device}, mixed with whole notches, isn’t a mouse with a smooth glide: its second swipe starts as before`, () => {
      const row = {}
      const next = {}
      const g = newGesture()
      let t = 0
      for (let i = 0; i < 12; i++) lockAxis(g, wheelStep(sizes[i % 6]!, 1), 0, (t += 30), row, sizes[i % 6]!)
      spend(g, 1)
      for (let i = 0; i < 6; i++) lockAxis(g, wheelStep(sizes[i % 6]!, 1), 0, (t += 30), row, sizes[i % 6]!)
      // Let go, and again after a pause.
      t += 600
      for (let i = 0; i < 12; i++) lockAxis(g, wheelStep(sizes[(i + 1) % 6]!, 1), 0, (t += i ? 30 : 0), next, sizes[(i + 1) % 6]!)
      expect(g.smooth).toBe(false)
      expect(g.spent).toBeNull()
      expect(g.row).toBe(next)
    })
  it('after a Magic Mouse, a plain mouse’s Shift+wheel (120 or 53 px clicks) isn’t notched: the smooth glide the session saw doesn’t touch it', () => {
    // `smooth` is kept for the session (the mouse's glide): it is read only while a gesture is notched, and a wheel in
    // clicks never is. (Resetting it with each gesture left the next glide without it: 90 carry-overs in the stress run.)
    for (const click of [120, 53]) {
      const played = swipe()
      const { g } = played
      let { t } = played
      const row = {}
      const next = {}
      t += 3000
      for (let i = 0; i < 12; i++) lockAxis(g, wheelStep(click, 1), 0, (t += 40), row, click)
      expect(g).toMatchObject({ notched: false, smooth: true, row })
      spend(g, 1)
      for (let i = 0; i < 6; i++) lockAxis(g, wheelStep(click, 1), 0, (t += 40), row, click)
      t += 600
      for (let i = 0; i < 12; i++) lockAxis(g, wheelStep(click, 1), 0, (t += i ? 40 : 0), next, click)
      expect(g.spent, `${click}`).toBeNull()
      expect(g.row).toBe(next)
    }
  })
  it('a Magic Mouse on macOS, in small px steps from rest and its glide after, is never read as notched (500 swipes)', () => {
    const row = {}
    let seed = 1
    const next = () => (seed = (seed * 1664525 + 1013904223) % 2 ** 32) / 2 ** 32
    for (let i = 0; i < 500; i++) {
      const g = newGesture()
      let t = 0
      for (let swipe = 0; swipe < 2; swipe++) {
        // From rest up to 1-9 px/ms over 8 frames, then its glide, slowing by 0.95 a frame; the next after a pause.
        let v = 0.05 + next() * 0.5
        const peak = 1 + next() * 8
        t += swipe ? 150 + next() * 1500 : 0
        for (let f = 0; f < 60; f++) {
          v = f < 8 ? v + (peak - v) * 0.4 : v * 0.95
          const d = Math.round(v * 16)
          if (d) lockAxis(g, wheelStep(d, 1), 0, (t += 16), row, d)
          expect(g.notched).not.toBe(true)
        }
      }
    }
  })
  it('big steps that are by chance whole notches, two of the first three (a trackpad’s flick, a fast macOS swipe), aren’t notched', () => {
    const row = {}
    for (const steps of [[192, 150.2, 240], [97, 142, 164]]) {
      const g = newGesture()
      let t = 0
      for (const d of steps) lockAxis(g, wheelStep(d, 1), 0, (t += 16), row, d)
      expect(g.notched).toBe(false)
    }
  })
  it('steps that aren’t notches (macOS, a trackpad) aren’t read as notched: they go by speed alone, as before', () => {
    const g = newGesture()
    const row = {}
    lockAxis(g, -40, 0, 0, row)
    lockAxis(g, -40, 0, 16, row)
    expect(g.notched).toBe(false)
  })
})

import { isNotch } from './swipe'

describe('isNotch', () => {
  it('a single notch is exactly 48 px; more are whole notches give or take 2, as fingers at speed send them', () => {
    // As recorded: 145, 385 and 433 (3, 8 and 9 notches and a px).
    for (const d of [48, -48, 96, 145, -385, 433, 142, 146]) expect(isNotch(d), `${d}`).toBe(true)
    // A smooth glide's 47, 49 or 50 px a frame isn't a notch, nor is what is between notches.
    for (const d of [0, 47, 49, 50, 72, 120, 141, 147]) expect(isNotch(d), `${d}`).toBe(false)
  })
})

import { latchTravel, wheelStep } from './swipe'

describe('wheelStep', () => {
  // Steps from the MAIL_DEBUG_SWIPE log, on a 364 px list.
  const travel = (steps: number[]) => Math.abs(steps.reduce((a, d) => a + wheelStep(d, 1), 0))
  it('a laptop trackpad flick of a few huge steps only opens the button', () => {
    expect(travel([232.9, 44.3, 108.1, 89])).toBeLessThan(latchTravel(364))
    expect(travel([138.2, 94.8, 32.5, 9.6])).toBeLessThan(latchTravel(364))
  })
  it('a short quick push opens the button: 9 steps in 120 ms on the laptop deleted before', () => {
    expect(travel([108, 130, 86, 71, 71, 37, 51, 37, 76])).toBeLessThan(latchTravel(364))
  })
  it('a long, sustained push still commits, from a trackpad or a Magic Mouse; the push that used to be enough is not', () => {
    expect(travel(Array(20).fill(36))).toBeGreaterThan(latchTravel(364))
    expect(travel(Array(18).fill(48))).toBeGreaterThan(latchTravel(364))
    expect(travel(Array(14).fill(36))).toBeLessThan(latchTravel(364))
  })
  // From the log on a 347 px list, 2026-12-18: full swipes meant on the laptop trackpad, each a flick of a few huge steps.
  it('a trackpad flick of a few huge steps, meant as a full swipe, commits', () => {
    const flicks = [
      [78.9, 359.3, 515.2, 278.3, 560.7, 148.9],
      [321.8, 454, 797.4, 578.3, 805.4, 728.3, 627.7, 503.3, 102.7, 313.4, 19.6],
      [554.6, 1099.4, 986.9, 1312.6, 1093.5, 173.5, 393.4],
    ]
    for (const f of flicks) expect(travel(f)).toBeGreaterThan(latchTravel(347))
  })
  it('a Magic Mouse swipe meant to open the button only opens it', () => {
    expect(travel([48, 240])).toBeLessThan(latchTravel(347))
  })
  it('leaves ordinary steps alone, and counts lines', () => {
    expect(wheelStep(-23.6, 1)).toBe(-23.6)
    expect(wheelStep(2, 16)).toBe(32)
    expect(wheelStep(-500, 1)).toBe(-(40 + 460 * 0.25))
  })
})

import { clickCommits } from './swipe'
describe('clickCommits', () => {
  it('Trash commits from a click once its button is all there, however it got there', () => {
    expect(clickCommits(true, 'open', -1, 1000, -1)).toBe(true) // shown whole by its spring (or let go past it), or at once under reduced motion
    expect(clickCommits(true, 'open', -1, Infinity, -1)).toBe(false) // still sliding open to the button
    expect(clickCommits(true, 'open', 1, 1000, -1)).toBe(false) // the side remembered is Flag's
  })
  it('a closing row (pressed elsewhere) commits nothing; Flag commits from any open button', () => {
    expect(clickCommits(true, 'rest', -1, 1000, -1)).toBe(false)
    expect(clickCommits(false, 'open', 1, Infinity, 1)).toBe(true)
    expect(clickCommits(false, 'moving', 1, 1000, 1)).toBe(false)
  })
})

import { resist, unresist } from './swipe'
describe('resist / unresist', () => {
  it('are exact inverses across the button, the detent and the long push, both sides', () => {
    for (let raw = -1500; raw <= 1500; raw += 0.5) expect(unresist(resist(raw))).toBeCloseTo(raw, 6)
    for (let shown = -400; shown <= 400; shown += 0.25) expect(resist(unresist(shown))).toBeCloseTo(shown, 6)
  })
  it('is continuous and rising, and the latched snap only changes the row past the detent', () => {
    let last = 0
    for (let raw = 0; raw <= 1500; raw += 1) {
      const x = resist(raw)
      expect(x).toBeGreaterThanOrEqual(last)
      expect(x - last).toBeLessThanOrEqual(1)
      last = x
    }
    expect(resist(84 + 100, 1)).toBe(resist(84 + 100, 0)) // still inside the detent (160 px of travel)
    expect(resist(84 + 300, 0.5)).toBeGreaterThan(resist(84 + 300, 0))
    expect(resist(84 + 300, 0.5)).toBeLessThan(resist(84 + 300, 1))
    expect(resist(84 + 300, 1) - resist(84 + 300, 0)).toBeCloseTo((0.42 - 0.35) * (300 - 160), 6)
  })
})

import { chaseLimit } from './swipe'

describe('how fast a wheel swipe may move the row', () => {
  it('is slow up to the open button and through its detent, so a flick stops there', () => {
    expect(chaseLimit(0)).toBe(chaseLimit(84))
    expect(chaseLimit(-200)).toBe(chaseLimit(0))
  })
  it('is faster past the detent, on the way to Trash', () => {
    const past = 600
    expect(resist(past)).toBeGreaterThan(84 + 24)
    expect(chaseLimit(past)).toBeGreaterThan(chaseLimit(0))
    expect(chaseLimit(-past)).toBe(chaseLimit(past))
  })
})
