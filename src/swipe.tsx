import { useEffect, useRef, useState } from 'react'
import type { PointerEvent as ReactPointerEvent, ReactNode } from 'react'

/*
 * A list row that swipes as Apple Mail's do, in two steps: a short swipe opens a button, and a long one
 * commits. It should feel heavy rather than twitchy:
 *
 * - The row follows the fingers 1:1 until the button is open, then resists: a short detent just past the button
 *   (DETENT at DETENT_RESIST), so the button is felt on the way through, then RESIST of the fingers' travel, so the
 *   long swipe is a deliberate push, not a twitch.
 * - Latching (letting go now commits) needs LATCH of the row's width and lets go again only below UNLATCH, so
 *   a hand resting near the line doesn't flicker between the two. The button snaps across when it latches.
 * - Letting go hands the row to a spring that starts at the speed it was moving. A short swipe springs back to
 *   the open button and gives a little against it, as a weight on a spring would (a
 *   departure from HIG §2 Motion's "never bounces", which is about motion for attention, not a thing in the hand).
 * - Crossing the latch while still swiping snaps: the resistance lets go and the row springs ahead towards the
 *   fingers, so the commit is felt before it happens; dropping back below UNLATCH springs it back. A commit
 *   slides off at the speed it has, then the gap folds shut.
 * - How fast the swipe was never decides whether it commits: a flick that stops short only opens the button.
 *
 * The limit on Linux (2026-12): a page's wheel events carry no phase, so Mail can't tell fingers on the surface from
 * the glide after they lift. macOS marks each event (finger or momentum) and Apple Mail moves a row with fingers only.
 * libinput knows when fingers lift (its scroll-stop event), but Chromium doesn't pass that on to pages. A Magic
 * Mouse's glide on Linux comes from its driver (mousetouch), in uneven steps sized by the time between them, so
 * guessing momentum from step sizes or pauses failed: steady-decay detection misses it, and a pause rule (tried
 * 2026-12-18) made swipes erratic. So the glide counts, and a mouse swipe is a little easy to take all the way.
 * Check from time to time whether either has improved, and if so let only fingers move a row:
 *   - Chromium exposing a wheel event's phase (began / changed / ended / momentum) to pages, as Safari once did
 *     with webkitDirectionInvertedFromDevice and Apple's own momentum phases do natively;
 *   - mousetouch marking where the fingers lift, or leaving momentum to the app (as the trackpad does).
 * Run with MAIL_DEBUG_SWIPE=1 to log each step (and each step that is skipped, and why) to tune by.
 *
 * Position is written straight to the DOM each frame; React re-renders only when the side, latch or phase
 * changes. A trackpad's two-finger sideways scroll swipes, and so do touch and pen; a mouse drag does not,
 * so selecting text and dragging still work.
 */

export interface RowAction {
  readonly label: string
  readonly icon: ReactNode
  readonly tone: 'bad' | 'flag' | 'neutral'
  /** Whether the row leaves the list once done (Trash) or stays (Flag). */
  readonly removes: boolean
  readonly run: () => void
}

const OPEN = 84 // px: one button's width, where a short swipe rests
const RESIST = 0.35 // past OPEN, the row moves this much per px of finger travel: a long push, as in Apple Mail
/**
 * Just past the open button, a detent: for DETENT px the row moves only DETENT_RESIST per px of travel, so the
 * button is felt on the way through, and a full swipe is a bigger push (one long swipe should
 * still go all the way, but it should take more of a swipe to get there).
 */
const DETENT = 24 // px of the row
const DETENT_RESIST = 0.15
const LATCH = 0.7 // of the width: past it, letting go commits
const UNLATCH = 0.5 // ...and it lets go again only below this
const WHEEL_END_MS = 120 // a trackpad swipe ends when its wheel events stop this long
const SPENT_QUIET_MS = 350 // after a swipe sends its row away, the rest of that gesture (fingers or glide) moves no row until it has been quiet this long
const GLIDE_STEPS = 4 // this many steps in a row, each a steady fraction of the last, are a glide, not fingers
const LINE_PX = 16 // a wheel that counts in lines (a tilt wheel): px per line
const MAX_STEP = 40 // px: one wheel step counts in full up to this...
const BEYOND = 0.25 // ...and this much of the rest: a flick's few huge steps still tell a full swipe (300-1300 px each) from a quick push (70-130 px each)
const MAX_SPEED = 1500 // px/s of finger travel: up to the open button, a wheel swipe's row chases the fingers no faster, so a big flick stops at the button
const FULL_SPEED = 3500 // px/s past the button's detent: a swipe on to Trash is meant, and the resistance and the latch still guard it

