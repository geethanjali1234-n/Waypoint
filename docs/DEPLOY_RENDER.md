# Deploying Waypoint on Render for Free Team Testing

Waypoint runs as two Render services defined in [`render.yaml`](../render.yaml):

| Service | What it is | URL |
|---|---|---|
| `waypoint-backend` | Spring Boot API built from `backend/Dockerfile` | Render assigns this after the first deploy. |
| `waypoint-frontend` | React static site built from `frontend/` | Render assigns this after the first deploy. |

MongoDB Atlas remains the database and Cloudflare R2 remains the document store. Neither is created, migrated, or changed by this deployment.

## Before creating a release branch

The current working tree contains unrelated mobile, APK, MyHR profile, and documentation changes. Do not create the release branch in this dirty checkout.

1. Keep this checkout unchanged and create a separate clean Git worktree at the current committed `HEAD`.
2. In the clean worktree, verify that `release/production` does not already exist locally or on `origin`.
3. Create `release/production` there, apply only `render.yaml` and this runbook, and stage only those two files.
4. Inspect `git diff --cached` for URLs, credentials, APKs, Android files, MyHR changes, or untracked docs. If any appear, unstage them before committing.
5. Commit the deployment-only change. Do not push until it has been reviewed.

## Render dashboard setup

1. Rotate any credentials previously exposed in repository history. Generate a new JWT secret, MongoDB user/password, R2 API token, and mail-provider app password. Never add them to Git.
2. In MongoDB Atlas, allow Render network access as required by your Atlas policy. Do not alter database records for this team-test deployment.
3. In Render, sign in with the GitHub account that can access this repository, then choose **New → Blueprint**.
4. Select the repository and the reviewed `release/production` branch. Render reads `render.yaml` and creates the free backend web service and frontend static site.
5. Enter the backend secrets in Render Environment:

   | Variable | Required for this Blueprint |
   |---|---|
   | `JWT_SECRET` | Yes |
   | `MONGODB_URI`, `MONGODB_DATABASE` | Yes |
   | `R2_ACCOUNT_ID`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`, `R2_BUCKET_NAME`, `R2_ENDPOINT` | Yes; R2 is enabled |
   | `MAIL_HOST`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM_ADDRESS` | Yes; mail is enabled |
   | `OPENWEATHER_API_KEY`, `CLAUDE_API_KEY` | Optional |
   | `CLAUDE_TIMESHEET_OCR_API_KEY` | Optional; Timesheet OCR's own Claude key. Unset, OCR uses `CLAUDE_API_KEY` |

   Keep `MAIL_FROM_NAME` optional. Do not put any secret in `render.yaml`, frontend source, or GitHub.

6. Create the Blueprint and let both services deploy once. From each service overview page, copy the actual Render-assigned `onrender.com` URL.
7. In the **backend** service's Environment tab, set:
   - `APP_FRONTEND_URL` to the actual frontend URL.
   - `CORS_ALLOWED_ORIGINS` to the same actual frontend URL.
8. In the **frontend** static site's Environment tab, set `VITE_API_BASE_URL` to the actual backend URL followed by `/api`. Set `VITE_GEOAPIFY_API_KEY` only if address autocomplete is needed.
9. Save the backend environment and deploy it. Save the frontend environment and manually redeploy it, because Vite embeds `VITE_API_BASE_URL` at build time.
10. Verify `<backend-onrender-url>/health` returns HTTP 200. Then open the frontend URL and test sign-in, a protected API request, direct navigation to a nested route, email delivery, and R2 document upload/download.

## Mobile APK after web testing

The web launch does not require a new APK. If an APK is later needed, build it with the actual backend API URL and actual frontend URL only after the web deployment has passed verification. Keep Android live-reload/LAN configuration out of the release commit.

## Notes

- The free backend can sleep after inactivity; the first request after sleep can be slow.
- `PAYROLL_READINESS_AUTOMATIC_REMINDERS_ENABLED` remains `false` for this shared-database team test.
- `VITE_UPDATE_BASE_URL` and `VITE_MOBILE_API_BASE_URL` are not required for the browser-hosted team-test site.

## Organizations sending email from their own Google account (optional, off by default)

