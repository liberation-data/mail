# Google verification for Liberation Mail

Liberation Mail asks Google for two scopes. `gmail.modify` is restricted, so the app needs Google's restricted-scope
verification before anyone outside the test users can sign in without the "Google hasn't verified this app" screen, and
before the 100-user cap is lifted (issue #40). This page holds the text to paste into Google Cloud Console, the steps
around it, and the checks behind it. The demo video's script is in [GOOGLE-VERIFICATION-VIDEO.md](GOOGLE-VERIFICATION-VIDEO.md).

Everything this page says about the code was checked against `main` on 2026-12-30 (release 0.1.6). When the code
changes what Mail asks Google for, or what it does with what Google gives it, change this page, the video script and the
privacy policy too.

## Checklist

### In Google Cloud Console (the maintainer), in this order

Google Cloud Console calls this area **Google Auth Platform** (Branding, Audience, Clients, Data Access, Verification
Center); older guides call it the OAuth consent screen.

0. **Publish now, alone (#738)**: Audience › **Publish app** (Testing → In production). It doesn't wait for anything
   below. While the app is in Testing, Google ends every Gmail sign-in after 7 days, so each Google account in Mail has
   to sign in again each week. Published but not yet verified, sign-in still shows the unverified-app screen and the
   100-user cap holds, but sign-ins no longer lapse. Each Google account signs in once more afterwards (tokens from
   Testing keep their 7 days). A week or more later, check that none has had to sign in again (Mail's log says when
   Google withdrew a sign-in: `invalid_grant`). Test users stay listed for the video either way.
1. **APIs**: in APIs & Services › Library, check that the **Gmail API** and the **People API** are both enabled on the
   project. Without the People API, the contacts switch says "Google Contacts isn't set up for this copy of Mail yet".
2. **Domain**: in [Google Search Console](https://search.google.com/search-console), verify `liberation-data.com` (a DNS
   TXT record), signed in with a Google account that is an Owner or Editor of the Cloud project.
3. **Branding**, each field exactly:
   - App name: `Liberation Mail`
   - User support email: the address the privacy policy gives under "Questions"
   - App logo: `docs/google/logo-120.png` (the app's icon, 120×120). A logo adds Google's brand review (a few days)
     alongside the scope review.
   - App home page: `https://liberation-data.com/mail/`
   - App privacy policy link: `https://liberation-data.com/mail/privacy/`
   - App terms of service link: leave empty (there are none)
   - Authorised domains: `liberation-data.com`
   - Developer contact information: the same address as the user support email
4. **Clients**: one OAuth client, type **Desktop app**, named `Liberation Mail desktop`. It is the client in the
   `MAIL_OAUTH_CLIENT_JSON` repository secret that release builds bundle. Delete any leftover web or test clients.
5. **Data Access**: add exactly these two scopes, and no other:
   - `https://www.googleapis.com/auth/gmail.modify`: paste the console text in [section 2](#2-scope-justification-gmailmodify)
   - `https://www.googleapis.com/auth/contacts.readonly`: paste the console text in [section 3](#3-scope-justification-contactsreadonly)

   Check the category the console shows for `contacts.readonly` (expected: sensitive) and note it in the table below.
6. **Audience**: user type **External**, status **In production** (step 0): verification is for apps in production.
   Record the video ([GOOGLE-VERIFICATION-VIDEO.md](GOOGLE-VERIFICATION-VIDEO.md)) with two test Google accounts and
   upload it to YouTube as **Unlisted**.
7. **Pages**: check that both pages load without signing in, name the app exactly as the consent screen does, and that
   the privacy policy has the Limited Use statement and says what [section 7](#7-privacy-policy-what-it-says) lists.
8. **Verification Center**: submit, with [section 1](#1-app-description) as the description, the console texts of sections 2 and 3
   as the justifications, the video link, and [section 4](#4-data-handling-and-the-security-assessment) where the form asks
   about data handling and the security assessment. Answer Google's emails from the developer contact address; they
   often ask for a changed video or wording. Expect about six weeks for the restricted scope
   ([Google's FAQ](https://support.google.com/cloud/answer/13463817)), and reverification every 12 months.

### What remains, and who does it (#40)

- [ ] **Publish the app** (step 0, #738): the maintainer, in Google Cloud Console. First, and on its own.
- [x] **Privacy policy** on liberation-data.com: updated for 0.1.6 and live (30 December 2026,
  [section 7](#7-privacy-policy-what-it-says)); read it again against the code just before step 8.
- [ ] **Homepage** on liberation-data.com (`/mail/`): live, summaries lines updated for 0.1.6 (30 December 2026); before submitting, check that it names the app exactly
  `Liberation Mail`, links the privacy policy, and says what Mail does with Google data in a line (on the computer, no
  server), as Google's reviewers read it. Same owner as the policy. The site offers downloads only after approval (#40's
  decision).
- [ ] **Domain verification** (step 2): the maintainer, in Google Search Console (a DNS TXT record on
  `liberation-data.com`, from whoever holds its DNS).
- [x] Scope justification text: sections 2 and 3, checked against `main` on 2026-12-30 (drafts #43, Google contacts
  #178, contact photos #481, sending invitations #238, summaries by a local model #12).
- [ ] **Demo video**: script done ([GOOGLE-VERIFICATION-VIDEO.md](GOOGLE-VERIFICATION-VIDEO.md)); recording to do, by
  the maintainer or someone they choose, with test accounts only, from a release build.
- [x] Ship the client in the installers: the release workflow bundles `MAIL_OAUTH_CLIENT_JSON` (set on the repository)
  in tag and `main` builds; sign-in uses PKCE. Check that the client in the secret is the one being submitted.
- [ ] **Submission** (step 8): the maintainer, in Verification Center, once the policy edits are live and the video is
  up; then answering Google's emails from the developer contact address.

## Facts for the form

- App name: **Liberation Mail**. The consent screen has to show exactly this. The app uses it (`app.setName` in
  `electron/main.cjs`, `productName` in `package.json`, the page `GoogleSignIn` serves after sign-in), and so does the
  website (`MAIL_NAME` in the site's `src/lib/mail.ts`).
- Homepage: https://liberation-data.com/mail/ · Privacy policy: https://liberation-data.com/mail/privacy/ ·
  Authorised domain: `liberation-data.com`
- OAuth client type: Desktop app ("installed"). Sign-in opens Google's page in the person's own browser and the answer
  comes back to a listener on `127.0.0.1` that lives only for that sign-in, with PKCE (S256) and a random state
  (RFC 8252). There are no redirect URIs to register.
- Source code: https://github.com/liberation-data/mail (Apache 2.0).

### The scopes

From the code: `GoogleSignIn.SCOPES` and `GoogleSignIn.Ask` in `service/.../accounts/GoogleSignIn.kt`, and
`GoogleContacts.SCOPE` in `service/.../contacts/GoogleContacts.kt`. Electron asks for no Google scope of its own.

| Scope | Google's category | When Mail asks for it |
|---|---|---|
| `https://www.googleapis.com/auth/gmail.modify` | **Restricted** ([Gmail API scopes](https://developers.google.com/workspace/gmail/api/auth/scopes), [restricted scopes](https://support.google.com/cloud/answer/13464325)) | At every Google sign-in. Mail refuses a sign-in where it was unticked. |
| `https://www.googleapis.com/auth/contacts.readonly` | Not restricted (absent from [Google's restricted list](https://support.google.com/cloud/answer/13464325)); expected **sensitive**: confirm in Data Access | Only when the person turns on **Suggest people from this account's contacts** for a Google account (Settings › Accounts). Off by default; mail works without it. |

Google gives installed apps no incremental authorization
([Google's guide](https://developers.google.com/identity/protocols/oauth2/native-app)), so turning contacts on is a new
sign-in for the same address that asks for both scopes; Mail refuses it if either is unticked or another account is
chosen. Turning contacts off deletes the local copy of the contacts; the grant lasts until sign-out, which revokes it.

Mail asks for no other Google scope: no `https://mail.google.com/`, no Gmail settings scopes, no `contacts` (write), no
Drive or Calendar.

## 1. App description

Paste into the verification form's "What does your app do?":

> Liberation Mail is an open-source desktop mail client for Linux, macOS and Windows. It shows, searches, sends and
> organises the user's own Gmail. It copies the user's mail onto their own computer and does its work there. There is no
> Liberation Mail server: Gmail data goes from Google's API to the user's computer. It goes nowhere else, but
> for senders' pictures. Senders' domains are looked up in DNS for their verified logos, which the user can turn off. Only
> if the user turns it on, Gravatar and DuckDuckGo are asked for more pictures: Gravatar is sent a hash of the sender's
> email address, DuckDuckGo the sender's domain. Signing out deletes that account's mail from the computer and revokes the
> app's access at Google.
>
> The user signs in with Google from the app. Liberation Mail then reads their mail to show and search it, keeps Gmail
> in step with what they do in the app (read and unread, flags, Inbox, Archive, Trash, the Promotions and Updates
> tabs), keeps the draft they are writing in their Gmail Drafts so it shows on their other devices, and sends the mail
> and meeting invitations they write. If the user turns it on for an account, it also reads that account's Google
> contacts (names, organisations, email addresses and photos, read only) to suggest people as they address a message
> and to show who wrote to them. If the user turns it on (Settings › On-device AI, off by default), a language model
> on their own computer summarises long conversations: those from the last 90 days ahead of time, while Fornax4j is
> running, and older ones when the user opens them. Where that model is on the computer, the user can also say in
> their own words what is wrong with a sender's mail being kept out of the Inbox, and it suggests a rule for them to
> check. Nothing is sent to a cloud model. Mail permanently deletes only the user's drafts: when they send, delete or
> empty them in Mail, or when a draft can't stay in that Gmail account because they chose another account to send it
> from or added files larger than Gmail takes (the draft is then still in Mail). (One begun in Gmail too, once the
> user has changed it or sent it in Mail.) Other mail goes to the Trash at most. It never changes Gmail settings.
>
> Source code: https://github.com/liberation-data/mail (Apache 2.0).

## 2. Scope justification: gmail.modify

The full reasoning for `gmail.modify` (the box takes the console text at the end of this section):

> Liberation Mail is a full mail client: the user reads, writes, sends and organises their Gmail in it, and every change
> they make in the app is made in Gmail too, so Gmail on the web and on their phone shows the same thing. That needs
> reading messages and attachments, sending, keeping drafts in Gmail's Drafts, and changing labels and Trash on messages
> and threads. gmail.modify is the narrowest Gmail scope that gives all of these. Liberation Mail deliberately does not
> ask for https://mail.google.com/: it permanently deletes no mail but the user's drafts (Drafts, below), and never
> changes settings.
>
> **What each feature calls** (all on `users/me`; a message over 5 MB goes by Gmail's upload address, the same calls):
>
> - **Sync** (the mailbox on the user's computer): `users.getProfile` (address and current history id),
>   `users.labels.list`, `users.messages.list` (every message id, Spam and Trash included), `users.messages.get` with
>   `format=metadata` (headers, labels, snippet) for the message list, `users.history.list` for what changed since the
>   last sync, and `users.messages.get` with `format=full`, `users.threads.get` with `format=full` and
>   `users.messages.attachments.get` for message bodies and attachments (recent attachments are fetched ahead, as
>   Settings › Reading › Download attachments says; the rest when opened). `users.settings.sendAs.list` (read only) gives
>   the user's own addresses and aliases, so their own mail is told from others'. For mail stored by an older version
>   of Mail, a few headers it didn't keep then (From and Authentication-Results, To and Cc, Message-ID, In-Reply-To and
>   References) are read again with `users.messages.get`, `format=metadata`.
> - **Reading a conversation**: `users.messages.get` (`format=full`) and `users.messages.attachments.get` when a message
>   or file isn't on the computer yet.
> - **Send, Reply, Reply all, Forward, and answering a meeting invitation**: `users.messages.send`. A reply reads the
>   original's Message-ID and References first (`users.messages.get`, `format=metadata`) so it joins the right Gmail
>   thread. The sender name comes from `users.settings.sendAs.list`. If the connection drops while sending, Mail looks
>   for the message in Sent (`users.messages.list` with `labelIds=SENT`, then its headers with `users.messages.get`,
>   `format=metadata`) instead of sending it twice.
> - **Sending a meeting invitation** (Message › New invitation), and its changes and cancellations: `users.messages.send`
>   (or `users.drafts.send`, below), a message with a calendar part. To count the guests' answers, the calendar parts
>   (`.ics` files of a few KB) of mail that comes after the user sent an invitation are fetched with
>   `users.messages.attachments.get`. Mail calls no Calendar API: Gmail puts invitations in Google Calendar itself.
> - **Drafts**: as the user writes, the draft is kept in their Gmail Drafts so it shows on their other devices:
>   `users.drafts.create`, then `users.drafts.update` as they type; `users.drafts.send` to send it (Gmail removes
>   the draft); `users.drafts.delete` when they discard or delete it, or close its window with nothing written in it
>   (or a forward left as it opened); after a send that had to go with `users.messages.send` instead, as Mail was
>   busy with the draft or couldn't check it; and when its copy can't stay in this Gmail account: the user chooses
>   another account to send it from, or adds files larger than Gmail takes (the draft itself is then still in Mail).
>   Mail only ever updates, sends or deletes a draft it keeps for the user: one it made, or one made elsewhere that
>   the user has changed, or pressed Send on, in Mail. It does so only while that draft still holds Mail's last
>   version; one changed elsewhere since is left alone. Where taking one over would lose something (pictures or text
>   Mail can't show, text not wholly read, a recipient since removed, another From address), or Gmail can't be
>   reached before sending, Mail leaves the original in Gmail and keeps the user's version as a separate draft.
>   Sent, that version goes with `users.messages.send` where it has no copy in Gmail. One only opened, then closed
>   or discarded unchanged, stays in Gmail as it was. To find its drafts again it reads `users.drafts.get`
>   (`format=minimal`) and `users.drafts.list` (by Message-ID, else page by page), and reads the Bcc of a draft it
>   opens with `users.messages.get` (`format=metadata`); to tell whether a draft it keeps was sent from another app,
>   it searches Sent for its Message-ID (`users.messages.list` with `q=rfc822msgid:` and `labelIds=SENT`). Drafts
>   made on other devices arrive with the sync, as messages labelled `DRAFT`.
> - **Mark as read / Mark as unread**: `users.threads.modify` removing `UNREAD`; Mark as unread adds `UNREAD` to the
>   latest message with `users.messages.modify`, as Gmail's own button does.
> - **Flag / Unflag** (Gmail's star): `users.messages.modify` adding `STARRED` to the latest message;
>   `users.threads.modify` removing it.
> - **Archive and Move to Inbox**: `users.threads.modify` removing or adding `INBOX`.
> - **Move to Trash, and taking it back out** (Undo, Move to Inbox from Trash): `users.threads.trash` and
>   `users.threads.untrash`. Gmail empties its Trash after 30 days as usual; Mail permanently deletes no
>   message but the user's drafts (above).
> - **Quiet** (newsletters and notifications kept out of the Inbox, by Gmail's own tabs): moving a conversation out of
>   Quiet puts it in Gmail's Primary tab (`users.threads.modify` adding `CATEGORY_PERSONAL` and removing the Promotions,
>   Social, Updates and Forums categories), as Move to Inbox from the Archive or the Trash does too; its Undo puts it
>   back the same way. **Always keep in Inbox…** makes a rule
>   that does the same for all of a sender's mail in Quiet, and for what comes later; the user is asked first, with how
>   many conversations that moves. Removing the rule puts back what it moved. **Tell Mail what’s wrong…** has a
>   language model on the user's computer suggest such a rule from the user's own words (section 4); it is made, and
>   changes Gmail, only once the user has seen it, with the number of conversations, and said yes.
> - **Move to a new conversation** (splitting a conversation): Gmail's own thread is never changed. Afterwards the actions
>   above act message by message on the part the user split off, with `users.messages.modify`, `users.messages.trash`
>   and `users.messages.untrash`, so only the messages the user sees change.
> - **Own replies arrive read** (Settings › Accounts › Mark my own replies from my other accounts as read, on by default):
>   when the user replies from one of their accounts into a conversation another of their Gmail accounts is in, the copy
>   that arrives there is marked read (`users.messages.modify` removing `UNREAD`). It never moves or deletes anything.
> - **After each change** Mail reads the thread's labels back (`users.threads.get`, `format=minimal`) so it shows what
>   Gmail holds.
> - **Summaries of long conversations** (Settings › On-device AI › Summarise long conversations, off by default) make no
>   Gmail call of their own: they read the copy already on the computer, and the model runs on the same computer
>   (section 4).
>
> **Why narrower scopes don't do:**
>
> - `gmail.readonly` gives the reads but no writes: no sending, no drafts, and none of read/unread, flag, archive, Trash
>   or tabs could reach Gmail, so the app and Gmail would disagree.
> - `gmail.send` gives `messages.send` only: no reading at all, and no drafts.
> - `gmail.compose` covers drafts and sending, not reading the mailbox or changing labels.
> - `gmail.labels` manages the label list itself (create, rename, delete labels). It doesn't let an app put labels on
>   messages or threads (`messages.modify`, `threads.modify`) or move them to Trash, which is what Mail does. Mail creates
>   and deletes no labels.
> - `gmail.metadata` gives headers and labels but no bodies or attachments, so Mail couldn't show a message or search it.
> - Even `gmail.readonly` + `gmail.compose` + `gmail.labels` together can't change labels on messages or move them to
>   Trash: only `gmail.modify` (or full `https://mail.google.com/` access, which Mail doesn't want) allows
>   `messages.modify`, `threads.modify`, `trash` and `untrash`. And one scope that covers it all is fewer boxes on the
>   consent screen than three.
>
> The app enforces its own limits as well: its Gmail client refuses any write that isn't on its list
> (`GmailClient.WRITES`), and a test holds it to that list. The list is: `messages.send`; `drafts.create`,
> `drafts.update`, `drafts.delete` and `drafts.send`; and `modify`, `trash` and `untrash` on threads and messages.

**Console text (at most 1,000 characters):**

> Liberation Mail is an open-source desktop mail client: users read, search, write, send and organise their Gmail in it, and their changes show in Gmail. It needs this scope to read messages and attachments, send mail and invitations, keep the draft being written in Gmail Drafts, and mark read, star, archive, move between tabs, trash and untrash. Mail is kept on the user's computer; we run no server. If turned on (off by default), a model on that computer summarises long conversations. Senders' domains are looked up in DNS for logos (can be turned off); Gravatar and DuckDuckGo are asked for pictures only if turned on. Narrower scopes don't work: gmail.readonly can't send or change mail; gmail.send can't read; gmail.compose can't read the mailbox; gmail.labels can't label messages; gmail.metadata has no bodies. Even combined, they can't change a message's labels or trash it. We don't ask for mail.google.com: Mail permanently deletes only its own copies of drafts.

974 characters. Paste this into the console's box. The long text above is the full reasoning, for the reviewer's follow-up
questions.

**Note, 2027-01-01.** The console text above is as it was submitted. Its last sentence, corrected: "Mail permanently
deletes only the user's drafts: when they send, delete or empty them in Mail, or when a draft can't stay in that Gmail
account because they chose another account to send it from or added files larger than Gmail takes (the draft is then
still in Mail)." That includes a draft begun in Gmail that the user has changed or sent in Mail, which isn't a copy of
Mail's own (Drafts, above).

## 3. Scope justification: contacts.readonly

The full reasoning for `contacts.readonly` (the box takes the console text at the end of this section):

> When the user addresses a message, Liberation Mail suggests people as they type. For a Gmail account it can also suggest
> the people in that account's Google contacts, which the user turns on per account (Settings › Accounts › Suggest people
> from this account's contacts; off by default). Only then does Mail ask for this scope, and the app works fully without
> it.
>
> Mail calls one method: `people.connections.list` on `people/me`, with `personFields=metadata,names,emailAddresses,organizations,photos`,
> `sources=READ_SOURCE_TYPE_CONTACT` and a sync token, so later reads fetch only changes. It reads names, organisations,
> email addresses and photos of the contacts the user saved, and nothing else (no phone numbers, addresses, birthdays or
> notes, and not the "Other contacts" Google collects by itself). A photo is fetched from Google's own photo host
> (`lh3.googleusercontent.com` and its numbered siblings, nowhere else, with no sign-in token or anything else of the
> account sent), made small and kept on the user's computer, to show beside that person's mail and in suggestions; it is
> deleted when the contacts are turned off or the account is signed out. It never creates, changes or deletes a contact.
> The contacts are also used to find people in search and to show on a sender's card the name the user gave them.
>
> **Why narrower scopes don't do:** `contacts.readonly` is the narrowest scope that reads the user's own contacts.
> `contacts.other.readonly` covers only "Other contacts" (people Gmail added automatically), not the contacts the user
> keeps; `directory.readonly` is a Workspace organisation's directory, not the user's contacts. `contacts` (write) is
> more than Mail needs, which is why it isn't asked for.
>
> The contacts are kept on the user's computer, with their mail, and nowhere else. Turning the switch off deletes that
> copy; signing out deletes it and revokes the app's access.

**Console text (at most 1,000 characters):**

> Liberation Mail is an open-source desktop mail client. If the user turns on "Suggest people from this account's contacts" (Settings > Accounts, off by default), Mail asks for this scope and reads the contacts they saved. It uses them to suggest people as the user addresses a message, to find people in search, to show their photo beside their mail, and to show on their card the name the user gave them. Mail works fully without it. It calls one method, people.connections.list, for names, organisations, email addresses and photos only: no phone numbers, addresses or notes. It never changes a contact. Contacts are kept only on the user's own computer; we run no server. Turning the setting off deletes the copy; signing out also revokes access. Narrower scopes don't work: contacts.other.readonly covers only people Google adds automatically, and directory.readonly only an organisation's directory, not the contacts the user saved.

936 characters. Paste this into the console's box. The long text above is the full reasoning, for the reviewer's follow-up
questions.

## 4. Data handling and the security assessment

Paste where the verification form asks how the app stores, transmits and protects Google user data:

> Liberation Mail has no server. Google user data (Gmail and, if the user turns it on, Google contacts) travels only from
> Google's APIs (`gmail.googleapis.com`, `people.googleapis.com`, over HTTPS) to the user's own computer. It is never sent
> to the developer, who runs no server that stores, receives or relays it. If the user turns on summaries, a
> conversation's text also goes to the model runtime on the same computer, as do a sender's name, address and recent
> subjects when the user asks for a rule in their own words (AI on the user's computer, below), and
> leaves the computer no more than before. Third parties are sent only what finding senders' pictures takes: what the
> first feature below sends, which is off until the user turns it on, and the sender domains looked up for verified
> logos (under Other network requests).
>
> - **Ask Gravatar and DuckDuckGo for pictures** (on the settings screen of the first run, and in Settings › Privacy;
>   off by default) shows pictures for senders who have no verified logo. Beside the switch it says: "Shows more
>   senders’ pictures. Gravatar learns who has written to you; DuckDuckGo learns only the domains they write from.
>   Turning it off deletes the pictures they gave." Turning it on is the user's consent, and neither is sent anything
>   before that. For senders of Gmail mail from the last 90 days that passed DMARC, Gravatar is sent the SHA-256 hash of
>   the sender's email address; if it has no picture, DuckDuckGo is sent the sender's domain (not a known mail
>   provider's, such as gmail.com). Neither is sent the user's address or name, or anything else from a message. As with
>   any request, they see the computer's IP address. They are asked as mail syncs, not when it is opened. Turning it off
>   stops this and deletes the pictures they gave.
> - **Where it is kept**: in the app's data folder on the user's computer (a SQLite database plus message bodies and
>   attachment files). The folder is readable only by the user: mode 0700 (files 0600) on Linux and macOS; on Windows an
>   access list that gives the user alone access, closed to inheritance from the folders above it.
> - **Sign-ins**: each account's OAuth token is kept in the operating system's keyring (Secret Service on Linux, Keychain
>   on macOS, Credential Manager on Windows). Only where there is no keyring (a machine without a desktop keyring
>   service) is it kept instead in a file in the same owner-only folder, mode 0600, and the app's log says so. Tokens are
>   never logged.
> - **Signing out** deletes the account's mail, files, contacts, summaries and search index from the computer and
>   revokes the refresh token at Google (`oauth2.googleapis.com/revoke`).
> - **AI on the user's computer**: two features use a language model. The first is **Summarise long conversations** (Settings ›
>   On-device AI; off until the user turns it on, with the description "Recent conversations are summarised
>   ahead of time, and older ones when you open them. Turning it off deletes the summaries.", on a page that says
>   "Mail’s AI runs on this computer, and your mail isn’t sent anywhere to be read."). The model (by default `gemma4-e4b-q4`) runs in Fornax4j, an open-source model runtime on
>   the same computer; Mail finds it through the file Fornax4j writes for this user and talks to it
>   only on the loopback address (`127.0.0.1`), never through a proxy, after it has proved it holds that file's token.
>   For a conversation of at least three messages and 400 words of their own (not in Quiet, Spam or Trash), when the
>   user opens it, or before that when it is from the last 90 days, Mail sends that model, for each message: the sender's name (or address, or "you"), whom it was sent to (the same way), its date, and its own words
>   (what it quotes from earlier messages in the conversation, and its signature, are left out), and the names the user's mail calls the user by. The summary is kept on the computer with the mail, each sentence with the words of the emails it rests on, and for a long conversation the words picked from its emails, named with the model that wrote
>   it, and deleted when the feature is turned off or the account is signed out. Nothing is sent to a cloud model: Mail
>   has no cloud model and no setting for one. Mail uses the model as it is, to answer the user; it trains nothing.
>   Downloading the model (from Settings › On-device AI) is done by Fornax4j and sends nothing of the user's mail.
>   The second is **Tell Mail what’s wrong…**, a button on a conversation in Quiet, shown only while Fornax4j runs with
>   that model on the computer. Nothing is sent to the model until the user presses it, types what is wrong and presses
>   Suggest a rule. Then the same model, in the same way, is sent what they typed, the sender's name and address, and
>   at most 12 subjects: of that sender's recent messages, and of this conversation; no message's text. It answers with a rule, which Mail
>   shows with how many conversations it would move, and which is made only if the user says yes. What was typed isn't kept.
> - **Other network requests**, none of which carry the content of the user's Google mail or anyone's address from it
>   (but for whatever its sender put in the web address of a picture or link the user loads or clicks):
>   - Mail servers of non-Google accounts the user adds themselves (Outlook through Microsoft's API, Zoho Mail, iCloud
>     Mail, or an IMAP server they name), with that account's own mail, and iCloud's and Zoho's contacts servers
>     (CardDAV, read only) for those accounts.
>   - Sender pictures (BIMI; Settings › Privacy › Look up sender pictures, on by default, off stops them all): for sender
>     domains whose Gmail mail passed DMARC, DNS TXT lookups of `_dmarc.<domain>` and `default._bimi.<domain>` through the
>     system's own resolver, an HTTPS fetch of the mark certificate the record names, and plain-HTTP fetches of the certificate
>     authorities' revocation lists. These run during sync, not when mail is opened, and send a domain name or a URL and
>     nothing else.
>   - New versions (Settings › Updates › Check for new versions every day, on by default): once a day, a request to
>     GitHub for the latest release's version; on macOS and Windows a new version is downloaded from GitHub. Nothing about
>     the user or their mail is sent.
>   - Pictures from the web inside an HTML email, only when the user clicks Load images on that message (or turns on
>     Load pictures from the web in Settings › Privacy).
>   - Links the user clicks open in their own browser.
>
> **Planned, not shipped yet.** More AI features (search by meaning, asking about one's inbox, drafting a reply,
> describing pictures, using contacts for these) and a connector that shares search, mail and people with Embabel
> Worlds, the user's own workspace app on the same computer, are being built. Each will be off until the user turns it
> on. The AI will run on models on the user's own computer, through Fornax4j as summaries do, unless the user picks a
> cloud model themselves; then what that feature needs of the mail would go to the provider the user chose. Google user
> data will not be used to train any model. Before any of these ships, the privacy policy will name it, and if it changes
> how Google user data is used or where it goes (a cloud model would), we will update this verification first.

### Does the security assessment (CASA) apply?

It shouldn't, and the submission should say why. Google's pages tie the assessment to servers:

- "If you store or transmit restricted scope data on servers, then you need to complete a security assessment"
  ([Restricted scope verification](https://developers.google.com/identity/protocols/oauth2/production-readiness/restricted-scope-verification));
  the same page says an app that "has the ability to access data from or through a third-party server must go through a
  security assessment".
- Google's Gmail scopes page says the same: storing or transmitting restricted-scope data on servers requires a security
  assessment ([Gmail API scopes](https://developers.google.com/workspace/gmail/api/auth/scopes)).

Mail has no server: Google user data goes from Google's API to the user's computer and stays there, but for the sender
domains looked up in DNS for verified logos (on by default), and the hashed sender addresses and the sender domains that go
to Gravatar and DuckDuckGo if the user turns that on. Summaries don't change this: the model runs on the user's computer,
in a program of theirs, not on a server. So by those pages we read the assessment as not triggered.

Three cautions:

- **Senders' pictures.** A sender's hashed address and domain come from Gmail mail, and Google's rules also cover data
  derived from it. Google may count sending them as transmitting restricted-scope data to a third party's server, and
  the same goes for the sender domains in the logo lookups, which are on by default. The submission says plainly what is
  sent, so that its reviewers can decide.
- Google's [Security Assessment](https://support.google.com/cloud/answer/13465431) page and the
  [Workspace API user data policy](https://developers.google.com/workspace/workspace-api-user-data-developer-policy) state
  it without that condition ("applications requesting access to restricted scopes must undergo an annual security
  assessment"), and none of Google's pages states an exemption for client-only apps. Google's reviewers decide. If they
  ask for one, the answer is the data flow above; if they still require it, it is CASA at the tier they assign
  (AL1 or AL2, by user count).
- **A cloud AI model would change this.** Mail has none today. Once a user can send Google user data to a cloud model,
  that data is transmitted to a third-party server, which is the condition above. That release needs this verification
  updated, and may need the assessment.

### Google's Limited Use rules, and how Mail meets them

From the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy) and the
[Workspace API user data policy](https://developers.google.com/workspace/workspace-api-user-data-developer-policy):

| Rule | Mail |
|---|---|
| Use the data only to provide or improve user-facing features prominent in the app | Showing, searching, sending, organising and addressing mail, sending invitations, (if the user turns it on) summarising long conversations, those from the last 90 days ahead of time and older ones when opened, and suggesting a rule from what the user types when they ask for one; nothing else. |
| Transfer it only to provide those features, with the user's consent, for security, to comply with law, or in a merger with prior consent | Only for senders' pictures. By default, sender domains are looked up in DNS for verified logos (Look up sender pictures turns it off). Only with the user's opt-in: once they turn on Ask Gravatar and DuckDuckGo for pictures (off by default), Gravatar gets the SHA-256 hash of a sender's address and DuckDuckGo a sender's domain, to show that sender's picture. No other transfer, and none to us: there is no server. |
| No humans read it, but with the user's explicit consent for specific messages, for security, to comply with law, or aggregated and anonymised for internal operations | No one at Liberation Data can see it: none of it is ever sent to us. |
| No ads, no sale, no data brokers, no credit or lending decisions | None. |
| No use to create, train or improve AI or ML models (beyond that user's personalised model for the feature) | None. Summaries and suggested rules use a model as it is, on the user's computer, to answer the user; it trains nothing, and nor will the planned AI. |

The privacy policy carries Google's Limited Use statement.

## 5. Reviewer access

Reviewers install the latest release of Liberation Mail from https://github.com/liberation-data/mail/releases and sign in
with a Google account of their own: the installers carry the submitted client (0.1.6 or later; GitHub's "Latest" is
never a pre-release). Contacts: Settings › Accounts › Suggest people from this account's contacts. Summaries: with
Fornax4j (https://fornax4j.org/) running on the computer, Settings › On-device AI › download the model and turn on Summarise long
conversations, and open a conversation of three or more messages and at least 400 words of
their own.

## 6. Demo video

See [GOOGLE-VERIFICATION-VIDEO.md](GOOGLE-VERIFICATION-VIDEO.md).

## 7. Privacy policy: what it says

The policy at https://liberation-data.com/mail/privacy/ (`src/pages/mail/privacy.astro` in the site's repository) was
updated for Mail 0.1.6 on 30 December 2026 (liberation-data.github.io#59), on 31 December 2026 for summaries written
ahead of time (#788), and on 1 January 2027 for the rules over Quiet moving mail in Gmail (#785,
liberation-data.github.io#63), whom each message was sent to and the names your mail calls you by (#817,
liberation-data.github.io#66), and the words a summary is kept with (#736, liberation-data.github.io#67). It says:

- **AI**: if you turn on Summarise long conversations (Settings › On-device AI; off to begin with), long conversations
  go, as each message's sender name, whom it was sent to, date and its own words (what it quotes from earlier messages
  in the conversation, and its signature, are left out), with the names your mail calls you by, to a model on the same
  computer through Fornax4j: those from the last 90 days ahead of time, while Fornax4j is running, and older ones when
  you open them. The summary stays on the computer, kept with the words of the mail it rests on, goes to no cloud
  model, trains no model, and is deleted when the setting is turned off. Mail's other AI features come later, off until
  turned on.
- **AI, rules in your own words** (#428; to be added before the release that has it): if you press Tell Mail what’s wrong…
  on a conversation in Quiet and say what, your words, the sender's name and address and up to 12 subjects, of
  their recent messages and of this conversation, go to the same model on the same computer. It suggests a rule, made only if you say yes. Your words aren't kept.
- **Changes made without you acting each time**: your draft saved to the account's own Drafts, a reply from one of your
  accounts read in the others, and Always keep in Inbox: a rule you make moves that sender's mail in Gmail's
  Promotions, Social, Updates and Forums tabs into its Primary tab, what is there now and what arrives; when no rule
  keeps it any more, Mail puts it back, unless you have moved it since.
- **Everything stays on your computer** and the data folder include summaries.
- **How Liberation Mail uses your Gmail data**: showing, searching, sending and organising your own mail, sending
  meeting invitations you make and counting the guests' replies, and, if turned on, summarising long conversations.
- **Signing out** deletes the account's mail, files, search index, summaries, contacts and sender pictures, and the
  record of what your rules moved in its Gmail, so a rule removed after that puts nothing back there.
- Earlier corrections, kept: Google contacts and their photos (#178, #481), iCloud's and Zoho's contacts (#163),
  Outlook accounts and that Mail doesn't revoke at Microsoft, the update check (#20), drafts and contacts under what
  Mail reads, the Primary tab, "never used to train AI models", Gravatar and DuckDuckGo only once turned on (#482,
  #560), and Google's Limited Use statement.

Still to add when it ships: **Embabel Worlds (#416)** (shares search, mail and people with Embabel Worlds on the same
computer, only when turned on), and any cloud model, named with what goes to it and to whom.

The homepage (https://liberation-data.com/mail/) says summaries are in, off until turned on in Settings › On-device
AI, and that intelligent search and AI-assisted writing follow in later releases. Read both pages again against the
code just before submitting.