/**
 * How fast a wheel swipe's row may chase the fingers, by where it is (finger travel): slow to the open button and
 * through its detent, where a flick should stop; faster beyond, where only a long, intended swipe gets.
 */
export const chaseLimit = (raw: number) => (Math.abs(raw) < OPEN + DETENT / DETENT_RESIST ? MAX_SPEED : FULL_SPEED)

/**
 * One wheel step across, in px, at most MAX_STEP. A laptop trackpad under Linux sends a quick flick as a few
 * huge steps (150–265 px, from the MAIL_DEBUG_SWIPE log), so a flick crossed the latch in three steps and
 * deleted: speed deciding, which the swipe must never let it. Capped, and with RESIST, a commit takes a sustained
 * push of a dozen steps or more (about 490 px on a 364 px list), while slow, deliberate steps are untouched.
 */
export const wheelStep = (delta: number, unit: number) => {
  const d = delta * unit
  const a = Math.abs(d)
  return Math.sign(d) * (a <= MAX_STEP ? a : MAX_STEP + (a - MAX_STEP) * BEYOND)
}

/**
 * Whether the last steps of a sideways scroll are momentum rather than fingers. Fingers wobble; a glide
 * (the Magic Mouse's, or a trackpad's fling) shrinks by a steady fraction each step. Apple Mail lets only the
 * fingers swipe a row, so a glide ends the swipe where the fingers left it.
 */
/**
 * One wheel gesture across the whole list, and which way it goes, decided once, as Apple's do: rows move under
 * the pointer as a list scrolls, so this is kept for the list, not a row. A Magic Mouse often starts a vertical
 * scroll with one small sideways step (48 px across, none down): taken alone, that started a swipe, which then
 * swallowed the scroll and dragged the row (the hair trigger). Now a swipe needs two steps that are clearly
 * sideways; anything clearly vertical first makes the whole gesture a scroll.
 */
export interface Gesture {
  axis: 'x' | 'y' | null
  /** Travel so far, across and down, and the steps taken; `dx` the signed travel across, applied once decided. */
  ax: number
  ay: number
  dx: number
  n: number
  last: number
  /** The row the gesture began on: only it swipes. */
  row: object | null
  /** It sent its row away: what is left of it, until a quiet pause, moves no other row. */
  spent: boolean
}

export const newGesture = (): Gesture => ({ axis: null, ax: 0, ay: 0, dx: 0, n: 0, last: -Infinity, row: null, spent: false })

/** Adds a step to the gesture (a new one after a pause) and returns its axis, or null while still undecided. */
export function lockAxis(g: Gesture, dx: number, dy: number, now: number, row: object | null): 'x' | 'y' | null {
  if (now - g.last > (g.spent ? SPENT_QUIET_MS : WHEEL_END_MS)) Object.assign(g, newGesture(), { row })
  g.last = now
  g.n++
  g.ax += Math.abs(dx)
  g.ay += Math.abs(dy)
  g.dx += dx
  if (g.axis) return g.axis
  if (g.ay >= 8 && g.ay * 2 > g.ax) g.axis = 'y'
  else if (g.n >= 2 && g.ax >= 16 && g.ax >= 2 * g.ay) g.axis = 'x'
  return g.axis
}

const gesture = newGesture()

/** Wheel steps logged for tuning, when localStorage has mail.debugSwipe (the desktop app sets it with MAIL_DEBUG_SWIPE=1). */
const debugSwipe = () => {
  try {
    return localStorage.getItem('mail.debugSwipe') === '1'
  } catch {
    return false
  }
}

export function isGlide(steps: readonly number[]): boolean {
  if (steps.length < GLIDE_STEPS + 1) return false
  const last = steps.slice(-(GLIDE_STEPS + 1)).map(Math.abs)
  for (let i = 1; i < last.length; i++) {
    const r = last[i]! / last[i - 1]!
    if (!(r >= 0.5 && r < 0.995)) return false
  }
  return true
}
const STIFFNESS = 420 // the spring that closes the row or carries it off, per s²
const OPEN_STIFFNESS = 300 // softer, to the open button: a slower sway
const CARRY = 0.5 // of the release speed carried into the settle, so a fling doesn't throw it far past
const MAX_CARRY = 450 // px/s: at most this much, so a fast flick (from Flag across to Trash) only sways, never flies
const DAMPING = 0.47 // under critical: a short swipe goes a few px past the button and comes back (closing stays critical)
/** How long a committed row shows its action's colour before the gap folds, and how long the fold takes (mail.css). */
const LEAVE_MS = 140
const FOLD_MS = 160
const LEAVE_DAMPING = 1 // a commit eases off the edge, with nothing to bounce against
const LATCHED_RESIST = 0.42 // latched, the row keeps up a little better: the snap is the difference, a small jump
const SNAP_STIFFNESS = 380 // the snap at the latch
const SNAP_DAMPING = 0.4 // ...a small jump that sways a few times

