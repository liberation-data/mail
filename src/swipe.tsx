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
 *   slides off at the speed it has, then the rows below slide up over its place (listMotion.ts).
 * - How fast the swipe was never decides whether it commits: a flick that stops short only opens the button.
 *
 * The limit on Linux (2026-12): a page's wheel events carry no phase, so Mail can't tell fingers on the surface from
 * the glide after they lift. macOS marks each event (finger or momentum) and Apple Mail moves a row with fingers only.
 * libinput knows when fingers lift (its scroll-stop event), but Chromium doesn't pass that on to pages. A Magic
 * Mouse's glide on Linux comes from its driver (mousetouch), in uneven steps sized by the time between them, so
 * guessing momentum from step sizes or pauses failed: steady-decay detection misses it, and a pause rule (tried
 * 2026-12-18) made swipes erratic. So the glide counts, and a mouse swipe is a little easy to take all the way.
 *
 * Once a wheel swipe commits, though, what is left of it moves no row (#220): the row that slides up under the pointer
 * as the committed one leaves, a row back under the same key, one left open. A quiet pause (350 ms, until 2026-12-21)
 * didn't end it reliably: the glide stalls for longer while the page is busy (the list redrawing as a row leaves), and
 * then the next row took the rest. Speed does: a step is the travel since the last, so size over time is steady even
 * when the steps are not, and a glide only ever slows. Fingers starting again start from rest and speed up, so a new
 * swipe is one that goes RISE times faster than the slowest since the commit, RISE_STEPS steps in a row (or turns the
 * other way); its slow first steps count. A step more down than across scrolls, and the rest stays spent: mousetouch
 * glides down as well as across if the swipe drifted, and in whole notches a frame can come with a notch down only.
 * Speed is over the real time between steps (a frame is 8 ms at 120 Hz), but a glide can stall and come back with a
 * frame's travel after it, not the stall's, so the slowest a new swipe rises past is measured only between steps with
 * no stall between them (as recorded on a Magic Mouse: src/fixtures/swipe-capture-*.jsonl, swipeReplay.dom.test.tsx).
 * Tuned against those and
 * modelled Magic Mouse and laptop glides with stalls, the page at 60 and 120 Hz (swipeGlide.dom.test.tsx): at RISE 2
 * a gentle second swipe after a fast one could stay dead in whole-notch scrolling, at 1.3 a glide with uneven timing
 * could move the next row. A second swipe moves within about its first four steps, a frame or two later than one on a
 * list at rest, however soon after the first, once begun after the first's row could be seen to go (REACT_MS); only a
 * very short, gentle one in whole notches (two notches and a short glide) can stay dead.
 *
 * Speed alone is read off timing, though, and page stalls corrupt timing. Shape doesn't change with it: through
 * mousetouch, fingers send whole notches (48 px and multiples, 11 or 22 ms apart) and the glide after them smooth steps
 * that only slow (102, 97, 95, 40, 38, 33), in all 18 sessions recorded (src/fixtures, swipeStress.dom.test.tsx;
 * 29-32 left out of the tuning). So once a gesture is known to come in notches (`notched`: its first three steps)
 * and the mouse's glide is known to be smooth (`smooth`: a notched gesture has sent a glide, GLIDE_STEPS + 1 steps in
 * a row that weren't notches, each a steady fraction of the last, as `isGlide` reads one; until then, as for the first
 * swipes of a session before any glide, speed alone), only notches start a new swipe after a commit, whatever their
 * timing: a smooth step can't count as rising. Nor is a notch ever read as a glide's let-go before the commit
 * (`isGlide`). Notches after a pause start one too (REST_MS). The speed rules and their stall handling still read the slowest
 * those notches rise against: without them, a stall's low speed let a glide's chance 48s rise (a glide can pass
 * through 48, 48 as it slows; against an honest slowest, a slowing glide never rises).
 * Steps that aren't notched (macOS, whose Magic Mouse and trackpad send small px steps; a laptop trackpad; a mouse
 * whose glide comes in notches too) never meet these rules and go by speed alone, as before.
 *
 * Check from time to time whether either has improved, and if so let only fingers move a row:
 *   - Chromium exposing a wheel event's phase (began / changed / ended / momentum) to pages, as macOS gives apps
 *     natively;
 *   - mousetouch marking where the fingers lift, or leaving momentum to the app (as the trackpad does).
 * Run the desktop app with MAIL_SWIPE_LOG=1 to record each wheel step and what the swipe made of it (`swipeLog`), to
 * replay as a test (swipeTesting.tsx).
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
const FRAME_WAIT_MS = 500 // ...at the next frame, or this long after if none comes (a hidden or minimised window draws none)
/**
 * After a wheel swipe commits, what is left of it (fingers or glide) moves no row until a new swipe is clear: one that
 * speeds up to RISE times the slowest the wheel has gone since, RISE_STEPS steps in a row (`startsAgain`).
 */
const RISE = 1.5
const RISE_STEPS = 2
const SPENT_MAX_MS = 2500 // ...or once this long has gone by since: no glide lasts longer (mousetouch's longest is about 2.3 s)
/**
 * A new swipe after a commit is one the person began once they could see the row go: a stroke begun less than REACT_MS
 * after the commit (on the wheel's clock) began before that, and is the same push, still aimed at the row that left,
 * however it rises (#497). On a busy machine (capture 55, load 22 on 32 threads) the row barely moved as the fingers
 * swiped, so they lifted and swiped again at once; the commit came 33 ms before that second stroke's first notch, which
 * then rose and sent the row that slid into its place away too. In every other recording a meant swipe after a commit
 * began 657 ms after it or more (19 of them); a person sees a change and acts on it in 150 ms at the quickest.
 * The stroke's start is where its rise counts from (the slowest since the commit, `from`), or its first step after a
 * pause (REST_MS); a later stroke, after the fingers lift and the glide slows again, starts afresh.
 */
