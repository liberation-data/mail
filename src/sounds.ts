import { createFx } from '@liberation-data/desk/fx'
// Files of their own, never data: URLs in the script: the app's content security policy plays only its own files.
import newMail from './assets/new-mail.mp3?no-inline'
import sent from './assets/sent.mp3?no-inline'

/*
 * A sound for new mail and one for sent mail. The service says when mail has just arrived (source.ts's connectEvents), the
 * Outbox when a message has gone (app.tsx). Both play with the window hidden; the system's volume and mute apply by
 * themselves.
 */

/**
 * The switch in Settings, kept on this computer: Desk's, for its SoundsToggle. Only its mute is used, not its `play`,
 * which plays nothing until the window has been pressed and keeps the audio device open from then on.
 */
export const sounds = createFx({ storageKey: 'mail.sounds-muted' })

export type Sound = 'newMail' | 'sent'
const FILES: Record<Sound, string> = { newMail, sent }

/**
 * How soon (ms) the same sound may play again: mail reaching two accounts seconds apart, or several messages going at
 * once, is one sound.
 */
export const SOUND_GAP: Record<Sound, number> = { newMail: 10_000, sent: 3_000 }
const played: Partial<Record<Sound, number>> = {}

/** Plays a sound, when they are on, and not just after the last. One that can't play (no audio device) is silent. */
export function playSound(sound: Sound): void {
  const now = Date.now()
  const since = now - (played[sound] ?? -Infinity)
  // A clock set back since (since < 0) holds nothing up.
  if (sounds.muted() || (since >= 0 && since < SOUND_GAP[sound])) return
  played[sound] = now
  try {
    void Promise.resolve(new Audio(FILES[sound]).play()).catch(() => {})
  } catch {
    // No audio here: nothing to hear, and nothing to say.
  }
}