/** Finger travel → where the row is drawn: 1:1 to OPEN, then RESIST, or LATCHED_RESIST as far as `snap` (0–1) has gone. */
export const resist = (raw: number, snap = 0) => {
  const a = Math.abs(raw)
  const k = RESIST + (LATCHED_RESIST - RESIST) * snap
  const through = DETENT / DETENT_RESIST // finger travel across the detent
  if (a <= OPEN) return Math.sign(raw) * a
  if (a <= OPEN + through) return Math.sign(raw) * (OPEN + (a - OPEN) * DETENT_RESIST)
  return Math.sign(raw) * (OPEN + DETENT + (a - OPEN - through) * k)
}
/** The inverse, so a swipe can start from where an open row rests. */
export const unresist = (shown: number) => {
  const a = Math.abs(shown)
  if (a <= OPEN) return Math.sign(shown) * a
  if (a <= OPEN + DETENT) return Math.sign(shown) * (OPEN + (a - OPEN) / DETENT_RESIST)
  return Math.sign(shown) * (OPEN + DETENT / DETENT_RESIST + (a - OPEN - DETENT) / RESIST)
}

/** The finger travel that latches a row `width` px wide. */
export const latchTravel = (width: number) => unresist(LATCH * width)

/**
 * Whether a click on the open button on side `dir` commits its action. A removing action (Trash) only once the
 * button has stopped moving on that side (`openedAt` finite): a click mid-swipe (a Magic Mouse pressed while the row
 * still slides) lands on Trash by chance, not by choice. Flag commits from any open button.
 */
export const clickCommits = (removes: boolean, phase: string, open: number, openedAt: number, dir: number) =>
  phase === 'open' && (!removes || (open === dir && Number.isFinite(openedAt)))

