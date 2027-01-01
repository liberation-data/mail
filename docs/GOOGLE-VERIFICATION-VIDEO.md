# Google verification demo video: script

The video Google's reviewers watch for Liberation Mail's OAuth verification ([GOOGLE-VERIFICATION.md](GOOGLE-VERIFICATION.md),
issue #40). What Google asks of it ([verification requirements](https://support.google.com/cloud/answer/13464321),
[restricted scope verification](https://developers.google.com/identity/protocols/oauth2/production-readiness/restricted-scope-verification)):

- the whole OAuth flow, from the app to Google's consent screen and back, with **the browser's address bar showing the
  app's OAuth `client_id`**;
- the complete consent screen, showing the app name and **exactly the scopes submitted**, with the language at the
  bottom left set to **English**;
- the same app as submitted (name, logo);
- each feature that uses each scope, shown in the app;
- one video, on YouTube, **Unlisted**.

## Rules for the recording

- **Use test Google accounts only**: two Gmail accounts made for this, filled with made-up mail and made-up contacts.
  Never the maintainer's own mail, contacts or any real person's address. Nothing real may be on screen.
- Record a **release build** that carries the submitted client (not a development build with a client of one's own),
  freshly installed, with no accounts signed in. The client ID in the address bar must be the submitted one.
- The app is published (In production) before anything else (#738). Until it is verified, Google shows its
  "Google hasn't verified this app" warning before the consent screen; going on past it is part of the flow on screen,
  and expected for an app awaiting verification. Keep both test accounts listed under Audience › Test users as well.
- A clean desktop: close everything else, turn off notifications, hide bookmarks and other browser profiles.
- Narrate or caption each step in English, as in the Say column. Pause two or three seconds on each consent screen and on
  each result in Gmail, so a reviewer can read it. Gmail on the web in a second browser window shows each change landing.
- About 8–10 minutes. If a step goes wrong, record it again rather than cut mid-step: reviewers look for continuity in the
  consent flow.

## Before recording

In test account A (the one signed in to Mail):

- a two- or three-message conversation, one message with an attachment (a PDF);
- a newsletter in Promotions and a notification in Updates;
- one HTML message with a picture from the web;
- a long conversation: four or five messages between A and B, together well over 400 words of their own (made-up
  plans for a meeting, say), for the summary;
- three or four Google contacts with made-up names, organisations, addresses and photos, one of them not in any mail
  and one who has written to A.

Test account B: a second Gmail account to reply from and to invite, also signed in to Mail later in the video (for
steps 17 and 18).

On the computer: Fornax4j installed (https://fornax4j.org/) and running, with the model for summaries downloaded
(Settings › On-device AI), and Summarise long conversations never set. Mail's first-run
screen then shows it on, as this computer can run the model: step 4 turns it off, so that step 23 can turn it on. Mail asks no Google scope for it, but reviewers
check every use of the data, so the video shows it.

## Script

### Part 1: signing in (gmail.modify)

| # | Show | Say |
|---|------|-----|
| 1 | Liberation Mail's first window; **Sign in with Google** | "This is Liberation Mail, an open-source desktop mail app. I'm signing in with a test Google account." |
| 2 | The browser opening Google's account chooser. **Zoom or point to the address bar: `client_id=` is visible**; choose test account A | "Google's own sign-in page, in the browser. The address shows Liberation Mail's OAuth client ID." |
| 3 | The consent screen: **Liberation Mail**, its logo, and the one Gmail permission (Google's wording for gmail.modify); language English. Pause, then **Continue/Allow** | "Mail asks for one permission at sign-in: gmail.modify, to read, send and organise this account's mail. It does not ask for permission to delete mail for good. Contacts come later, only if I turn them on." |
| 4 | The browser tab saying the sign-in finished; **What Mail does by default**, where Summarise long conversations shows on: turn it off, then **Continue**; Liberation Mail filling with the mailbox | "Mail shows what it does by default. This computer can run the model for summaries, so they are offered on, and nothing is kept until I continue. I'll turn them off for now, and show them later. Mail now copies the mailbox to this computer: the message list, labels and history. The mail stays on this computer; there is no Liberation Mail server." |

### Part 2: using gmail.modify

| # | Show | Say |
|---|------|-----|
| 5 | Open the conversation with the attachment; open the PDF | "Reading a conversation and its attachment, fetched from Gmail." |
| 6 | Search for a word in that conversation; the result | "Search runs on the copy on this computer." |
| 7 | Reply in the conversation; while typing, show **Drafts** in Gmail on the web holding the draft | "As I write, Mail keeps the draft in my Gmail Drafts, so it shows on my other devices." |
| 8 | Send the reply; Gmail on the web: the reply in the same thread, the draft gone | "Sent with Gmail. Gmail removed the draft." |
| 9 | Start a new message to test account B, type a line, then **Discard**; Gmail's Drafts: it's gone | "Discarding removes Mail's draft from Gmail. That draft is the only thing Mail ever deletes." |
| 10 | Mark a conversation unread, then read; the same in Gmail | "Read and unread go back to Gmail." |
| 11 | Flag a message; the star in Gmail; Unflag | "Flags are Gmail's stars." |
| 12 | Archive a conversation; Gmail: out of the Inbox; Move to Inbox | "Archive and Inbox, the same in Gmail." |
| 13 | Move to Trash; Gmail's Trash shows it; Undo, and it's back | "Trash, and back. Mail never deletes mail for good." |
| 14 | **Quiet**: the newsletter there; Move to Inbox; Gmail shows it in Primary; Undo | "Quiet uses Gmail's own Promotions and Updates tabs." |
| 15 | Move one message to a new conversation; mark the new conversation unread; in Gmail only those messages changed | "Splitting a conversation changes only the messages it holds." |
| 16 | **Message › New invitation**: a made-up meeting, test account B as the guest; Send; Gmail's Sent holds it | "Meeting invitations are sent with Gmail too. Mail uses no Calendar permission: Gmail puts invitations in Google Calendar itself." |
| 17 | In Gmail on the web as test account B: the invitation with Gmail's own buttons; Accept. Back in Mail as A, the answer arrives and the invitation counts it | "Mail reads the calendar part of the reply to count who is coming." |
| 18 | Add test account B to Mail (sign-in as in steps 1–3, quickly); reply from B into a conversation A is in, copying a plus address of B (someone else must be on the reply); it arrives read in A. Settings › Accounts › **Mark my own replies from my other accounts as read** | "The one change Mail makes without a click: your own reply arrives read in your other account. Here is the switch to turn it off." |

Note, 2027-01-01: the submitted video's narration differs from this script. On deleting, it says: 'Drafts are the only
thing Mail ever deletes for good.'

### Part 3: contacts (contacts.readonly)

| # | Show | Say |
|---|------|-----|
| 19 | Settings › Accounts, test account A: **Suggest people from this account's contacts**, off; read its description; turn it on | "Mail can suggest people from Google contacts. It's off until I turn it on, and only then does it ask Google." |
| 20 | The browser: Google's page again; **the address bar with `client_id`**; the consent screen now listing **both** permissions (Gmail, and see your contacts); pause; Allow | "Google lets a desktop app ask again, not add a permission, so the consent screen shows the contacts permission, read only, beside the Gmail one." |
| 21 | Back in Mail: the switch on; a new message; type the first letters of the contact who is in no mail; Mail suggests them, with their photo. Then the message list: the contact who wrote to A has their photo beside their mail | "Names, organisations, email addresses and photos from my contacts, kept on this computer: suggested as I type, and shown beside their mail. Mail never changes my contacts." |
| 22 | Turn the switch off; the suggestion and the photo are gone | "Turning it off deletes the copy here, photos included." |

### Part 4: summaries, on this computer

| # | Show | Say |
|---|------|-----|
| 23 | Settings › On-device AI: Fornax4j running, the model's name; **Summarise long conversations**, off; read its description; turn it on | "One feature uses a language model: summaries of long conversations. I left it off at first run, so it's off until I turn it on, and the model runs on this computer, in Fornax4j. My mail isn't sent anywhere." |
| 24 | Open the long conversation; its summary at the top, naming the model that wrote it. Turn the switch off; the summary is gone | "The summary is written here, from the copy on this computer, and kept here. No cloud model is involved. Turning it off deletes the summaries." |

### Part 5: other settings, and signing out

| # | Show | Say |
|---|------|-----|
| 25 | The HTML message: pictures held back; **Load images** | "Pictures from the web wait for me, since loading them tells the sender I opened it." |
| 26 | Settings › Privacy › **Look up sender pictures** and **Ask Gravatar and DuckDuckGo for pictures**, which is off; Settings › Updates › **Check for new versions every day** | "Mail looks up senders' domains for verified logos, and I can turn that off. It asks Gravatar and DuckDuckGo for more pictures only if I turn that on: Gravatar gets a hash of the sender's address, DuckDuckGo the sender's domain. And once a day it checks for a new version." |
| 27 | Settings › Accounts › test account A › **Sign out**; its mail gone; then Google Account › Security › Your connections to third-party apps: Liberation Mail no longer listed | "Signing out deletes this account's mail, contacts and summaries from the computer and ends Mail's access at Google." |

## After recording

- Upload to YouTube as **Unlisted**; title "Liberation Mail: Google OAuth verification demo".
- Watch it once through: the client ID is readable in steps 2 and 20, both consent screens are whole and in English, and
  nothing of a real account shows.
- Put the link in the Verification Center submission.
- If Mail starts asking for another scope, or uses these for something new, record the affected part again and update
  this script.
