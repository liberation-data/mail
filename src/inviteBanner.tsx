/*
 * The banner over a meeting invitation (#227): what, when (in the reader's own zone, and the event's when its clock
 * differs), where or its link, who organised it, and Accept, Maybe and Decline, the answer given shown pressed. A
 * press puts the answer in the Outbox (invites.ts): it waits there for Undo, then goes to the organiser; nothing is
 * sent without one. Mail has no calendar of its own: the organiser's calendar takes the answer; Google and Microsoft
 * put the event in their own calendar for their accounts; for any other, once a yes or maybe has gone, the desktop
 * app hands the event to the person's calendar app, which asks them (#289, invites.ts handOverAnswer), and the banner
 * offers Add to calendar again. A cancellation of an event handed over says to remove it there.
 *
 * An invitation sent from Mail (#238) shows, on its copy in Sent, who has answered what and who hasn't, how it repeats
 * (#242), an answer for one date alone under its guest's, and Add to
 * calendar (the desktop app's: the person's calendar app is handed the event, and asks them). A guest's reply to it
 * shows one line: who answered what, no buttons. Replies are counted by the service as they arrive (#244); one passed on
 * to someone else (a delegate) isn't counted, and its banner says so. Change… opens it in New invitation's window as it
 * is, and Cancel event puts its cancellation in the Outbox, where it waits for Undo (#241); while either is in the Outbox
 * both are held. Once cancelled, every copy of it says so. On a repeating one either asks first: all its dates, or one (#567), or
 * one and all after it (#617, #618).
 */
import { useState } from 'react'
import { Button, PopUpButton, RadioGroup, Sheet, useToast } from '@liberation-data/desk/react'
import type { Message } from './data'
import { Icon } from './icons'
import { ADD_TO_CALENDAR_HELP, addToCalendar, ANSWERS, answerInvite, answerOf, answersLine, CANCELLED_IN_CALENDAR, canAddToCalendar, cancelEvent, changeable, changeInvite, changeWords, dateSaid, datesOf, datesSaid, guestSays, inviteRepeats, inviteWhen, notTold, notToldWords, ownDates, pendingAnswer, pendingChange, replyNote, replyWords, useInvite, splitWords } from './invites'
import type { GuestAnswer, Invite } from './invites'
import { useOutbox } from './outbox'
import type { Queued } from './outbox'

/** What the banner says of this person's answer: the one in the Outbox first, then the one given. */
export function answerWords(invite: Invite, pending: Queued | undefined): string | null {
  const going = pending?.message.invite?.answer
  if (pending && going) {
    const what = answerOf(going).subject
    switch (pending.state.k) {
      case 'waiting':
      case 'sending':
        return `Sending your answer: ${what}`
      case 'held':
        return `Your answer (${what}) waits in the Outbox`
      case 'failed':
        return pending.state.uncertain ? `Your answer (${what}) may have been sent. See the Outbox.` : `Your answer (${what}) wasn’t sent. See the Outbox.`
    }
  }
  if (invite.cancelled) return null
  return invite.answer ? answerOf(invite.answer).said : invite.answerable ? 'You haven’t answered yet' : null
}

/** Add to calendar beside a yes or maybe that went from Mail (#289), in the desktop app: again, or after it failed. Not while another answer waits. */
export const answeredYes = (invite: Invite, pending: Queued | undefined, can: boolean = canAddToCalendar()): boolean =>
  can && !pending && Boolean(invite.handedOver) && (invite.answer === 'accepted' || invite.answer === 'tentative')

/** A guest's reply to an event sent from Mail: who answered what, in a line. */
export function ReplyBanner({ m, invite }: { readonly m: Message; readonly invite: Invite }) {
  const titleId = `invite-${m.id}-title`
  const note = replyNote(invite)
  const dates = invite.reply ? datesSaid(invite.reply) : null
  return (
    <section className="invite reply" aria-labelledby={titleId}>
      <Icon name="calendar" size={20} className="invite-icon" />
      <div className="invite-main">
        <p className="invite-kind">Answer to your invitation</p>
        <p id={titleId} className="invite-reply">{replyWords(invite)}</p>
        {dates && <p className="invite-reply-dates">{dates}</p>}
        {note && <p className="invite-why">{note}</p>}
      </div>
    </section>
  )
}

/** Add to calendar, with what it does in words: hands the event to the person's calendar app, which asks them. */
export function AddToCalendar({ event, describedBy }: { readonly event: string; readonly describedBy: string }) {
  const toast = useToast()
  return (
    <Button
      size="small"
      icon={<Icon name="calendar" />}
      aria-describedby={describedBy}
      onClick={() => void addToCalendar(event).then(why => why && toast.show({ message: why, tone: 'bad' }))}
    >
      Add to calendar
    </Button>
  )
}