export function SwipeRow({ leading, trailing, children }: { readonly leading: RowAction; readonly trailing: RowAction; readonly children: ReactNode }) {
  const row = useRef<HTMLDivElement>(null)
  const content = useRef<HTMLDivElement>(null)
  const button = useRef<HTMLButtonElement>(null)
  const [side, setSide] = useState<'leading' | 'trailing' | null>(null)
  const [latched, setLatched] = useState(false)
  const [phase, setPhase] = useState<'rest' | 'moving' | 'open' | 'leaving' | 'gone'>('rest')

  // The live numbers, outside React: position, finger travel, speed (px/s), and the running animation.
  // `leaving`: a removing commit has begun, so a second (a double click on the button) is ignored.
  // `snap`/`snapV`/`snapFrame`: the latch's own spring, 0 (resisting) to 1 (latched), while the fingers are on.
  // `open`: the side whose button the row is heading to or resting on; `openedAt`: when it came to rest there
  // (Infinity while it slides), for `clickCommits`.
  const live = useRef({ open: 0, openedAt: 0, x: 0, raw: 0, v: 0, at: 0, frame: 0, latched: false, leaving: false, side: null as 'leading' | 'trailing' | null, snap: 0, snapV: 0, snapFrame: 0, target: 0, chaseFrame: 0 })
  const wheel = useRef<number>(0)
  // This swipe's sideways steps, and whether its glide is being swallowed until the wheel goes quiet.
  const steps = useRef<number[]>([])
  const gliding = useRef(false)
  const touch = useRef<{ x: number; y: number; raw: number; id: number; decided: boolean } | null>(null)

  const width = () => row.current?.getBoundingClientRect().width ?? 400

  /**
   * Draws the row at x, and tells React only what changed. While swiping, `latchAt` is where the row would be
   * without the snap, so the snap's own jump never decides the latch.
   */
  const draw = (x: number, latchAt = x) => {
    const l = live.current
    l.x = x
    if (content.current) content.current.style.transform = x ? `translateX(${x}px)` : ''
    if (button.current) button.current.style.width = `${Math.abs(x)}px`
    const nextSide = x < 0 ? 'trailing' : x > 0 ? 'leading' : null
    if (nextSide !== l.side) {
      l.side = nextSide
      setSide(nextSide)
    }
    const frac = Math.abs(latchAt) / width()
    const nextLatched = l.latched ? frac > UNLATCH : frac > LATCH
    if (nextLatched !== l.latched) {
      l.latched = nextLatched
      setLatched(nextLatched)
    }
  }

  const stop = () => {
    cancelAnimationFrame(live.current.frame)
    cancelAnimationFrame(live.current.snapFrame)
    cancelAnimationFrame(live.current.chaseFrame)
    live.current.chaseFrame = 0
  }

  const reduced = () => matchMedia('(prefers-reduced-motion: reduce)').matches

  /** Where the fingers put the row, with the snap as far as it has gone; drawn. */
  const place = () => {
    const l = live.current
    const x = Math.max(-width(), Math.min(width(), resist(l.raw, l.snap)))
    draw(x, resist(l.raw))
    return x
  }

  /** Springs the snap to `to` (0 or 1), redrawing from the fingers' travel each frame. */
  const snapTo = (to: number) => {
    const l = live.current
    cancelAnimationFrame(l.snapFrame)
    if (reduced()) {
      l.snap = to
      l.snapV = 0
      place()
      return
    }
    const c = 2 * Math.sqrt(SNAP_STIFFNESS) * SNAP_DAMPING
    let last = performance.now()
    const step = (now: number) => {
      const dt = Math.max(0, Math.min(0.032, (now - last) / 1000))
      last = now
      l.snapV += (-SNAP_STIFFNESS * (l.snap - to) - c * l.snapV) * dt
      l.snap += l.snapV * dt
      if (Math.abs(l.snap - to) < 0.002 && Math.abs(l.snapV) < 0.05) {
        l.snap = to
        l.snapV = 0
        place()
        return
      }
      place()
      l.snapFrame = requestAnimationFrame(step)
    }
    l.snapFrame = requestAnimationFrame(step)
  }

  /** Springs from here, at the speed it has, to `to`; then `done`. */
  // Closing never goes past rest: past 0 the other side's button would flash.
  const springTo = (to: number, done?: () => void, damping = to === 0 ? 1 : DAMPING, stiffness = damping < 1 ? OPEN_STIFFNESS : STIFFNESS) => {
    stop()
    const l = live.current
    l.open = Math.abs(to) === OPEN ? Math.sign(to) : 0
    l.openedAt = Infinity
    const settled = () => {
      if (l.open !== 0) l.openedAt = performance.now()
      done?.()
    }
    // Reduced motion: no movement of our own, only where the fingers put it.
    if (reduced()) {
      l.v = 0
      draw(to)
      settled()
      return
    }
    const c = 2 * Math.sqrt(stiffness) * damping
    let last = performance.now()
    const step = (now: number) => {
      // A frame's time is when the frame began, which can be before `last`: never step backwards.
      const dt = Math.max(0, Math.min(0.032, (now - last) / 1000))
      last = now
      const a = -stiffness * (l.x - to) - c * l.v
      l.v += a * dt
      let x = l.x + l.v * dt
      // Settling on a button never swings back across the middle, where the other side's button would flash.
      if (to !== 0 && x * to < 0) {
        x = 0
        l.v = 0
      }
      if (Math.abs(x - to) < 0.5 && Math.abs(l.v) < 20) {
        l.v = 0
        draw(to)
        settled()
        return
      }
      draw(x)
      l.frame = requestAnimationFrame(step)
    }
    l.frame = requestAnimationFrame(step)
  }

  /** Follows the fingers: raw travel in, drawn position and speed out. */
  const follow = (raw: number) => {
    const l = live.current
    cancelAnimationFrame(l.frame)
    const now = performance.now()
    const before = l.x
    const wasLatched = l.latched
    l.raw = raw
    const x = place()
    // Crossing the latch either way springs the snap; it then redraws on its own while the fingers rest.
    if (l.latched !== wasLatched) snapTo(l.latched ? 1 : 0)
    const dt = (now - l.at) / 1000
    if (dt > 0 && dt < 0.1) l.v = 0.6 * l.v + 0.4 * ((x - before) / dt)
    else l.v = 0
    l.at = now
  }

  /**
   * A wheel swipe: the fingers are at `target`, and the row chases them at chaseLimit at most. What is drawn is
   * what counts, so a flick that the row hasn't caught up with when the fingers stop ends where it is seen.
   */
  const chase = (target: number) => {
    const l = live.current
    l.target = target
    if (l.chaseFrame) return
    let last = performance.now()
    const step = (now: number) => {
      const dt = Math.max(0, Math.min(0.032, (now - last) / 1000))
      last = now
      const gap = l.target - l.raw
      const most = chaseLimit(l.raw) * dt
      follow(l.raw + Math.max(-most, Math.min(most, gap)))
      l.chaseFrame = Math.abs(l.target - l.raw) < 0.5 ? 0 : requestAnimationFrame(step)
    }
    l.chaseFrame = requestAnimationFrame(step)
  }

  const commit = (action: RowAction, direction: 1 | -1) => {
    const l = live.current
    if (l.leaving) return
    if (!action.removes) {
      action.run()
      setPhase('rest')
      springTo(0)
      return
    }
    l.leaving = true
    // The row under the pointer once this one has gone must not take up the rest of this swipe.
    gesture.spent = true
    setPhase('leaving')
    // Off the edge at no less than a brisk pace, then fold the gap.
    l.v = direction * Math.max(Math.abs(l.v), 1400)
    let folded = false
    const fold = () => {
      if (folded) return
      folded = true
      stop()
      const el = row.current
      if (el) {
        // From its height to none: a height the browser can animate, unlike auto.
        el.style.blockSize = `${el.getBoundingClientRect().height}px`
        requestAnimationFrame(() => requestAnimationFrame(() => (el.style.blockSize = '0px')))
      }
      setPhase('gone')
      window.setTimeout(() => action.run(), FOLD_MS)
    }
    springTo(direction * width() * 1.05, fold, LEAVE_DAMPING)
    // The spring eases into the edge; the row is out of sight well before it settles. The red behind it is only the
    // action's confirmation: a glimpse, then the gap folds (about 300 ms from release to gone, HIG's limit for motion).
    window.setTimeout(fold, LEAVE_MS)
  }

  // The click a touch swipe ends in is not a choice of the row (Apple Mail selects nothing on a swipe).
  const swiped = useRef(false)

  const release = () => {
    swiped.current = true
    window.setTimeout(() => (swiped.current = false), 0)
    const l = live.current
    // The fingers are off: from here the row's own spring has it, the snap is spent, and any chase ends where it is.
    cancelAnimationFrame(l.snapFrame)
    cancelAnimationFrame(l.chaseFrame)
    l.chaseFrame = 0
    l.snap = 0
    l.snapV = 0
    // Where the fingers got decides, not where the row has caught up to: the row chases a flick at a capped speed, so
    // deciding by the row would let speed decide (a quick full swipe would only open the button).
    const fingers = l.target
    l.target = l.raw
    const toward = (fingers || l.x) < 0 ? -1 : 1
    if (l.latched || Math.abs(fingers) >= latchTravel(width())) commit(toward < 0 ? trailing : leading, toward)
    else if (Math.abs(l.x) >= OPEN * 0.6) {
      setPhase('open')
      l.v = Math.max(-MAX_CARRY, Math.min(MAX_CARRY, l.v * CARRY))
      springTo(Math.sign(l.x) * OPEN)
    } else {
      setPhase('rest')
      springTo(0)
    }
  }

  // Trackpad: sideways wheel runs. A native listener, so the page doesn't go back or forward as well. It is added
  // once and calls this render's handler through a ref: re-adding one per row on every render made the list's
  // scrolling wait on the page while a new page of rows came in.
  const onWheelRef = useRef<(e: WheelEvent) => void>(() => {})
  useEffect(() => {
    const el = row.current
    if (!el) return
    const onWheel = (e: WheelEvent) => onWheelRef.current(e)
    el.addEventListener('wheel', onWheel, { passive: false })
    return () => el.removeEventListener('wheel', onWheel)
  }, [])
  {
    onWheelRef.current = (e: WheelEvent) => {
      if (e.ctrlKey || e.shiftKey) return
      const unit = e.deltaMode === 1 ? LINE_PX : e.deltaMode === 2 ? width() : 1
      const before = gesture.axis
      const axis = lockAxis(gesture, wheelStep(e.deltaX, unit), e.deltaY * unit, e.timeStamp, row.current)
      // A scroll scrolls; an undecided step moves nothing yet; only the row the swipe began on swipes.
      if (axis !== 'x' || gesture.row !== row.current) {
        if (debugSwipe() && Math.abs(e.deltaX) > Math.abs(e.deltaY)) console.debug(`[swipe] skip t=${Math.round(e.timeStamp)} dx=${e.deltaX} dy=${e.deltaY} axis=${axis} ownRow=${gesture.row === row.current} spent=${gesture.spent} n=${gesture.n}`)
        return
      }
      const swiping = wheel.current !== 0
      e.preventDefault()
      window.clearTimeout(wheel.current)
      wheel.current = window.setTimeout(() => {
        wheel.current = 0
        steps.current = []
        if (debugSwipe()) console.debug(`[swipe] end x=${Math.round(live.current.x)} latched=${live.current.latched}`)
        if (gliding.current) gliding.current = false
        else release()
      }, WHEEL_END_MS)
      // The glide after the fingers lift moves nothing; the row was let go when it began.
      if (gliding.current || live.current.leaving) return
      // Deciding: the travel across so far counts, not just this step.
      const dx = before === 'x' ? wheelStep(e.deltaX, unit) : gesture.dx
      if (debugSwipe()) console.debug(`[swipe] t=${Math.round(e.timeStamp)} dx=${e.deltaX} dy=${e.deltaY} mode=${e.deltaMode} x=${Math.round(live.current.x)} w=${Math.round(width())}`)
      if (!swiping) {
        live.current.raw = live.current.target = unresist(live.current.x)
        steps.current = []
      }
      steps.current.push(dx)
      if (isGlide(steps.current)) {
        if (debugSwipe()) console.debug('[swipe] glide: released')
        gliding.current = true
        release()
        return
      }
      setPhase('moving')
      chase(live.current.target - dx)
    }
  }

  // An open row closes when anything else is pressed.
  useEffect(() => {
    if (phase !== 'open') return
    const close = (e: PointerEvent) => {
      if (row.current?.querySelector('.swipe-actions')?.contains(e.target as Node)) return
      setPhase('rest')
      springTo(0)
    }
    document.addEventListener('pointerdown', close, true)
    return () => document.removeEventListener('pointerdown', close, true)
  })

  // Unmounted mid-swipe: no frame or wheel-end left to run (a late release could still commit).
  useEffect(
    () => () => {
      stop()
      window.clearTimeout(wheel.current)
    },
    [],
  )

  const onPointerDown = (e: ReactPointerEvent) => {
    if (e.pointerType === 'mouse') return
    touch.current = { x: e.clientX, y: e.clientY, raw: unresist(live.current.x), id: e.pointerId, decided: false }
  }
  const onPointerMove = (e: ReactPointerEvent) => {
    const t = touch.current
    if (!t || t.id !== e.pointerId) return
    const mx = e.clientX - t.x
    const my = e.clientY - t.y
    if (!t.decided) {
      if (Math.hypot(mx, my) < 8) return
      // Mostly up and down: a scroll, not a swipe.
      if (Math.abs(my) > Math.abs(mx)) {
        touch.current = null
        return
      }
      t.decided = true
      row.current?.setPointerCapture(e.pointerId)
    }
    setPhase('moving')
    follow(t.raw + mx)
  }
  const onPointerUp = (e: ReactPointerEvent) => {
    const t = touch.current
    touch.current = null
    if (t?.decided && t.id === e.pointerId) release()
  }

  const action = side === 'trailing' ? trailing : leading
  return (
    <div
      ref={row}
      className="swipe"
      onClickCapture={e => {
        if (swiped.current) e.stopPropagation()
      }}
      data-phase={phase}
      data-latched={latched || undefined}
      onPointerDown={onPointerDown}
      onPointerMove={onPointerMove}
      onPointerUp={onPointerUp}
      onPointerCancel={() => {
        touch.current = null
        release()
      }}
    >
      {side && (
        // Keyed by side: crossing the middle from Flag to Trash is a new button, not the old label sliding across.
        <div key={side} className="swipe-actions" data-side={side} data-tone={action.tone}>
          <button ref={button} type="button" tabIndex={-1} className="swipe-button" style={{ width: Math.abs(live.current.x) }} onClick={e => {
            // Pressing Trash or Flag acts on the row without choosing it, as in Apple Mail.
            e.stopPropagation()
            const dir = side === 'trailing' ? -1 : 1
            if (clickCommits(action.removes, phase, live.current.open, live.current.openedAt, dir)) commit(action, dir)
          }}>
            <span className="swipe-label">
              {action.icon}
              <span>{action.label}</span>
            </span>
          </button>
        </div>
      )}
      <div ref={content} className="swipe-content">
        {children}
      </div>
    </div>
  )
}
