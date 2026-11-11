# Gmail OAuth and draft creation

The conversation email card can connect the current Stream Agent user to their own
Gmail account and create a draft containing the complete subject and body. After
a successful save, a new tab/window navigates to the Gmail draft folder. The UI
reserves it synchronously on the save click before waiting for API responses,
then navigates it only after a successful receipt. The conversation stays open.
Failed saves close the placeholder; a blocked or manually closed popup gets a
manual new-tab link without repeating draft creation. Browser settings control
whether the new browsing context is a tab or a window and whether it gets focus. The user
can open Gmail to edit the draft, or explicitly preview and confirm direct sending
in the conversation. No Agent send tool is installed. The local mailto fallback remains. Gmail uses API draft creation; the old compose
link is no longer displayed because long URLs silently dropped the body.

## Google configuration

Enable Gmail API in the Google Cloud project. Create a Web application OAuth client,
configure its consent screen and authorize `https://www.googleapis.com/auth/gmail.compose`.
For this local/test deployment, register the exact redirect URIs below. Use separate
OAuth clients/projects and remove development callbacks for public production deployment:

- `https://agent.aias.eu.org/api/login/google/callback`
- `http://localhost:18080/api/login/google/callback`
- `http://127.0.0.1:18080/api/login/google/callback`

Only register local callbacks that you use. Authorization must start and finish at
the same origin because it is bound to the current login session. Other HTTP IP
addresses can still log in but cannot initiate Gmail OAuth unless an appropriate
Google-accepted redirect is configured. The callback path differs from the initial
proposal to stay inside the existing `/api/login` HttpOnly cookie boundary.

In Testing, add the actual Google account under test users. Google may limit the
lifetime of testing refresh tokens; public distribution with restricted Gmail
scopes may require verification. A browser's existing Google login does not replace
consent. `gmail.compose` also permits sending at Google; the integration deliberately
exposes draft creation and explicitly confirmed user sending.

## Deployment configuration

Set `AGENT_GOOGLE_CLIENT_ID`, `AGENT_GOOGLE_CLIENT_SECRET`,
`AGENT_GOOGLE_REDIRECT_URIS` (comma-separated exact URIs) and
`AGENT_GOOGLE_ENCRYPTION_KEY` (base64-encoded 32 random bytes). Empty configuration
keeps the feature unavailable. Store these in the deployment secret configuration,
not Git. Keep the encryption key stable and back it up with the database: replacing
it makes saved refresh tokens unreadable and requires users to reconnect.

## API and ownership

| Endpoint | Behavior |
|---|---|
| GET /api/login/google/status | Configured and connected state for the signed-in user |
| POST /api/login/google/start | Start OAuth with one-use state, PKCE and a ten-minute deadline |
| GET /api/login/google/callback | Exchange authorization code and save encrypted refresh token |
| POST /api/login/google/drafts | Create draft with operationId, subject, body |
| POST /api/login/google/disconnect | Delete local credentials and pending authorization flows |

Mutations require the existing login cookie, CSRF proof and an accepted same-origin
page. Authorization state is bound to the login session and account. Tokens are
AES-256-GCM encrypted with authenticated tenant/user ownership; they never reach
model context or browser storage. Only fixed Google token and Gmail endpoints are
called, with bounded response sizes and timeouts. Account authorization is separate
from the platform's primary login; Google OAuth here does not sign users into Stream Agent.

Draft creation keeps a durable per-account operation receipt. Reusing the same ID
and content returns the original draft; changing content conflicts. A request that
may have reached Google remains uncertain and is not automatically replayed. Check
the authorized Gmail account's draft folder in this case. A new operation ID is a new
request, including after refreshing the page; inspect uncertain results before trying
again. The current UI operation ID survives repeated clicks, not browser reloads.

Disconnect removes local access; revoke the app in Google Account permissions to
also withdraw the Google grant. Draft receipts retain only identifiers and request
hashes, not mail bodies, with a hard cap of 4096 operations per account. Lifecycle
cleanup and uncertain-write reconciliation are not yet exposed as management APIs.

The additive versioned migration `V88__google_gmail.sql` installs three tables.
No existing data is deleted.

## Invalid responses and safe retry

Gmail requests explicitly accept JSON and reject redirects, HTML and malformed
response bodies. Session checks time out after 10 seconds; draft requests after
45 seconds. If a draft request receives an invalid response or loses its connection,
the UI preserves its operation ID and reports an uncertain outcome. Retrying in
the same card uses that ID; it never automatically starts another draft operation.
Only status, response type and a proxy request identifier are logged for diagnosis;
HTML bodies, credentials and email content are not logged.

The authenticated status response includes up to ten recent draft operation states
and creation timestamps for the current account, without subjects, bodies or tokens.
STARTED means no successful receipt has been recorded; DONE means a draft identifier
was recorded. Neither state proves delivery of an email. Upstream failures log only
phase, HTTP status and bounded error category.

`POST /api/login/google/check` explicitly refreshes the current account's Google
access token and performs a read-only Gmail draft-list request. It requires the
same login cookie, Origin and CSRF proof as other actions. Its response exposes
only reachability, upstream HTTP status and bounded structured reason codes;
no draft IDs, subjects, bodies, Google error messages or tokens are returned.
It is not called automatically during page rendering and never creates a draft.

## Direct sending from the conversation

Select **通过 Gmail 直接发送**, enter recipients and optional Cc, then select
**预览并确认邮件**. The backend reads the actual Google account email and returns
an account-owned frozen preview. Review sender, recipients, subject and complete
body before selecting **确认发送邮件**. No new window is needed for direct sending.
This never sends automatically when the Agent generates an email.