const REACT_MS = 150
/**
 * And none at all within FLOOR_MS of the commit itself, on the wheel's clock, whatever the stroke's start says: a lost or
 * merged step can read as the slowest yet and restart the stroke (`from`) mid-push, past REACT_MS (#506, capture 55 in
 * the real window). In every recording the soonest stroke after a commit began 657 ms after it (capture 2; 525 ms at
 * the stress run's fastest hand, 1.25 times), and the soonest that meant a commit 695 ms. In the real window, capture
 * 55's push restarted so rose 245 ms after the commit. Past FLOOR_MS, a stall's lost or merged steps read the slowest yet
 * low too, and a later batch or the glide after it rose past that 424-759 ms after the commit, when a meant swipe can
 * begin: so nothing measured across a stall lowers the floor a rise is measured against (`Pace.gap`, #514).
 */
const FLOOR_MS = 400
const MIN_DT = 4 // ms: a step less than this after the last (two at once, or a time out of order) is part of it, not a burst of speed
/**
 * A step more than GAP_MS after the last, and more than GAP_RATIO times as long as the shortest of the three steps
 * before it took, and with less than 1/GAP_RATIO of the travel the speed before would have sent by then, comes after
 * a stall (the driver or the page paused, and what it sent meanwhile was lost), and a glide may go on after it: over it,
 * the speed reads no slower than a glide slows to, GLIDE_DECAY a ms (`paceOf`, #220), and the floor since a commit
 * stays as it was (`Pace.gap`, #514). (A step a frame
 * late with all its travel, 24 ms after an 8 ms one, reads over the real time as it is; taken as a stall, a gentle
 * swipe's fingers there could stay dead.) In whole notches (each step a
 * whole number of the one before, both at least NOTCH_PX, and the one before that too: `wholeNotches`), STALL_MS and
 * STALL_RATIO times the shorter of the two steps before instead: a slow swipe's fingers send
 * notches far apart, and the step after a stall can't be told from one of those. From swipes recorded on a Magic
 * Mouse (src/fixtures):
 * - its glide's frames come 16 ms apart, now and then 8 or 24, or 33-35 after one the page missed; fingers' steps 11 or
 *   22 ms apart, and up to 90 as they start slowly, each less than twice the last (in whole notches of 48 px); so
 *   60 ms and 4 times is never a step of a moving swipe in notches;
 * - its glide stalled for 101, 266 and 786 ms (5.6 to 49 times its frame), and each time came back with about a
 *   frame's travel, at the speed it would have slowed to by then, not with the stall's travel; and once for only 52 ms,
 *   3.25 times a 16 ms frame (swipe-capture-3), after which the frames read as fingers speeding up and took the next
 *   row; a smooth glide's step 20 ms and twice its frame after the last is a stall, then; its frame the shortest of
 *   three steps, as the page can miss two frames in a row just before a stall (32, 32, then 40 ms);
 * - its glide slows by 0.998 a ms (90 to 67 px a frame in 138 ms, 157 to 132 in 127, 58 to 44 in 129).
 * The shorter of two steps, as the one just before a stall can be a frame the page missed (101 ms is not 4 times 33).
 * At 2 times, gentle swipes in whole notches just after a glide could stay dead (four in 600 modelled ones, against one).
 */
const STALL_MS = 60
const STALL_RATIO = 4
const GAP_MS = 20
const GAP_RATIO = 2
/**
 * A smooth step more than SMOOTH_GAP_MS after the last comes across a stall too, whatever it carries and whatever came
 * before (`Pace.gap`, #514). Inside a stroke in the recordings (src/fixtures), 856 steps that aren't notches: up to 68 ms
 * apart (a glide's first step after the fingers lift, 40-68 ms), then 90 (826 px merged, capture 55), 101, 107, 266 (a
 * glide stalled) and 268 (1192 px merged). On a busy page every step can be late, so the steps before are no measure:
 * capture 55's 113 ms after 62 ms ones. Not a notch (`isNotch`): fingers start slowly in notches up to 146 ms apart
 * (capture 24; 90, 126 and 216 in capture 2). Nor a step in whole clicks with the two before (`wholeNotches`): a wheel
 * whose glide comes in clicks sends them further apart as it slows, and fingers touching down show only as the next
 * click coming late (swipeGlide.dom.test.tsx).
 */
const SMOOTH_GAP_MS = 70
const NOTCH = 48 // px: mousetouch's notch, as recorded
const NOTCH_SLACK = 2 // px: see isNotch
/**
 * A gesture comes in notches when its first NOTCHED_STEPS steps across all are. Any step can be a whole number of
 * notches give or take NOTCH_SLACK by chance (5 in 48 of big ones: a laptop trackpad's flick, 150-265 px a step; a fast
 * macOS swipe), and two of three made about 1 in 50 of those notched, their second swipe after a commit then dead
 * (modelled). In all the recordings, three of three reads the same.
 */
const NOTCHED_STEPS = 3
/**
 * Notched and spent, a notch after a pause of more than REST_MS is fingers again: with the next step (whatever its
 * shape) when the step before the pause was a notch too (fingers that left no glide); else with a second notch within
 * three steps (a stall's travel all at once can add up to whole notches, once). A glide back after a stall comes with
 * a frame's travel at its slowed speed, and smoothly, so it never sends two. REST_MS is longer than a page stall and
 * shorter than the 291 ms fingers rested between strokes, the shortest recorded: at 200, 2 carry-overs in the stress
 * run, at 160, 7, at 100, 13 (plays of each are in the fast suite, swipeStress.dom.test.tsx).
 */
const REST_MS = 250
/**
 * ...but a step after the gap that carries BATCH px/ms or more over all of it is no pause: the page was held up, and
 * what the wheel sent meanwhile came as one (#506). Fingers that rest send nothing, and start again from rest: in every
 * recording the first step after a pause carried 0.32 px/ms over it at most (96 px after 302 ms); a stall's batches
 * 3.9 to 8.3 (1152 px after 298 ms, 3897 after 470: capture 55, a busy machine). Read as a pause, capture 55's second
 * push (begun as the row went, so REACT_MS) became a stroke of its own at the batch, rose and took the next row: 33
 * carry-overs in its stress run (MAIL_SWIPE_STRESS=12), 16 of them commits; 14 and 6 with BATCH (10 and 4 with FLOOR_MS too), the rest where a stall
 * lost steps instead (the slowest yet, after it, lowered the floor: none since `Pace.gap`, #514). The step's size alone can't say it: fingers
 * at speed send 433-481 px in one step. Merged, steps lose their notch shape too, so MOVE_NOTCHES and "fingers again"
 * can't read them; nothing here guesses a batch's shape.
 */
