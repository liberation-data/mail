# Google verification for gmail.modify

Liberation Mail asks Google for one scope, `https://www.googleapis.com/auth/gmail.modify`
(`GoogleSignIn.SCOPES` in `service/.../accounts/GoogleSignIn.kt`). Google counts it as a **restricted** scope, so the
app needs Google's restricted-scope verification before anyone outside the test users can sign in without the
"Google hasn't verified this app" screen, and before the 100-user cap is lifted (issue #40).

This page holds the text to paste into Google Cloud Console, section by section, and the steps around it. Everything
it says about the code was checked against the code on the day it was written; when the code changes what Mail asks
Gmail for, change this page too.

- App name: **Liberation Mail**. The consent screen has to show exactly this. The app uses it (`app.setName` in
  `electron/main.cjs`, `productName` in `package.json`, the sign-in page `GoogleSignIn` serves), and so does the
  website (`MAIL_NAME` in the site's `src/lib/mail.ts`, which the /mail/ pages quote).
- Homepage: https://liberation-data.com/mail/
- Privacy policy: https://liberation-data.com/mail/privacy/
- Authorised domain: `liberation-data.com`
- OAuth client type: Desktop app ("installed"). Sign-in opens Google's page in the person's own browser and the answer
  comes back to a listener on `127.0.0.1` that lives only for that sign-in, with PKCE (S256) and a random state
  (RFC 8252). There are no redirect URIs to register.

## 1. App description

Paste into the consent screen's app description and the verification form's "What does your app do?":

> Liberation Mail is an open-source desktop mail client for Linux, macOS and Windows. It shows, searches, sends and
> organises the user's own Gmail. It copies the user's mail onto their own computer and does its work there: search,
> conversation summaries and draft replies run on AI models on the user's own computer, through the open-source
> Fornax4j runtime. There is no Liberation Mail server: Gmail data goes from Google's API to the user's computer and
> nowhere else. Signing out deletes that account's mail from the computer and revokes the app's access at Google.
>
> The user signs in with Google from the app. Liberation Mail then reads their mail to show it, keeps Gmail in step
> with what they do in the app (read and unread, flags, Inbox, Archive, Trash, the Promotions and Updates tabs), and
> sends the mail they write. It never deletes mail permanently and never changes Gmail settings.
>
> Source code: https://github.com/liberation-data/mail (Apache 2.0).

## 2. Scope justification: gmail.modify

Paste into "How will the scopes be used?" / the justification box for `gmail.modify`:

> Liberation Mail is a full mail client: the user reads, sends and organises their Gmail in it, and every change they
> make in the app is made in Gmail too, so Gmail on the web and on their phone shows the same thing. That needs three
> kinds of access: reading messages and attachments, sending, and changing labels and Trash on messages and threads.
> gmail.modify is the narrowest Gmail scope that gives all three. Liberation Mail deliberately does not ask for
> https://mail.google.com/: it never deletes mail permanently and never changes settings.
>
> **What each feature calls** (all on `users/me`):
>
> - **Sync** (the mailbox on the user's computer): `users.getProfile` (address and current history id),
>   `users.labels.list`, `users.messages.list` (every message id, Spam and Trash included), `users.messages.get` with
>   `format=metadata` (headers, labels, snippet) for the message list, `users.history.list` for what changed since
>   the last sync, and `users.messages.get` with `format=full` plus `users.messages.attachments.get` for message bodies
>   and attachments (recent attachments are fetched ahead, the rest when opened).
> - **Reading a conversation**: `users.messages.get` (`format=full`) and `users.messages.attachments.get` when a
>   message or file isn't on the computer yet.
> - **Send, Reply, Reply all, Forward**: `users.messages.send`. A reply reads the original's Message-ID and
>   References first (`users.messages.get`, `format=metadata`) so it joins the right Gmail thread. The sender name
>   comes from `users.settings.sendAs.list` (read only). If the connection drops while sending, Mail searches for the
>   message by its own Message-ID (`users.messages.list` with `q=rfc822msgid:…`) instead of sending it twice.
> - **Mark as read / Mark as unread**: `users.threads.modify` removing `UNREAD`; Mark as unread adds `UNREAD` to the
>   latest message with `users.messages.modify`, as Gmail's own button does.
> - **Flag / Unflag** (Gmail's star): `users.messages.modify` adding `STARRED` to the latest message;
>   `users.threads.modify` removing it.
> - **Archive and Move to Inbox**: `users.threads.modify` removing or adding `INBOX`.
> - **Move to Trash, and taking it back out** (Undo, Move to Inbox from Trash): `users.threads.trash` and
>   `users.threads.untrash`. Gmail empties its Trash after 30 days as usual; Mail never calls `delete`.
> - **Quiet** (newsletters and notifications kept out of the Inbox): moving a conversation out of Quiet puts it in
>   Gmail's Primary tab (`users.threads.modify` adding `CATEGORY_PERSONAL` and removing the Promotions, Social,
>   Updates and Forums categories); its Undo puts it back in Promotions or Updates the same way.
> - **Move to a new conversation** (splitting a conversation): Gmail's own thread is never changed. Afterwards the
>   actions above act message by message on the part the user split off, with `users.messages.modify`,
>   `users.messages.trash` and `users.messages.untrash`, so only the messages the user sees change.
> - **Own replies arrive read** (Settings › Accounts, on by default, can be turned off): when the user replies from
>   one of their accounts into a conversation another of their Gmail accounts is in, the copy that arrives there is
>   marked read (`users.messages.modify` removing `UNREAD`). It never moves or deletes anything.
> - **After each change** Mail reads the thread's labels back (`users.threads.get`, `format=minimal`) so it shows
>   what Gmail holds.
>
> **Why narrower scopes don't do:**
>
> - `gmail.readonly` gives the reads but no writes: no sending, and none of read/unread, flag, archive, Trash or
>   tabs could reach Gmail, so the app and Gmail would disagree.
> - `gmail.send` gives `messages.send` only: no reading at all.
> - `gmail.labels` manages the label list itself (create, rename, delete labels). It doesn't let an app put labels
>   on messages or threads (`messages.modify`, `threads.modify`) or move them to Trash, which is what Mail does. Mail
>   creates and deletes no labels.
> - `gmail.metadata` gives headers and labels but no bodies or attachments, and no search (`q`), so Mail couldn't
>   show a message, search it, or check whether an interrupted send went.
> - `gmail.compose` covers drafts and sending, not reading the mailbox or changing labels.
> - Even `gmail.readonly` + `gmail.send` + `gmail.labels` together can't change labels on messages or move them to
>   Trash: only `gmail.modify` (or full `https://mail.google.com/` access, which Mail doesn't want) allows
>   `messages.modify`, `threads.modify`, `trash` and `untrash`.
>
> The app enforces its own limits as well: its Gmail client refuses any write but `messages.send` and
> `threads/messages` `modify`, `trash` and `untrash` (`GmailClient.WRITES`), and a test holds it to that list.

## 3. Data handling (security assessment questions)

Paste where the verification form asks how the app stores, transmits and protects Google user data:

> Liberation Mail has no server. Gmail data travels only from Google's API (`gmail.googleapis.com`, over HTTPS) to
> the user's own computer, and is never sent to the developer or to any third party.
>
> - **Where mail is kept**: in the app's data folder on the user's computer (a SQLite database plus message bodies
>   and attachment files). The folder is readable only by the user: mode 0700 (files 0600) on Linux and macOS; on
>   Windows an access list that gives the user alone access, closed to inheritance from the folders above it.
> - **Sign-ins**: each account's OAuth token is kept in the operating system's keyring (Secret Service on Linux,
>   Keychain on macOS, Credential Manager on Windows). Only where there is no keyring (a machine without a desktop
>   keyring service) is it kept instead in a file in the same owner-only folder, mode 0600, and the app's log says
>   so. Tokens are never logged.
> - **AI features**: search by meaning, summaries, picture descriptions and draft replies run on models on the
>   user's own computer, through Fornax4j, a separate local program the app talks to on a loopback address
>   (`127.0.0.1`) only, and only after that program proves it holds the key in its owner-only discovery file. No mail
>   is sent to a cloud AI service.
> - **Signing out** deletes the account's mail, files and search index from the computer and revokes the refresh
>   token at Google (`oauth2.googleapis.com/revoke`).
> - **Other network requests**, none of which carry message content:
>   - IMAP and SMTP servers of non-Google accounts the user adds themselves (Zoho Mail, iCloud Mail, or a server
>     they name), with that account's own mail.
>   - Sender pictures (BIMI; Settings › Privacy › Look up sender pictures, on by default, off stops them all):
>     for sender domains whose mail passed DMARC, a DNS TXT lookup of `default._bimi.<domain>` through the system's
>     own resolver, an HTTPS fetch of the mark certificate the record names, and plain-HTTP fetches of the
>     certificate authorities' revocation lists (CRLs, signed by the CA and checked). These run during sync, not when
>     mail is opened. They send a domain name or a URL and nothing else: no cookies, no credentials, no proxy, and no
>     address on the local network.
>   - Pictures from the web inside an HTML email, only when the user clicks Load images on that message.
>   - Links the user clicks open in their own browser.

## 4. Demo video

Google wants one video (YouTube, unlisted is fine) showing the consent flow and every use of the scope. Record it
with a **test Gmail account** filled with made-up mail, never a real mailbox. Narrate or caption each step in
English.

Before recording: a test Gmail account with a dozen made-up messages (a two- or three-message conversation, one with
an attachment, a newsletter in Promotions, a notification in Updates, one HTML message with a web picture), and a
second test address to reply from. Liberation Mail freshly installed, no accounts signed in. Close everything else on
screen.

| # | Show | Say |
|---|------|-----|
| 1 | Liberation Mail's first-run window, Sign in with Google | "Liberation Mail, a desktop mail client. Signing in with Google." |
| 2 | The browser opening Google's account chooser; **the address bar with the URL, `client_id` visible** | "Google's own sign-in page, in the browser." |
| 3 | The consent screen: the app name **Liberation Mail**, the developer's domain, and the Gmail permission Google lists for gmail.modify; pause on it, then Allow | "The app asks for gmail.modify, its only scope." |
| 4 | The browser tab saying the sign-in finished, then Liberation Mail filling with the test mailbox | "Sync: the app reads the message list, labels and history, and copies mail to this computer." |
| 5 | Open the conversation with an attachment; open the attachment in Quick Look | "Reading a message and its attachment." |
| 6 | Reply in the conversation and send; then the reply in Gmail on the web, in the same thread | "Sending, with messages.send." |
| 7 | New message to the second test address, send | "A new message." |
| 8 | Mark as unread, then as read; show the same in Gmail on the web | "Read and unread go back to Gmail." |
| 9 | Flag a message, show the star in Gmail; Unflag | "Flags are Gmail's stars." |
| 10 | Archive a conversation; Move to Inbox | "Archive and Inbox." |
| 11 | Move to Trash; show it in Gmail's Trash; Undo, and it is back | "Trash and back. Mail never deletes for good." |
| 12 | Quiet: the newsletter there; Move to Inbox; Gmail shows it in Primary; Undo | "Quiet uses Gmail's Promotions and Updates tabs." |
| 13 | Move to a new conversation on one message; then mark the new conversation unread and show only those messages changed in Gmail | "Splitting a conversation changes only the messages it holds." |
| 14 | Reply from the second test account into a conversation the first is in; it arrives read; Settings › Accounts with the switch | "The one change made without a click, and where to turn it off." |
| 15 | The HTML message: pictures held back; Load images | "Pictures from the web wait for the user." |
| 16 | Settings › Privacy › Look up sender pictures | "The only other lookups, and the switch for them." |
| 17 | Settings › Accounts › Sign out; the account's mail gone; Google Account › Security › third-party access, Liberation Mail no longer listed | "Signing out deletes the local copy and revokes access." |

## 5. Console checklist

Google Cloud Console calls this area **Google Auth Platform** (Branding, Audience, Data Access, Verification
Center); older guides call it the OAuth consent screen.

1. **Domain**: in Google Search Console, verify `liberation-data.com` (a DNS TXT record) with a Google account that
   is an Owner or Editor of the Cloud project.
2. **Branding**:
   - App name: `Liberation Mail`
   - User support email: the address the privacy policy gives (the same one for the developer contact)
   - App logo: `docs/google/logo-120.png`, the app's icon at 120×120. A logo adds Google's brand review (a few days), alongside the scope review.
   - App homepage: `https://liberation-data.com/mail/`
   - Privacy policy: `https://liberation-data.com/mail/privacy/`
   - Terms of service: optional (none yet)
   - Authorised domains: `liberation-data.com`
   - Developer contact email: the address the privacy policy gives
3. **Data Access**: add `https://www.googleapis.com/auth/gmail.modify` and no other scope; paste section 2 as its
   justification.
4. **Clients**: one OAuth client of type Desktop app; its `client_secret.json` is the file the app reads. Check no
   leftover web clients or other scopes are on the project.
5. **Audience**: user type External. Publishing status **In production** (Publish app). Until verified, people see
   the unverified-app screen and the project is capped at 100 users; test users stay useful for the demo account.
6. **Pages**: check both pages load without signing in, name the app exactly as the consent screen does, and the
   privacy policy has the Limited Use statement (it does).
7. **Video**: upload the section 4 video to YouTube, unlisted.
8. **Verification Center**: submit, with section 1 as the description, section 2 as the justification, the video
   link, and section 3 where the form asks about data handling and the security assessment. Answer Google's emails
   from the developer contact address; they often ask for a changed video or wording.

## Reviewer access

Reviewers install the latest GitHub pre-release of Liberation Mail (https://github.com/liberation-data/mail/releases) and sign in with a Google account of their own; the app's sign-in uses the submitted client.
