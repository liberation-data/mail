import { createFx } from '@liberation-data/desk/fx'
// Files of their own, never data: URLs in the script: the app's content security policy plays only its own files.
import newMail from './assets/new-mail.mp3?no-inline'
import sent from './assets/sent.mp3?no-inline'

/*
 * A sound for new mail and one for sent mail. The service says when mail has just arrived (source.ts's connectEvents),
 * Compose when Send is pressed (others.tsx), though files are still on their way, and the Outbox Send again (app.tsx). Both play with the window hidden; the system's volume and mute apply by
 * themselves, and new mail's is held back while the system's Do Not Disturb is on, where the desktop app can tell (#87).
 */

/**
 * The switch in Settings, kept on this computer: Desk's, for its SoundsToggle. Only its mute is used, not its `play`,
 * which plays nothing until the window has been pressed and keeps the audio device open from then on.
 */
export const sounds = createFx({ storageKey: 'mail.sounds-muted' })

export type Sound = 'newMail' | 'sent'
const FILES: Record<Sound, string> = { newMail, sent }
/** How loud each plays, of the file's own level. The sent one comes as Send is pressed, so it is soft: about 13 dB down (#231). */
const VOLUME: Record<Sound, number> = { newMail: 1, sent: 0.22 }

/**
 * How soon (ms) the same sound may play again: mail reaching two accounts seconds apart, or several messages going at
 * once, is one sound.
 */
export const SOUND_GAP: Record<Sound, number> = { newMail: 10_000, sent: 3_000 }
const played: Partial<Record<Sound, number>> = {}

/** Sounds are on, and this one's last isn't just before. */
function due(sound: Sound): boolean {
  const since = Date.now() - (played[sound] ?? -Infinity)
  // A clock set back since (since < 0) holds nothing up.
  return !sounds.muted() && !(since >= 0 && since < SOUND_GAP[sound])
}

/** The desktop app's: whether the system's Do Not Disturb is on (electron/do-not-disturb.cjs). */
interface Native {
  doNotDisturb?: () => Promise<boolean>
}

/**
 * Plays a sound, when they are on, and not just after the last. New mail's isn't played, then or later, while the
 * system's Do Not Disturb is on; sent mail's is, as it answers what the person did.
 */
export function playSound(sound: Sound): void {
  if (!due(sound)) return
  const native = (globalThis as { mailNative?: Native }).mailNative
  if (sound !== 'newMail' || !native?.doNotDisturb) return play(sound)
  // Due still, once answered: more mail may have come and had its sound meanwhile.
  const unlessOn = (on: boolean) => {
    if (!on && due(sound)) play(sound)
  }
  native.doNotDisturb().then(unlessOn, () => unlessOn(false))
}

/** One that can't play (no audio device) is silent. */
function play(sound: Sound): void {
  played[sound] = Date.now()
  try {
    const audio = new Audio(FILES[sound])
    audio.volume = VOLUME[sound]
    void Promise.resolve(audio.play()).catch(() => {})
  } catch {
    // No audio here: nothing to hear, and nothing to say.
  }
}