const BATCH = 1
/**
 * A gesture begun in notches (each step a whole notch so far, or soon after a notched gesture) decides it is a swipe
 * only once its steps across add up to MOVE_NOTCHES notches, give or take NOTCH_SLACK; the row then chases all of
 * that travel, so a swipe loses none of it. Two stray notches, 11 ms apart, a while after a scroll, opened a row to
 * Flag (#488, swipe-capture-53): in the recordings (src/fixtures) every swipe a person made went three notches (144 px)
 * or more before it ended, the shortest exactly three (two in capture 53), and a sideways run inside a scroll was two
 * notches at most bar one. A gesture that `startsAgain` starts while the commit's glide could still be
 * going (SPENT_MAX_MS) the same way is past it already, but not one long after or the other way, when two notches are as stray as ever; a step that
 * isn't a notch (a trackpad's) ends the wait.
 */
const MOVE_NOTCHES = 3
/**
 * A swipe begun with the row not open (at rest, or springing back to it) that ends a brush of the mouse's surface
 * springs back closed: in notches, all of it within BRUSH_MS of its first step, and less than one notch past
 * MOVE_NOTCHES (`brushed`). A finger touching the surface as the mouse moves, the pointer passing over rows, sends a few
 * notches quickly and nothing more (#750: 48, 48, 48 within 33 ms; -48, -96 within 35), and each opened its row to Flag.
 * A meant swipe of only three notches came slower in every recording (90 and 100 ms, captures 6b and 53: fingers start
 * slowly), and every quick one went on past four notches (src/fixtures). Springing back, not holding the swipe for a
 * fourth notch: held, a quick swipe's row began a step later, and at MAIL_SWIPE_STRESS=4 two more of 1845 meant swipes
 * fell short of the latch (capture-24, everything). A meant quick flick of three notches only opens nothing: it can't
 * be told from a brush.
 */
const BRUSH_MS = 50
const NOTCH_PX = 30 // px: under the 48 px notches recorded; a smooth glide's smaller whole-px steps (8, 16, 8) are often whole multiples too
/**
 * After a stall, fingers that touched down then and speed up can read as no faster than the glide was (a gentle second
 * swipe after a fast one), and a glide back with a frame's travel as no slower than its slowest: the step after the
 * stall is all that tells them apart. For PAUSE_MS after a stall, a step RISE times faster than the stall's own and
 * PAST_GLIDE times faster than the glide was going before the stall, slowed only from the stall's end, counts as a rise: a
 * glide never goes faster. Only for PAUSE_MS, as a real glide can slow less than GLIDE_DECAY (0.9986 a ms, recorded), and
 * by 370 ms that is 1.25 times. Not slowed over the stall itself: a stall the page made (steps lost, not the mouse's own)
 * leaves the glide as fast as it was, and slowed over 106 ms, a glide after it rose past that (capture 55, everything,
 * seed 12, #514).
 */
const PAUSE_MS = 120
const PAST_GLIDE = 1.25
const GLIDE_DECAY = 0.998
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
 * sideways (and in whole notches, three notches of travel: MOVE_NOTCHES); anything clearly vertical first makes the
 * whole gesture a scroll.
 */
export interface Gesture {
  axis: 'x' | 'y' | null
  /** Travel so far, across and down, and the steps taken; `dx` the signed travel across, applied once decided. */
  ax: number
  ay: number
  dx: number
  n: number
  last: number
  /** When its first step came (BRUSH_MS); -Infinity in one that takes up a spent gesture's steps. */
  began: number
  /** Travel across so far, px before wheelStep, for MOVE_NOTCHES: Infinity in one begun soon after a commit (see MOVE_NOTCHES). */
  across: number
  /** The row the gesture began on: only it swipes. */
  row: object | null
  /** The last step across, px (before wheelStep), and the time it covered: for the speed `startsAgain` reads. */
  lastD: number
  lastDt: number
  /** The step across before that, px, and the time it took, ms; and the time the one before that took. */
  prevD: number
  prevDt: number
  prev2Dt: number
  /** How fast it is going, px/ms, read so a stall doesn't read as slowing (`paceOf`), and whether the last step came after one. */
  pace: number
  stalled: boolean
  /**
   * Whether its steps come in whole notches (a Magic Mouse through mousetouch), from its first NOTCHED_STEPS steps
   * across: null until then (`notches` of them so far). A gesture soon after a notched one is notched too: the same
   * mouse, and its first steps can be a glide's.
   */
  notched: boolean | null
  notches: number
  /**
   * A notched gesture has sent a glide of steps across that weren't notches (`tail`, as `isGlide` reads one): the mouse's
   * glide is smooth (as recorded), so its notches are only ever fingers. A step that isn't a notch is not enough: a
   * wheel in lines or clicks sends whole notches (3 lines of 16 px, 2 clicks of 120) among steps that aren't, at the
   * same pace, and never a glide of them. Kept from gesture to gesture for the session (the mouse's, not the
   * gesture's: reset with each gesture, the glides of the stress run's next swipes went without it, 90 carry-overs);
   * read only while notched, so another device (a plain mouse's Shift+wheel, 120 or 53 px clicks) never meets it.
   */
  smooth: boolean
  /** The last steps across that weren't notches, in a row, px: at most GLIDE_STEPS + 1. Kept, as `smooth` is. */
  tail: number[]
  /** It committed: what is left of it moves no row, until `startsAgain`. */
  spent: Spent | null
}

interface Spent {
  /** When its last step came, and which way it went (the sign of a step across). */
  at: number
  dir: number
  /** When it committed, on the wheel's clock (REACT_MS); and when the stroke a rise would start began: its slowest step since. */
  made: number
  from: number
  /**
   * The slowest it has gone since, px/ms, measured between steps with no stall between them (`Pace.gap`), and how many
   * steps since have been at least RISE times that; and the slowest it has read, stalls too, where a stroke starts.
   */
  floor: number
  rising: number
  low: number
  /** The last stall: when it ended, the speed over it, the speed the glide would have slowed to by then, and before it, px/ms. */
  pause: { at: number; low: number; glide: number; before: number } | null
  /** Whether the last step came across a stall (`Pace.gap`): the next step's speed, over it too, spans the stall. */
  gapped: boolean
  /** The steps from the slowest on, which count for a swipe that starts there. */
  carry: { dx: number; ax: number; ay: number; n: number }
  /** Notched, steps since a pause that began with a notch, and how many of them were notches (REST_MS). */
  fresh: { steps: number; notches: number; sure: boolean; at: number } | null
}