/** The guests of an event sent from Mail, and each one's answer. */
function GuestList({ guests, label }: { readonly guests: readonly GuestAnswer[]; readonly label: string }) {
  return (
    <>
      <p className="invite-who">{answersLine(guests)}</p>
      <ul className="invite-guests" aria-label={label}>
        {guests.map(g => (
          <li key={g.email} data-answer={g.answer ?? 'none'}>
            <span className="invite-guest">{g.name ?? g.email}</span>
            <span className="invite-guest-answer">{guestSays(g)}</span>
            {g.dates?.length ? <span className="invite-guest-dates">{datesSaid(g)}</span> : null}
          </li>
        ))}
      </ul>
    </>
  )
}

/**
 * Change… and Cancel event on one sent from Mail; on a repeating one each asks first whether it is for all its dates or
 * one (#567; or one and all after it, #617, #618), that one chosen already on the copy of one date's own change. Cancel event says first which guests it can't
 * be sent to, and why, with a way to correct their addresses (#599).
 */
function ChangeButtons({ invite, title, held }: { readonly invite: Invite; readonly title: string; readonly held: boolean }) {
  const dates = datesOf(invite)
  const [asking, setAsking] = useState<'change' | 'cancel' | null>(null)
  // Kept as the sheet goes, so its words don't change on the way out.
  const [verb, setVerb] = useState<'change' | 'cancel'>('change')
  const [which, setWhich] = useState<'all' | 'one' | 'after'>('all')
  const [day, setDay] = useState<string | null>(null)
  const untold = notToldWords(invite)
  const warned = verb === 'cancel' || which === 'after' ? notToldWords(invite, which === 'after', verb) : null
  const press = (what: 'change' | 'cancel') => {
    if (!dates.length && !(what === 'cancel' && untold)) return what === 'change' ? changeInvite(invite) : cancelEvent(invite)
    const own = dates.find(d => d.day === invite.day)
    setWhich(own ? 'one' : 'all')
    // The next to come: one changed on its own may be past.
    setDay((own ?? dates.find(d => Date.parse(d.end) > Date.now()) ?? dates[0])?.day ?? null)
    setVerb(what)
    setAsking(what)
  }
  const go = () => {
    setAsking(null)
    const only = which === 'all' ? undefined : day!
    if (verb === 'change') changeInvite(invite, only, which === 'after')
    else cancelEvent(invite, only, which === 'after')
  }
  return (
    <>
      <div className="invite-buttons" role="group" aria-label={`Your invitation to ${title}`}>
        {/* One at a time: what is in the Outbox goes, or is undone, first. */}
        <Button size="small" disabled={held} onClick={() => press('change')}>Change…</Button>
        <Button size="small" disabled={held} onClick={() => press('cancel')}>{dates.length || untold ? 'Cancel event…' : 'Cancel event'}</Button>
      </div>
      <Sheet
        open={asking !== null}
        onDismiss={() => setAsking(null)}
        title={verb === 'change' ? 'Change which dates?' : dates.length ? 'Cancel which dates?' : notTold(invite).all ? 'No guest can be told' : 'Cancel without telling everyone?'}
        description={warned ?? undefined}
        actions={
          <>
            <Button onClick={() => setAsking(null)}>{verb === 'change' ? 'Cancel' : 'Don’t cancel'}</Button>
            {warned && (
              <Button
                disabled={held}
                onClick={() => {
                  setAsking(null)
                  changeInvite(invite)
                }}
              >
                Change guests…
              </Button>
            )}
            {/* A cancellation goes to everyone: Return doesn't press it (HIG §6). */}
            <Button intent={verb === 'change' ? 'default' : undefined} disabled={held || (warned !== null && (which === 'after' || notTold(invite).all))} onClick={go}>
              {verb === 'change' ? 'Change…' : !dates.length ? 'Cancel event' : which === 'one' ? 'Cancel this date' : which === 'after' ? 'Cancel these dates' : 'Cancel all dates'}
            </Button>
          </>
        }
      >
        <div className="invite-which">
          {dates.length > 0 && (
            <RadioGroup
              label="Which dates"
              labelHidden
              value={which}
              onChange={setWhich}
              options={[
                { value: 'all', label: 'All dates' },
                { value: 'one', label: 'One date', description: 'The others stay as they are.' },
                { value: 'after', label: 'One date and all after it', description: verb === 'cancel' ? 'Those before it stay as they are.' : 'They go out as a new invitation. Those before them stay as they are.' },
              ]}
            />
          )}
          {which !== 'all' && <PopUpButton label={which === 'one' ? 'Date' : 'From'} value={day} onChange={setDay} options={dates.map(d => ({ value: d.day, label: dateSaid(invite, d) }))} />}
        </div>
      </Sheet>
    </>
  )
}

