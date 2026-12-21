/*
 * The banner over a meeting invitation (#227): what, when (in the reader's own zone, and the event's when its clock
 * differs), where or its link, who organised it, and Accept, Maybe and Decline, the answer given shown pressed. A
 * press puts the answer in the Outbox (invites.ts): it waits there for Undo, then goes to the organiser; nothing is
 * sent without one. Mail has no calendar of its own, so nothing is added anywhere here: the organiser's calendar
 * takes the answer, and Google adds the event to a Google account's calendar once it is answered.
 */
import { Button } from '@liberation-data/desk/react'
import type { Message } from './data'
import { Icon } from './icons'
import { ANSWERS, answerInvite, answerOf, inviteWhen, pendingAnswer, useInvite } from './invites'
import type { Invite } from './invites'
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

export function InviteBanner({ m, invite, items }: { readonly m: Message; readonly invite: Invite; readonly items: readonly Queued[] }) {
  const pending = pendingAnswer(items, m.id, invite.event)
  const { here, there } = inviteWhen(invite)
  const title = invite.summary ?? '(no title)'
  const said = answerWords(invite, pending)
  const titleId = `invite-${m.id}-title`
  const where = invite.location && invite.location !== invite.link ? invite.location.split('\n').join(', ') : null
  return (
    <section className={invite.cancelled ? 'invite cancelled' : 'invite'} aria-labelledby={titleId}>
      <Icon name="calendar" size={20} className="invite-icon" />
      <div className="invite-main">
        <p className="invite-kind">{invite.cancelled ? 'Cancelled' : invite.recurring ? 'Invitation to a repeating event' : 'Invitation'}</p>
        <h2 id={titleId} className="invite-title">{title}</h2>
        <p className="invite-when">
          {here}
          {there && <span className="invite-there">{there}</span>}
        </p>
        {where && <p className="invite-where">{where}</p>}
        {invite.link && (
          <p className="invite-where">
            <a href={invite.link} target="_blank" rel="noopener noreferrer nofollow">{meetingName(invite.link)}</a>
          </p>
        )}
        {invite.organizer && (
          <p className="invite-who">
            Organised by {invite.organizer.name ?? invite.organizer.email}
            {invite.guests > 1 && ` · ${invite.guests} guests`}
          </p>
        )}
      </div>
      {!invite.cancelled && (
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
  if (host === 'meet.google.com') return 'Join with Google Meet'
  if (host.endsWith('zoom.us')) return 'Join with Zoom'
  if (host === 'teams.microsoft.com' || host === 'teams.live.com') return 'Join with Microsoft Teams'
  if (host.endsWith('webex.com')) return 'Join with Webex'
  return `Join at ${host || 'the meeting link'}`
}

/** The banner, over a message that carries an invitation Mail can read; nothing over any other. */
export function MessageInvite({ m }: { readonly m: Message }) {
  const invite = useInvite(m)
  const items = useOutbox()
  return invite ? <InviteBanner m={m} invite={invite} items={items} /> : null
}