export const newGesture = (): Gesture => ({ axis: null, ax: 0, ay: 0, dx: 0, n: 0, across: 0, last: -Infinity, began: -Infinity, row: null, lastD: 0, lastDt: Infinity, prevD: 0, prevDt: Infinity, prev2Dt: Infinity, pace: 0, stalled: false, notched: null, notches: 0, smooth: false, tail: [], spent: null })

/**
 * The gesture committed its row, going `dir` (the sign of its steps across), at `made` on the wheel's clock (its last
 * step's time, or that plus WHEEL_END_MS for a commit at the wheel's end): the rest of it is spent.
 */
export function spend(g: Gesture, dir: number, made = g.last) {
  g.spent = { at: g.last, dir, made, from: made, floor: Infinity, rising: 0, low: Infinity, pause: null, gapped: false, carry: { dx: 0, ax: 0, ay: 0, n: 0 }, fresh: null }
}

/**
 * Whether a step of a spent gesture starts a new swipe. Fingers start from rest and speed up; a glide only slows,
 * however unevenly its steps come (each is the travel since the last, so its speed, size over time, is steady when
 * its sizes are not). So a new swipe is one that goes RISE times faster than the slowest since the commit, for
 * RISE_STEPS steps in a row. Going the other way starts one at once: a glide never does. (A step more down than
 * across never gets here: see lockAxis.)
 *
 * A glide can stall, though, and come back with a frame's travel after it, not the stall's: over the stall's time
 * that step read as a glide all but stopped, so the frames after it read as a rise and took the next row (#220, a
 * Magic Mouse glide back after 101 and 266 ms). So over a stall the speed reads no slower than the glide would have
 * slowed to by then (GLIDE_DECAY), and the step after a stall reads alone, not over the stall with it; and neither
 * lowers the floor a rise is measured against, as a stall's lost or merged steps say nothing of it (`Pace.gap`, #514). Fingers starting
 * from rest still read as slow, then fast: their first steps after the stall are as slow as they are; and the rise
 * still reads over the real time, so a stall's travel that comes all at once after it (the page busy) is no burst of
 * speed. A stall can be short (52 ms) and come just before the commit, so every step's speed is read this way
 * (`paceOf`). Fingers that touch down in a stall and go about as fast as the glide did rise past it: see PAST_GLIDE.
 */
function startsAgain(g: Gesture, s: Spent, dx: number, dy: number, raw: number, now: number, dt: number, { pace, stalled, own, glide, gap }: Pace) {
  if (now - s.at > SPENT_MAX_MS || raw * s.dir < 0) {
    s.carry = { dx: 0, ax: 0, ay: 0, n: 0 }
    return said(true, raw * s.dir < 0 ? 'other way' : 'timed out')
  }
  if (!raw) return said(false, 'no step across')
  // A pause (REST_MS), not a stall's batch (BATCH).
  const rested = dt > REST_MS && Math.abs(raw) < BATCH * dt
  if (dt < MIN_DT) {
    s.carry = { dx: s.carry.dx + dx, ax: s.carry.ax + Math.abs(dx), ay: s.carry.ay + Math.abs(dy), n: s.carry.n + 1 }
    return said(false, 'part of the last step')
  }
  // A notch after a pause is fingers again: see REST_MS. Only on a mouse whose glide is smooth (this step can be the
  // last of the first glide that shows it): one that glides in notches too can't be told this way.
  if (g.notched) {
    const notch = isNotch(raw)
    const smooth = g.smooth
    if (rested && !s.fresh) {
      // Sure (rested), the next step goes with it whatever its shape: the page can lose the fingers' other notches, or
      // add them up with their glide.
      s.fresh = notch ? { steps: 1, notches: 1, sure: isNotch(g.lastD), at: now } : null
      if (s.fresh) s.carry = { dx: 0, ax: 0, ay: 0, n: 0 }
    } else if (s.fresh) {
      s.fresh.steps++
      if (notch) s.fresh.notches++
      if (s.fresh.notches >= RISE_STEPS || s.fresh.sure) {
        // Begun before the person could see the row go: the same push (REACT_MS).
        if (smooth && s.fresh.at - s.made >= REACT_MS && now - s.made >= FLOOR_MS) return said(true, 'fingers again')
        s.fresh = null
      } else if (s.fresh.steps - s.fresh.notches >= RISE_STEPS) s.fresh = null
    }
  }
  // Over this step and the one before, so a step that came early or late doesn't read as a change of speed.
  const speed = (Math.abs(raw) + g.lastD) / (dt + g.lastDt)
  const slowest = s.floor
  // The floor is measured only between steps with no stall between them, or none yet since the commit (`Pace.gap`).
  // A pause is the fingers resting, not a stall: what comes after it starts from rest (REST_MS, BATCH). Taken as one, a
  // plain mouse's clicks after a pause, as fast as before it, never rose (swipe.test.ts).
  const stall = gap && !rested
  const measured = !stall && !s.gapped
  s.gapped = stall
  if (stalled) s.pause = { at: now, low: own, glide, before: g.pace }
  const p = s.pause
  const pastGlide = !!p && now - p.at <= PAUSE_MS && speed >= RISE * p.low && speed > PAST_GLIDE * p.before * GLIDE_DECAY ** (now - p.at)
  const rose = speed >= RISE * s.floor || pastGlide
  let why = 'not rising'
  // After a pause, what comes is a stroke of its own, from here (REACT_MS).
  if (rested) s.from = now
  // The stroke starts again at the slowest yet, across a stall too: the fingers can touch down in one (the glide stops at
  // once, so the next step comes late and small), and a stroke begun then is as soon after the commit as it began
  // (REACT_MS). Started only where the floor fell, a push begun as the row went (#497) read as begun a frame later,
  // past REACT_MS, and took the next row (swipeGlide.dom.test.tsx).
  const lowest = pace < s.low
  if (lowest) {
    s.low = pace
    s.carry = { dx: 0, ax: 0, ay: 0, n: 0 }
    s.from = now
  }
  if ((measured || s.floor === Infinity) && pace < s.floor) {
    s.floor = pace
    s.rising = 0
    why = 'slowest yet'
  } else if (lowest) {
    s.rising = 0
    why = 'slowest yet, over a stall'
  } else if (!rose || (g.notched && g.smooth && !isNotch(raw))) s.rising = 0
  else if (++s.rising >= RISE_STEPS) {
    if (s.from - s.made >= REACT_MS && now - s.made >= FLOOR_MS) return said(true, 'rose', speed, slowest, s.rising, pace)
    // A stroke begun before the person could see the row go: it rises, but it is the push that sent the row away.
    s.rising = 0
    why = 'too soon'
  } else why = 'rising'
  s.carry = { dx: s.carry.dx + dx, ax: s.carry.ax + Math.abs(dx), ay: s.carry.ay + Math.abs(dy), n: s.carry.n + 1 }
  return said(false, why, speed, slowest, s.rising, pace)
}