export function InviteBanner({ m, invite, items }: { readonly m: Message; readonly invite: Invite; readonly items: readonly Queued[] }) {
  if (invite.method === 'reply') return <ReplyBanner m={m} invite={invite} />
  const pending = pendingAnswer(items, m.id, invite.event)
  const { here, there } = inviteWhen(invite)
  const repeats = inviteRepeats(invite)
  const own = ownDates(invite)
  const title = invite.summary ?? '(no title)'
  const said = answerWords(invite, pending)
  const change = invite.organised ? pendingChange(items, invite.organised) : undefined
  const titleId = `invite-${m.id}-title`
  const where = invite.location && invite.location !== invite.link ? invite.location.split('\n').join(', ') : null
  return (
    <section className={invite.cancelled ? 'invite cancelled' : 'invite'} aria-labelledby={titleId}>
      <Icon name="calendar" size={20} className="invite-icon" />
      <div className="invite-main">
        <p className="invite-kind">{invite.cancelled ? 'Cancelled' : invite.organised ? (invite.day ? 'One date of your invitation' : 'Your invitation') : invite.recurring ? 'Invitation to a repeating event' : 'Invitation'}</p>
        <h2 id={titleId} className="invite-title">{title}</h2>
        <p className="invite-when">
          {here}
          {there && <span className="invite-there">{there}</span>}
        </p>
        {repeats && <p className="invite-repeats">{repeats}</p>}
        {splitWords(invite).map(words => <p key={words} className="invite-repeats">{words}</p>)}
        {own.length > 0 && (
          <ul className="invite-own-dates" aria-label="Dates changed on their own">
            {own.map(words => <li key={words}>{words}</li>)}
          </ul>
        )}
        {where && <p className="invite-where">{where}</p>}
        {invite.link && (
          <p className="invite-where">
            <a href={invite.link} target="_blank" rel="noopener noreferrer nofollow">{meetingName(invite.link)}</a>
          </p>
        )}
        {invite.guestAnswers ? (
          <GuestList guests={invite.guestAnswers} label={`Guests of ${title}`} />
        ) : invite.organizer && (
          <p className="invite-who">
            Organised by {invite.organizer.name ?? invite.organizer.email}
            {invite.guests > 1 && ` · ${invite.guests} guests`}
          </p>
        )}
      </div>
      {invite.organised && !invite.cancelled && (changeable(invite) || canAddToCalendar()) && (
        <div className="invite-answer">
          {changeable(invite) && <ChangeButtons invite={invite} title={title} held={Boolean(change)} />}
          {change && <p className="invite-said" role="status">{changeWords(change)}</p>}
          {canAddToCalendar() && (
            <div className={changeable(invite) ? 'invite-add' : 'invite-answer'}>
              <AddToCalendar event={invite.organised} describedBy={`${titleId}-add`} />
              <p id={`${titleId}-add`} className="invite-said">{ADD_TO_CALENDAR_HELP}</p>
            </div>
          )}
        </div>
      )}
      {invite.cancelled && (invite.handedOver || invite.organised) && canAddToCalendar() && (
        <div className="invite-answer">
          <p className="invite-why">{CANCELLED_IN_CALENDAR}</p>
        </div>
      )}
      {!invite.cancelled && !invite.organised && (
        <div className="invite-answer">
          {invite.answerable && (
            <div className="invite-buttons" role="group" aria-label={`Answer the invitation to ${title}`}>
              {ANSWERS.map(a => (
                <Button
                  key={a.answer}
                  size="small"
                  aria-pressed={invite.answer === a.answer && !pending}
                  // One answer at a time, for every copy of the event: the one in the Outbox goes, or is undone, first.
                  disabled={Boolean(pending)}
                  onClick={() => answerInvite(m, invite, a.answer)}
                >
                  {a.label}
                </Button>
              ))}
            </div>
          )}
          {said && <p className="invite-said" role="status">{said}</p>}
          {!invite.answerable && invite.why && <p className="invite-why">{invite.why}</p>}
          {answeredYes(invite, pending) && (
            <div className="invite-add">
              <AddToCalendar event={invite.event} describedBy={`${titleId}-add`} />
              <p id={`${titleId}-add`} className="invite-said">{ADD_TO_CALENDAR_HELP}</p>
            </div>
          )}
        </div>
      )}
    </section>
  )
}

/** The link's words: the service it joins, not the address. */
export function meetingName(link: string): string {
  const host = (() => {
    try {
      return new URL(link).hostname.toLowerCase()
    } catch {
      return ''
    }
  })()
  const of = (domain: string) => host === domain || host.endsWith(`.${domain}`)
  if (host === 'meet.google.com') return 'Join with Google Meet'
  if (of('zoom.us')) return 'Join with Zoom'
  if (host === 'teams.microsoft.com' || host === 'teams.live.com') return 'Join with Microsoft Teams'
  if (of('webex.com')) return 'Join with Webex'
  return `Join at ${host || 'the meeting link'}`
}

/** The banner, over a message that carries an invitation Mail can read; nothing over any other. */
export function MessageInvite({ m }: { readonly m: Message }) {
  const invite = useInvite(m)
  const items = useOutbox()
  return invite ? <InviteBanner m={m} invite={invite} items={items} /> : null
}
