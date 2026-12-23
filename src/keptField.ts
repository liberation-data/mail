/*
 * A field in Settings that saves itself (HIG: no Save button), as it is left or on Return. React says nothing of a
 * field that goes with the focus in it, so what was typed is saved as the field goes too: Settings closed or another
 * page of it opened from the keyboard, and Mail quitting (app.tsx asks for `saveFields` before the service stops, #318).
 */
import { useEffect, useRef, useState } from 'react'
import { useToast } from '@liberation-data/desk/react'

/** Each field shown: saves what was typed in it and isn't saved yet, if anything is. */
const shown = new Set<() => void>()
/** Each save not yet answered, its field shown or gone. */
const going = new Set<Promise<void>>()

/** Saves every field as it is, before the page goes: done once every save has been answered, those going already too. */
export const saveFields = async (): Promise<void> => {
  shown.forEach(save => save())
  await Promise.all(going)
}

/** Saves a field: see [useKeptField]. */
type Save = (again: boolean) => Promise<string | null> | string | null

/**
 * A field kept by [save], which gives what went wrong in words, or null (at once when nothing is sent: unchanged, or
 * not one to save), and saves nothing that hasn't changed. Its `again`: an earlier save is still going, so what is kept
 * isn't known, and it saves even what looks unchanged. Spread `field` on it, and call `typed` as it changes. `error` is
 * for beside the field; once that is gone, it is said in a toast after [unsaved] ("Your name wasn’t saved."), unless
 * what it was for has gone too ([moot]: signed out of).
 */
export function useKeptField(save: Save, unsaved: string, moot: () => boolean = () => false) {
  const [error, setError] = useState<string | null>(null)
  const toast = useToast()
  /** Something in it is still to be saved: typed since the last save, or that save went wrong. */
  const changed = useRef(false)
  const here = useRef(true)
  /** This field's saves not yet answered, and the last one's number: only how that one went is said. */
  const unanswered = useRef(0)
  const last = useRef(0)
  const tell = (turn: number, wrong: string | null) => {
    if (turn !== last.current) return
    if (here.current) {
      setError(wrong)
      // Still to be saved, so it is tried once more as the field goes: a press on Close leaves the field first, and what
      // went wrong would be beside it for only a moment.
      if (wrong) changed.current = true
    } else if (wrong && !moot()) toast.show({ message: `${unsaved} ${wrong} Try again in Settings.`, tone: 'bad' })
  }
  const keep = (save: Save) => {
    const turn = ++last.current
    const sent = save(unanswered.current > 0)
    // Nothing to save as it was last drawn, which may be before what is being typed: asked again as it goes. (In
    // development React runs a new field's effects twice, the leaving too, and that may come with the first letter.)
    if (sent === null) return tell(turn, sent)
    changed.current = false
    if (typeof sent === 'string') return tell(turn, sent)
    unanswered.current++
    const saving = sent.then(wrong => {
      unanswered.current--
      going.delete(saving)
      tell(turn, wrong)
    })
    going.add(saving)
  }
  const commit = () => {
    // Return, then left: the save going has all that was typed.
    if (!unanswered.current || changed.current) keep(save)
  }
  // The last one drawn: it holds what the field says now.
  const latest = useRef(commit)
  useEffect(() => void (latest.current = commit))
  useEffect(() => {
    here.current = true
    const left = () => {
      if (changed.current) latest.current()
    }
    shown.add(left)
    return () => {
      here.current = false
      shown.delete(left)
      left()
    }
  }, [])
  return {
    error,
    setError,
    /** Saves the field another way than by typing in it (a switch that fills or clears it), as one of its own saves. */
    keep,
    typed: () => void (changed.current = true),
    field: {
      onBlur: commit,
      onKeyDown: (e: { readonly key: string }) => {
        if (e.key === 'Enter') commit()
      },
    },
  }
}