interface Pace {
  /** How fast it is going, px/ms; whether the step came after a stall; its own speed; the speed before, slowed since. */
  pace: number
  stalled: boolean
  own: number
  glide: number
  /**
   * Whether the step came across a stall (`stalled`, or smooth and more than SMOOTH_GAP_MS after the last, a batch
   * whatever it carried; a pause, REST_MS, is the fingers resting, not a stall). Its steps were lost or merged, so its
   * speed, and the next step's over it, say nothing of how slow the wheel went: neither lowers the floor a new swipe
   * must rise past (#514). In capture 55's stress plays they did, 10 carry-overs in 6 plays: steps lost in the push read
   * as its slowest yet, and a later batch, or the glide after a stall, rose past that 424-759 ms after the commit.
   * Judged over the stall step alone (not the one after), 7 of them; with only `stalled` (not SMOOTH_GAP_MS), 3. Until the
   * floor has been measured once, a step across a stall still sets it: a stroke begun after a pause, its start merged
   * into one batch (capture 2, everything, seed 1), else has only its fast steps to rise against, and stays dead.
   */
  gap: boolean
}

/**
 * Whether two steps across, px, are whole notches: each a whole number of the other, both at least NOTCH_PX. A smooth
 * glide sends whole px, so it can send the same size twice (40 px, a stall, 40 px back): only three steps in a row
 * that are (the step before the last too) are read as notches, so that glide's stall is still one.
 */
function wholeNotches(a: number, b: number) {
  const lo = Math.min(a, b)
  const hi = Math.max(a, b)
  return lo >= NOTCH_PX && Math.abs(hi / lo - Math.round(hi / lo)) < 1e-6
}

/**
 * Whether one step across, px, is a whole number of notches: one exactly NOTCH, or more give or take NOTCH_SLACK (fingers
 * at speed send 145, 385, 433 now and then; a single notch was always 48 as recorded). In the recordings, steps of two
 * notches or more are off by 1 about three times as often as by chance, by 2 a little more often; at a slack of 0 the
 * stress run left 290 swipes dead against 209.
 */
export const isNotch = (raw: number) => {
  const a = Math.abs(raw)
  const k = Math.round(a / NOTCH)
  return k === 1 ? a === NOTCH : k > 1 && Math.abs(a - k * NOTCH) <= NOTCH_SLACK
}

/**
 * How fast the wheel is going at a step across, px/ms, for the slowest `startsAgain` reads: over this step and the
 * one before; the step after a stall, alone; and over a stall no slower than the glide would have slowed to. Read for
 * every step, not only once spent, so a stall just before the commit doesn't read as the glide all but stopped.
 */
function paceOf(g: Gesture, raw: number, dt: number): Pace {
  const own = Math.abs(raw) / dt
  const frame = Math.min(g.lastDt, g.prevDt)
  const notch = wholeNotches(Math.abs(raw), g.lastD) && wholeNotches(g.lastD, g.prevD)
  const glide = g.pace * GLIDE_DECAY ** dt
  const stalled = notch ? dt > Math.max(STALL_MS, STALL_RATIO * frame) : dt > Math.max(GAP_MS, GAP_RATIO * Math.min(frame, g.prev2Dt)) && GAP_RATIO * own < glide
  const gap = stalled || (dt > SMOOTH_GAP_MS && !notch && !isNotch(raw))
  if (stalled) return { pace: Math.max(own, glide), stalled, own, glide, gap }
  return { pace: g.stalled ? own : (Math.abs(raw) + g.lastD) / (dt + g.lastDt), stalled, own, glide, gap }
}

/**
 * Adds a step to the gesture (a new one after a pause, or once a spent one `startsAgain`) and returns its axis, or
 * null while still undecided. `raw`: the step across before wheelStep. `row`: the one under the pointer, null while it
 * is leaving the list.
 */