- `POST /api/login/google/send/prepare`: operationId, to/cc arrays, subject, body.
  Maximum 20 recipient entries, simple ASCII mailbox addresses, 998-character
  subject and 250000 UTF-16 body units. Display-name address syntax and Bcc are not supported.
- `POST /api/login/google/send/confirm`: only operationId and confirmationToken.
  A 15-minute preview is bound to the current platform tenant/user and Google
  connection. The caller cannot replace content or change the frozen From address.
- Preparation uses read-only Google profile access. Sending calls `users.messages.send`
  using the existing `gmail.compose` permission; no additional scope is requested.
- SQL CAS moves PREPARED to STARTED before contacting Google. Concurrent or repeated
  confirmations cannot submit another write. SENT replays the recorded message/thread IDs.
- A lost receipt leaves STARTED/unknown. **核对发送回执** rechecks the same intent and
  does not send again. Check Gmail Sent before creating any new operation. There is
  no automatic reconciliation/search or exactly-once guarantee from Google.
- Recipient and body are encrypted at rest while pending and cleared after a
  successful send. Unknown and abandoned preparations retain encrypted content;
  automatic retention cleanup is not yet implemented. Per-account storage is bounded.
- Current UI intent identity survives retries in the same mounted email card;
  refreshing or reopening creates a new intent. Explicitly confirming that new
  intent can send another email. Do not reopen to work around unknown status.

The additive `V89__google_mail_delivery.sql` migration creates a separate send ledger;
existing draft records and authorizations remain intact. APIs use the existing login
cookie, same-origin/CSRF validation, and account isolation. Credentials, mail contents
and confirmation tokens are not logged or exposed to models. Sends require a user
click and are not added to the model tool registry.

## Verified Send mail as addresses

In Gmail settings → Accounts and Import → Send mail as, add the desired address
and complete Google's verification first. The platform does not create aliases or
handle their SMTP credentials. In the direct-send panel, select **授权读取代发地址**
when prompted. This explicitly requests `gmail.settings.basic` alongside the
existing compose grant; ordinary Gmail connection still requests only compose.
Google's settings scope permits more than read access, but this integration calls
only the read-only sendAs list endpoint and exposes no settings mutation API.

`GET /api/login/google/senders` returns the authorized account's primary address
and verified (`accepted`) aliases. Missing settings permission returns the primary
address with `requiresAuthorization=true`, preserving existing primary sending.
Other list failures do not allow unverified aliases. Select an address in
**邮件发件地址** before preparing the mail; changing it invalidates the preview.
`POST .../send/prepare` accepts optional `from`; omitted means the primary mailbox.
The requested address enters the idempotency fingerprint, the encrypted preview
freezes both the primary account and selected sender, and confirmation rechecks
alias verification before reserving the provider write. Removed or unverified
aliases cannot send, and reconnection/account changes invalidate old preparations.
Existing pre-alias primary preparations and receipt fingerprints stay compatible.

## Account mail settings

Open `/settings/mail` (**账号 → 邮箱与发送** in the conversation sidebar).
This standalone page restores the current login cookie without opening a chat
Session or acquiring a message writer. It manages Gmail connection, explicit
alias-scope consent, verified senders, default sender, and the most recent 30
send-operation receipts. OAuth completion returns to this page. If the platform
login expired, the page links to normal account login and returns here afterward.

- `GET /api/login/google/preferences` reads the current tenant/user's default
  sender and revision. `POST` with `{defaultSender,expectedRevision}` saves a
  verified address or empty string (primary), with optimistic concurrency.
- `GET /api/login/google/deliveries?limit=30` returns bounded recent metadata
  only: operation ID, status, timestamp and provider message/thread receipts.
  STARTED is shown as UNKNOWN, expired unsubmitted previews as EXPIRED.
  There is no automatic retry/send action on this settings page.
- Defaults are server-persisted in the additive `V90__google_mail_preferences.sql`
  table. A changed Google connection invalidates the old preference. Each new
  mail card reads the account default; manual sender changes take precedence,
  and an unavailable default must be explicitly changed before preparing mail.
  The API's omitted `from` retains its original primary-sender semantics.
- Settings requests carry `X-Mail-Account` derived from the authenticated browser
  session. The backend checks it against the actual cookie account, in addition
  to existing Origin/CSRF and per-account ownership. Another tab changing login
  cannot silently write the old screen's settings into a different account.

The mail card keeps only draft creation, sender/recipient selection, preview and
confirmation, with links to this settings page. It no longer owns connection,
disconnection or expanded Google-consent configuration.

## Send dialog

The generated email shows a direct **发送邮件** action. It opens a modal containing
sender, recipients, Cc, subject and complete body, followed by frozen preview and
explicit send confirmation. Native dialog focus containment, Escape and a close
button keep keyboard/mobile operation accessible. Pending requests continue asynchronously when the dialog is dismissed;
closing and reopening preserves the same preparation and operation ID. Closing does
not send or cancel a provider operation. Draft creation remains a separate action.

发送请求异步执行；处理中允许关闭弹框继续使用页面，邮件按钮显示后台状态。重新打开沿用原操作与确认信息，不重新发送；关闭弹框不取消已提交的 Gmail 请求。

Opening the send dialog does not wait for Google: recipients, body preview and
primary sender remain usable while aliases load. Sender metadata is reused for
60 seconds within the same mounted mail card; a refresh action reloads it.
Preferences and aliases load concurrently. Only simultaneous login-session reads
are coalesced (no persistent session cache). Server-side confirmation still
revalidates account identity and verified sender permissions before sending.