Each organization's Company Admin can connect its own authorized Gmail or Google Workspace account so organization notifications are sent through that sender. The feature is **off** unless `GOOGLE_EMAIL_ENABLED=true`. In production platform mode, a missing, revoked, or invalid organization connection causes a safe email-delivery failure while the in-app notification and business operation remain; it does not fall back to SMTP or `waypointmyhr@gmail.com`. These variables are **not** in `render.yaml`; add them by hand under **waypoint-backend -> Environment** only when ready. Full setup and test steps: `docs/GOOGLE_OAUTH_PILOT_CHECKLIST.md`.

| Variable | What it is |
|---|---|
| `GOOGLE_EMAIL_ENABLED` | `true` to switch the feature on. Leave unset or `false` otherwise. |
| `GOOGLE_PLATFORM_SENDER_ENABLED` | `true` to enable global platform transactional mail through Gmail API. |
| `GOOGLE_PLATFORM_SENDER_ADDRESS` | Must be exactly `waypointmyhr@gmail.com` when enabled. |
| `GOOGLE_OAUTH_CLIENT_ID` | OAuth client ID (secret store) |
| `GOOGLE_OAUTH_CLIENT_SECRET` | OAuth client secret (secret store only; never commit or paste it anywhere) |
| `GOOGLE_OAUTH_REDIRECT_URI` | `<backend URL>/api/oauth/google/callback`, for example `https://waypoint-backend.onrender.com/api/oauth/google/callback`. It must be **exactly** the redirect URI listed on the Google OAuth client. The application refuses to start if the path is not exactly `/api/oauth/google/callback`, or if the address is `http://` on a public host. |
| `GOOGLE_TOKEN_ENCRYPTION_KEY` | Base64 of 32 random bytes, generated for this environment, backed up in the secret store. Losing it makes stored connections unreadable (organizations would reconnect). |
| `GOOGLE_TOKEN_ENCRYPTION_KEY_ID` | Optional label for the key (default `v1`). |

Also required when the feature is on:

- `APP_FRONTEND_URL` must be the public **https** address of the frontend (the address admins sign in at, exactly: `https://x` and `https://www.x` are different to the browser, and the sign-in token is stored per address). The application refuses to start otherwise, so admins are never sent back to a local address after connecting.
- `MAIL_ENABLED` must be `true` for organization emails to be tried through Google.
- The callback is a plain browser redirect to the **backend**, so the backend must be reachable from the admin's browser at the address used in `GOOGLE_OAUTH_REDIRECT_URI`. On the free plan the first request after sleep takes about 30-60 seconds.
- The MongoDB user must be allowed to create indexes (the connection indexes are created at startup when the feature is on).

Google Cloud: enable Gmail API; create an External OAuth Web application client; configure public home, privacy, and terms URLs; request only `openid`, `email`, and `https://www.googleapis.com/auth/gmail.send`; and add this exact production redirect URI: `https://api.waypoint-hr.com/api/oauth/google/callback`. `gmail.send` is sensitive, so complete Google verification before broad external use.

Organization authorization: a Company Admin opens **Organization Settings -> Email & Sender**, selects **Connect Google Account**, authorizes the organization's sender account, and uses the test-email action. A registered Organization Email alone is not authority to send; non-Google providers need a Gmail/Workspace sender authorized to send as that address. A WayPoint Admin authorizes the separate `waypointmyhr@gmail.com` platform account for global OTPs, password resets, registrations, and invitations only.

Rollback: set `GOOGLE_PLATFORM_SENDER_ENABLED=false` to disable platform transactional Gmail, or `GOOGLE_EMAIL_ENABLED=false` to disable organization Gmail routing, then restart/redeploy. Preserve `GOOGLE_TOKEN_ENCRYPTION_KEY`, `GOOGLE_TOKEN_ENCRYPTION_KEY_ID`, and stored connection records so encrypted authorizations remain recoverable on re-enable.

## Wavy (Claude) chat

Wavy has one answering system: Claude, through the agent, using each user's own role-limited Waypoint tools. There is no per-organization activation step: Wavy is available to authenticated Company Admin, HR and Employee users wherever external processing is authorized centrally (below). When it is not authorized, or Claude cannot answer, Wavy says so honestly; no other system answers in its place. Set these under **waypoint-backend -> Environment** (none is in `render.yaml`):