export function lockAxis(g: Gesture, dx: number, dy: number, now: number, row: object | null, raw = dx): 'x' | 'y' | null {
  // Spent, a step more down than across scrolls, and is not a step across for the speed: the glide may go down too.
  if (g.spent && Math.abs(dy) > Math.abs(raw)) return 'y'
  // The real time since the last step: a frame is 8 ms at 120 Hz, and taking it as more halves a glide's speed in the
  // steps that came alone, so one that came with two device steps in it read as a new swipe.
  const dt = now - g.last
  if (raw && dt >= MIN_DT) {
    g.tail = isNotch(raw) ? [] : [...g.tail.slice(-GLIDE_STEPS), Math.abs(raw)]
    if (g.notched && isGlide(g.tail)) g.smooth = true
  }
  const read = raw && dt >= MIN_DT ? paceOf(g, raw, dt) : { pace: g.pace, stalled: g.stalled, own: 0, glide: 0, gap: false }
  const { pace, stalled } = read
  if (g.spent ? startsAgain(g, g.spent, dx, dy, raw, now, dt, read) : now - g.last > WHEEL_END_MS) {
    // A swipe that started on the slow steps before it counts them. Soon after a notched gesture (within SPENT_MAX_MS,
    // as long as its glide can last), it is the same mouse: notched, though its first steps can be a glide's (fingers
    // that sent three notches, then lifted; a glide back after a stall). `smooth` is the mouse's: kept, and so is the
    // `tail` that shows it. Past MOVE_NOTCHES only going on the same way: the other way, two notches can be the
    // fingers drifting back as they lift, as stray as any (#488).
    const { dx: cdx, ax, ay, n } = g.spent?.carry ?? { dx: 0, ax: 0, ay: 0, n: 0 }
    const same = g.notched === true && now - g.last <= SPENT_MAX_MS
    Object.assign(g, newGesture(), { row, dx: cdx, ax, ay, n, began: n ? -Infinity : now, across: g.spent && now - g.spent.at <= SPENT_MAX_MS && raw * g.spent.dir > 0 ? Infinity : 0, notched: same ? true : null, smooth: g.smooth, tail: g.tail })
  }
  if (raw && g.notched === null && dt >= MIN_DT) {
    if (!isNotch(raw)) g.notched = false
    else if (++g.notches >= NOTCHED_STEPS) g.notched = true
  }
  g.pace = pace
  g.stalled = stalled
  // Begun over a row on its way out (`row` null): the next row under the pointer takes it up.
  g.row ??= row
  g.last = Math.max(g.last, now)
  if (raw && dt < MIN_DT) g.lastD += Math.abs(raw)
  else if (raw) {
    g.prevD = g.lastD
    g.lastD = Math.abs(raw)
    g.prev2Dt = g.prevDt
    g.prevDt = g.lastDt
    g.lastDt = dt
  }
  g.n++
  g.across += Math.abs(raw)
  g.ax += Math.abs(dx)
  g.ay += Math.abs(dy)
  g.dx += dx
  if (g.axis) return g.axis
  if (g.ay >= 8 && g.ay * 2 > g.ax) g.axis = 'y'
  else if (g.n >= 2 && g.ax >= 16 && g.ax >= 2 * g.ay && (g.notched === false || g.across >= MOVE_NOTCHES * NOTCH - NOTCH_SLACK)) g.axis = 'x'
  return g.axis
}

/**
 * Whether the gesture so far is a brush of the mouse's surface (BRUSH_MS): in notches, all of its steps across within
 * BRUSH_MS of its first, and less than one notch past MOVE_NOTCHES. A swipe that ends so springs back closed.
 */
export const brushed = (g: Gesture) => g.notched !== false && g.last - g.began < BRUSH_MS && g.across < (MOVE_NOTCHES + 1) * NOTCH - NOTCH_SLACK

const gesture = newGesture()

/**
 * The swipe log (#220): the wheel steps a row gets, with their times, and what the swipe made of each, one JSON line
 * apiece starting `swipe-log `, for a real device's swipes to be replayed as a test (swipeTesting.tsx). On when the
 * desktop app runs with MAIL_SWIPE_LOG=1 (its preload says so as mailNative.swipeLog), and the lines go to the app's
 * log. Rows are numbered in the order seen, and where they are in the list: nothing of a message is written. Off, it
 * costs a check of `swipeLog` a step.
 */
let swipeLog: ((line: string) => void) | null = (globalThis as { mailNative?: { swipeLog?: boolean } }).mailNative?.swipeLog === true ? line => console.debug(line) : null
let rowsSeen = new WeakMap<object, number>()
let rowsCounted = 0
/** For tests: where the log goes, or null for off; rows are numbered afresh. */
export function logSwipesTo(sink: ((line: string) => void) | null) {
  swipeLog = sink
  rowsSeen = new WeakMap()
  rowsCounted = 0
}
const rowNo = (row: object | null) => {
  if (!row) return null
  let n = rowsSeen.get(row)
  if (n === undefined) rowsSeen.set(row, (n = rowsCounted++))
  return n
}
const record = (what: Record<string, unknown>) => swipeLog?.(`swipe-log ${JSON.stringify(what)}`)
/** What `startsAgain` made of the last step, for the log. */
let again: { starts: boolean; why: string; speed?: number; slowest?: number; rising?: number; pace?: number } | null = null
function said(starts: boolean, why: string, speed?: number, slowest?: number, rising?: number, pace?: number) {
  if (swipeLog) again = { starts, why, speed: round(speed), slowest: round(slowest), rising, pace: round(pace) }
  return starts
}
const round = (n: number | undefined) => (n === undefined || !Number.isFinite(n) ? undefined : Math.round(n * 1000) / 1000)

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
/** How long a committed row shows its action's colour before it leaves the list and those below close the gap. */
const LEAVE_MS = 140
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
 * button is all there on that side (`openedAt` finite): a click mid-swipe (a Magic Mouse pressed while the row still
 * slides open) lands on Trash by chance, not by choice. Flag commits from any open button.
 *
 * All there, not still: a row let go past the button sways back to it for half a second (OPEN_STIFFNESS, DAMPING),
 * the last of it a px or two, which looks at rest. Waiting for the spring to settle dropped a press made then, as the
 * row looked open and still (#465). The label is held at the row's edge (mail.css), so the sway never moves it.
 */
export const clickCommits = (removes: boolean, phase: string, open: number, openedAt: number, dir: number) =>
  phase === 'open' && (!removes || (open === dir && Number.isFinite(openedAt)))

export function SwipeRow({ leading, trailing, children }: { readonly leading: RowAction; readonly trailing: RowAction; readonly children: ReactNode }) {
  const row = useRef<HTMLDivElement>(null)
  const content = useRef<HTMLDivElement>(null)
  const button = useRef<HTMLButtonElement>(null)
  const [side, setSide] = useState<'leading' | 'trailing' | null>(null)
  const [latched, setLatched] = useState(false)
  const [phase, setPhase] = useState<'rest' | 'moving' | 'open' | 'leaving'>('rest')

  // The live numbers, outside React: position, finger travel, speed (px/s), and the running animation.
  // `leaving`: a removing commit has begun, so a second (a double click on the button) is ignored.
  // `snap`/`snapV`/`snapFrame`: the latch's own spring, 0 (resisting) to 1 (latched), while the fingers are on.
  // `open`: the side whose button the row is heading to or resting on; `openedAt`: when it first showed all of that
  // button (Infinity while it slides open, or the fingers have it), for `clickCommits`.
  const live = useRef({ open: 0, openedAt: 0, x: 0, raw: 0, v: 0, at: 0, frame: 0, latched: false, leaving: false, side: null as 'leading' | 'trailing' | null, snap: 0, snapV: 0, snapFrame: 0, target: 0, chaseFrame: 0, reach: 0, reachAt: 0 })
  const wheel = useRef<number>(0)
  // The frame the wheel's end waits for (`endWheel`), and when this row's last wheel step came, on the wheel's clock.
  const wheelEnd = useRef<number>(0)
  const wheelAt = useRef(-Infinity)
  // This swipe's sideways steps, and whether its glide is being swallowed until the wheel goes quiet.
  const steps = useRef<number[]>([])
  // Whether this swipe began with the row not open (`fromRest`), and is a brush of the mouse's surface so far (BRUSH_MS).
  const fromRest = useRef(false)
  const brush = useRef(false)
  const gliding = useRef(false)
  const touch = useRef<{ x: number; y: number; raw: number; id: number; decided: boolean } | null>(null)

  /**
   * The row's width, px: read as the row starts to move (`measure`) and kept, and kept up to date on a resize. Read each
   * frame, after that frame's writes, it had the browser work out the page's styles and layout in the middle of the
   * script: 32 to 34 ms a stroke of capture 1 played into the app with the CPU slowed 4 times, the most of any one call
   * (#506). A resize (the window, the list's pane) says the new width after layout (ResizeObserver), at no cost.
   */
  const measured = useRef(0)
  const sized = useRef<ResizeObserver | null>(null)
  const measure = () => {
    const el = row.current
    if (!el) return
    measured.current = el.getBoundingClientRect().width
    if (sized.current || typeof ResizeObserver !== 'function') return
    sized.current = new ResizeObserver(entries => {
      const e = entries.at(-1)
      if (e) measured.current = e.borderBoxSize?.[0]?.inlineSize ?? e.contentRect.width
    })
    sized.current.observe(el)
  }
  const width = () => {
    if (!measured.current) measure()
    return measured.current || 400
  }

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
    // The button is open once the row shows all of it (`clickCommits`): at once if let go at or past it.
    const opened = (x: number) => {
      if (l.open !== 0 && l.openedAt === Infinity && x * l.open >= OPEN - 0.5) l.openedAt = performance.now()
    }
    const settled = () => {
      opened(to)
      done?.()
    }
    opened(l.x)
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
      opened(x)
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
    // The fingers have it again: its button is no longer open to a press until the row is let go (`springTo`).
    l.openedAt = Infinity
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
   * Where a wheel swipe's chase has got to by `t` on the wheel's clock (`reach`, finger travel): as `chase` draws it, but
   * by the wheel events' own times, not by frames, which a busy page draws few of (#497: a swipe whose fingers went
   * 678 px let go with the row still drawn at 0, and closed). What the row is let go at decides by this.
   */
  const reachBy = (t: number) => {
    const l = live.current
    for (let left = Math.max(0, t - l.reachAt); left > 0 && l.reach !== l.target; left -= 8) {
      const most = (chaseLimit(l.reach) * Math.min(8, left)) / 1000
      l.reach += Math.max(-most, Math.min(most, l.target - l.reach))
    }
    l.reachAt = Math.max(l.reachAt, t)
    return l.reach
  }

  /**
   * A wheel swipe: the fingers are at `target`, and the row chases them at chaseLimit at most. Where the chase
   * has got to is what counts, so a flick that the row hasn't caught up with when the fingers stop ends where it is
   * seen, on a page that draws every frame (on one that doesn't, where it would have been: `reachBy`).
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

  /**
   * `byWheel`: what is left of the wheel's gesture is spent, so it acts on no row again (#220); `made`, when on the
   * wheel's clock (`spend`).
   */
  const commit = (action: RowAction, direction: 1 | -1, byWheel = false, made?: number) => {
    const l = live.current
    if (swipeLog) record({ k: 'commit', t: round(performance.now()), row: rowNo(row.current), dir: direction, action: action.removes ? 'removes' : 'stays', byWheel, ignored: l.leaving })
    if (l.leaving) return
    // A row drawn left (trailing) went with steps across of the other sign.
    if (byWheel) {
      spend(gesture, -direction, made)
      // Done with this swipe's wheel: a glide it let go of must not swallow a new swipe on this row (one that stays).
      window.clearTimeout(wheel.current)
      cancelAnimationFrame(wheelEnd.current)
      wheel.current = 0
      gliding.current = false
    }
    if (!action.removes) {
      action.run()
      setPhase('rest')
      springTo(0)
      return
    }
    l.leaving = true
    setPhase('leaving')
    // Off the edge at no less than a brisk pace, then out of the list, which closes the gap as for any row that leaves.
    l.v = direction * Math.max(Math.abs(l.v), 1400)
    let left = false
    const leave = () => {
      if (left) return
      left = true
      stop()
      action.run()
      // Still in the list after all: a row as before. One that left is gone before this draws a frame.
      l.leaving = false
      l.v = 0
      setPhase('rest')
      springTo(0)
    }
    springTo(direction * width() * 1.05, leave, LEAVE_DAMPING)
    // The spring eases into the edge; the row is out of sight well before it settles. The red behind it is only the
    // action's confirmation: a glimpse, then the rows below slide over it.
    window.setTimeout(leave, LEAVE_MS)
  }

  // The click a touch swipe ends in is not a choice of the row (Apple Mail selects nothing on a swipe).
  const swiped = useRef(false)

  /** `brush`: a wheel swipe that was only a brush of the mouse's surface (BRUSH_MS), which opens nothing. */
  const release = (byWheel = false, made?: number, brush = false) => {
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
    // A wheel's swipe, where its chase got to by the wheel's clock (`reachBy`); else where it is drawn.
    const shown = made === undefined ? l.x : Math.max(-width(), Math.min(width(), resist(reachBy(made))))
    l.target = l.raw
    const toward = (fingers || l.x) < 0 ? -1 : 1
    if (l.latched || Math.abs(fingers) >= latchTravel(width())) commit(toward < 0 ? trailing : leading, toward, byWheel, made)
    else if (!brush && Math.abs(shown) >= OPEN * 0.6) {
      setPhase('open')
      l.v = Math.max(-MAX_CARRY, Math.min(MAX_CARRY, l.v * CARRY))
      springTo(Math.sign(shown) * OPEN)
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
    /**
     * The wheel went quiet on this row (WHEEL_END_MS since its last step, on the wheel's clock): the fingers let go
     * where they were. The timer alone can't tell: on a busy page a wheel event waits for a frame, while timers don't,
     * so the timer ran with the next step, 8 ms after the last, still waiting (capture 55: it waited 120 ms or more), and
     * the swipe was let go under moving fingers. So the end waits for the next frame, whose input comes first: a step
     * that came in time goes on with the swipe, and one stamped after the time ends it first (`onWheel`).
     * A window that draws no frames (hidden, minimised) ends it FRAME_WAIT_MS later; whichever comes first ends it once.
     */
    const endWheel = () => {
      window.clearTimeout(wheel.current)
      cancelAnimationFrame(wheelEnd.current)
      wheel.current = 0
      wheelEnd.current = 0
      steps.current = []
      // A glide let the row go already: not as a brush.
      const brushOnly = brush.current && !gliding.current
      brush.current = false
      if (swipeLog) record({ k: 'end', t: round(performance.now()), row: rowNo(row.current), x: round(live.current.x), fingers: round(live.current.target), latched: live.current.latched, gliding: gliding.current, ...(brushOnly && { brush: true }) })
      if (gliding.current) gliding.current = false
      else release(true, wheelAt.current + WHEEL_END_MS, brushOnly)
    }
    /** One wheel step; what it did, for the swipe log. */
    const onWheel = (e: WheelEvent): string => {
      if (e.ctrlKey || e.shiftKey) return 'modifier key'
      // This row's swipe ended before this step came (it waited for a frame): it ends first, as it would have.
      if (wheel.current && e.timeStamp - wheelAt.current > WHEEL_END_MS) endWheel()
      const unit = e.deltaMode === 1 ? LINE_PX : e.deltaMode === 2 ? width() : 1
      // Undecided before this step, spent (a step that starts a new swipe decides it afresh), or not yet any row's (all
      // of it so far is this row's to take up).
      const before = gesture.spent || !gesture.row ? null : gesture.axis
      // A row leaving is no row to begin on: a fast swipe after the one that sent it away goes to the row after it.
      const axis = lockAxis(gesture, wheelStep(e.deltaX, unit), e.deltaY * unit, e.timeStamp, live.current.leaving ? null : row.current, e.deltaX * unit)
      // A scroll scrolls; an undecided step moves nothing yet; only the row the swipe began on swipes.
      if (axis !== 'x') return axis === 'y' ? 'scroll' : 'undecided'
      if (gesture.row !== row.current) return "another row's"
      const swiping = wheel.current !== 0
      e.preventDefault()
      // What is left of the swipe that sent the row away, the row still here: not another.
      if (gesture.spent) return 'spent'
      window.clearTimeout(wheel.current)
      cancelAnimationFrame(wheelEnd.current)
      wheelEnd.current = 0
      wheelAt.current = Math.max(wheelAt.current, e.timeStamp)
      wheel.current = window.setTimeout(() => {
        wheelEnd.current = requestAnimationFrame(endWheel)
        wheel.current = window.setTimeout(endWheel, FRAME_WAIT_MS)
      }, WHEEL_END_MS)
      // The glide after the fingers lift moves nothing; the row was let go when it began.
      if (gliding.current) return 'glide'
      if (live.current.leaving) return 'leaving'
      // Deciding: the travel across so far counts, not just this step.
      const dx = before === 'x' ? wheelStep(e.deltaX, unit) : gesture.dx
      if (!swiping) {
        measure()
        live.current.raw = live.current.target = live.current.reach = unresist(live.current.x)
        live.current.reachAt = e.timeStamp
        steps.current = []
        // At rest or on its way there (a spring back has a long tail: still 3 px out 400 ms after a brush): not open.
        fromRest.current = live.current.open === 0
      }
      brush.current = fromRest.current && brushed(gesture)
      steps.current.push(dx)
      // A mouse whose glide is smooth: a notch is fingers, never its glide.
      if (!(gesture.notched && gesture.smooth && isNotch(e.deltaX * unit)) && isGlide(steps.current)) {
        gliding.current = true
        release(true, e.timeStamp)
        return 'glide: let go'
      }
      setPhase('moving')
      // Until this step the chase went after where the fingers were at the last.
      reachBy(e.timeStamp)
      chase(live.current.target - dx)
      return 'moves'
    }
    onWheelRef.current = (e: WheelEvent) => {
      if (!swipeLog) return void onWheel(e)
      again = null
      const did = onWheel(e)
      const el = row.current
      // Where the row is in the list (the pointer's place, as rows leave and slide up), and the gesture's own row.
      record({ k: 'wheel', t: round(e.timeStamp), dx: e.deltaX, dy: e.deltaY, mode: e.deltaMode, row: rowNo(el), pos: el ? [...document.querySelectorAll('.swipe')].indexOf(el) : null, w: Math.round(width()), axis: gesture.axis, gestureRow: rowNo(gesture.row), ownRow: gesture.row === el, n: gesture.n, spent: gesture.spent !== null, again, x: round(live.current.x), fingers: round(live.current.target), latched: live.current.latched, did })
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
      cancelAnimationFrame(wheelEnd.current)
      sized.current?.disconnect()
      sized.current = null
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
      measure()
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
            const l = live.current
            if (clickCommits(action.removes, phase, l.open, l.openedAt, dir)) commit(action, dir)
            // A press that does nothing, for the log: a commit is recorded by `commit`.
            else if (swipeLog) record({ k: 'press', t: round(performance.now()), row: rowNo(row.current), dir, action: action.removes ? 'removes' : 'stays', phase, open: l.open, opened: Number.isFinite(l.openedAt), x: round(l.x) })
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