| Variable | Value | Why |
|---|---|---|
| `MYHR_CHAT_ENABLED` | `true` | Without it the chat endpoint does not exist. |
| `WAYPOINT_MYHR_AGENT_ENABLED` | `true` | Turns on the Claude agent. |
| `CLAUDE_API_KEY` | the workspace key | Set a monthly spend limit on that Anthropic workspace; it is the dollar cap on Render. |
| `WAYPOINT_MYHR_AGENT_CLAUDE_MODEL` | optional, default `claude-haiku-5-5` | The model that understands questions and writes answers (for example `claude-sonnet-5-5`). |
| `WAYPOINT_MYHR_AGENT_APPROVED_ORGANIZATION_IDS` | `*`, or a comma-separated list of organization ids | Centralized external-processing authorization. Set it only once the processing arrangement with Anthropic covers those organizations' employee records; `*` covers every organization, including new ones. Unset means Wavy answers nothing. |
| `WAYPOINT_MYHR_HISTORY_PROVENANCE_KEY` | a random base64 secret of 32+ bytes | Keeps conversation history valid across restarts and Render free-plan spin-downs. |
| `WAYPOINT_MYHR_CHAT_SHARED_DIALOGUE_ENABLED` | `true` (needs the key above) | Keeps follow-up context ("those", "last week") in MongoDB instead of one instance's memory. |

Leave `WAYPOINT_MYHR_AGENT_SPEND_CAP_USD` and `WAYPOINT_MYHR_AGENT_SPEND_LEDGER_FILE` unset on Render: the free plan has no persistent disk, and a cap whose ledger file is missing refuses every request. An organization's recorded opt-out (a revoked Wavy AI decision) always overrides the central setting; a Company Admin records one with `POST /api/myhr/organization-settings/wavy-ai/disable`. Person names need the separate `WAYPOINT_MYHR_AGENT_APPROVED_PERSON_NAME_ORGANIZATION_IDS`, which never accepts `*`.

## Timesheet OCR Claude key

Timesheet OCR (the Claude fallback that reads scanned timesheet uploads the local parser cannot read) can use its own Claude API key, so its usage shows separately from Wavy's in the Claude Console. Set it under **waypoint-backend -> Environment**:

| Variable | Value | Why |
|---|---|---|
| `CLAUDE_TIMESHEET_OCR_API_KEY` | the Timesheet OCR key | Used only by Timesheet OCR. Wavy keeps using `CLAUDE_API_KEY`. |

If `CLAUDE_TIMESHEET_OCR_API_KEY` is unset or blank, Timesheet OCR uses `CLAUDE_API_KEY`, as before. `WAYPOINT_MYHR_TIMESHEET_DOCUMENT_AI_ENABLED=false` still turns the fallback off whatever key is set. At startup the backend log says which key the fallback uses (`Timesheet OCR Claude fallback uses ...`), never the key itself. If Claude refuses the key (HTTP 401 or 403), the upload is still read by the local parser and the log names the key to check.

## Wavy AI request limits and external record processing

These settings matter only where `CLAUDE_API_KEY` is set. None of them is in `render.yaml`; set one by hand under **waypoint-backend -> Environment** only to change its default.

| Variable | Default | Effect |
|---|---|---|
| `MYHR_AI_PER_USER_PER_HOUR` | `60` | Paid Claude general and policy answers per user per hour. |
| `MYHR_AI_PER_ORGANIZATION_PER_HOUR` | `600` | Paid Claude requests per organization per hour, across every path (also the agent and semantic routing). |
| `MYHR_AI_MAX_CONCURRENT` | `8` | General and policy answers in flight at once on one backend instance. |

The limits are counted in memory by each backend instance: they start again after every restart or redeploy, and if the backend is scaled to N instances, up to N times these numbers are admitted. Each limit must be 1 or more, or the backend does not start. A chat request over a limit gets HTTP 429 with `Retry-After`, which the app shows as "Wavy is getting a lot of questions right now"; nothing is sent to Claude for it.

Behaviour changes to check when upgrading:

- **General and policy answers are rate-limited** with the defaults above; before, they had no request limit.
- **Text sent to Claude for a general answer is minimized**: e-mail addresses, phone numbers, employee codes, database ids, links and secrets typed into the question or permitted history are removed first. The local fallback model still receives the original wording.
- **`waypoint.myhr.agent.spend-cap-usd` must be `0` or a positive amount.** A negative or non-numeric value used to mean "no cap" silently and now stops startup. `0` (the default) still means no cumulative dollar cap, and the backend now logs a warning saying so. A positive cap needs `waypoint.myhr.agent.spend-ledger-file`, or every paid Claude request is refused. The ledger is a file on one instance and is lost with Render's ephemeral disk, so also set a spending limit on the Anthropic workspace itself.
