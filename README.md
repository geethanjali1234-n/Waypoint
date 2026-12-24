# Waypoint

Waypoint brings recruiting, professional events and workforce management into one application. Job seekers use the careers portal to find opportunities. Employers manage postings, applicants and events. Organizations use **MyHR** to manage employee records, documents, timesheets and payroll preparation. Waypoint administrators manage the organizations that use the platform.

The React web application and Capacitor mobile clients use a Spring Boot API. MongoDB stores application records. Document storage, outbound email, OCR and AI services depend on the environment and organization settings.

## Contents

- [Workspaces and roles](#workspaces-and-roles)
- [Recruiting and events](#recruiting-and-events)
- [MyHR workflows](#myhr-workflows)
- [Timesheets and payroll readiness](#timesheets-and-payroll-readiness)
- [Wavy and the knowledge base](#wavy-and-the-knowledge-base)
- [Architecture and source map](#architecture-and-source-map)
- [Security and data handling](#security-and-data-handling)
- [Local development](#local-development)
- [Configuration and integrations](#configuration-and-integrations)
- [Testing and delivery](#testing-and-delivery)
- [Troubleshooting](#troubleshooting)
- [Additional documentation](#additional-documentation)
- [Team Responsibilities](#team-responsibilities)

## Workspaces and roles

Start at `/` for the public site, `/careers` for job listings, `/events` for events or `/download` for app links. The [application router](frontend/src/routes/AppRouter.jsx) defines the entry points and role guards. The backend checks access to the requested operation and record.

| Workspace | Starting route | Typical tasks |
| --- | --- | --- |
| Job seeker | `/job-seeker/dashboard` | Maintain a profile and resume, apply for jobs, register for events and follow updates |
| Employer | `/employer/dashboard` | Manage the company profile, openings, applications, events and registrants |
| Employee | `/myhr/employee/dashboard` | Review personal information, request changes, enter hours and follow document requests |
| HR | `/myhr/hr/dashboard` | Manage personal submissions, review assigned work, handle employee requests and view scoped reports |
| Company Admin | `/myhr/admin/dashboard` | Manage the organization, accounts, delegated access, approval queues, payroll readiness and audit history |
| Waypoint Admin | `/waypoint-admin/dashboard` | View the platform dashboard, search organizations and inspect organization records |

Use `/login` for the careers and employer portal and `/myhr/login` for MyHR. An employer account and a MyHR Company Admin account have different permissions. The organization registration flow at `/register/organization` collects company details and verifies a code sent by email. Platform administrators can search and inspect registered organizations. An employee with a delegated assignment may see additional tools for a limited set of employees or actions.

## Recruiting and events

### Job seekers

1. Register at `/register/job-seeker`, verify the account and complete the profile. Add skills, work preferences, location, a profile picture and a resume.
2. Search openings by keyword, location, distance, work mode, date, employment type or salary. Open a listing, apply and follow the application status.
3. Explore events by date, location, type or mode. View details, register, export a calendar entry or cancel a registration.
4. Check the dashboard and notification inbox for application and event updates.

Resume uploads support PDF, DOC and DOCX. The default size limit is 10 MB. Preview support depends on the format. An employer can retrieve an applicant's resume only through an application associated with a posting they own.

### Employers

Register at `/register/employer` and complete the company profile. From the employer workspace, create, edit, close or reopen postings. Review applicants for each job, inspect their application details and update the application status. The dashboard summarizes hiring activity when counts are available.

Employers can also publish online, in-person and hybrid events, configure dates and capacity, edit event information and review registrations. Location search and weather forecasts depend on the configured providers.

## MyHR workflows

### Onboarding, profiles and permissions

- **Accounts.** Authorized administrators create accounts, assign roles and reporting managers, manage welcome emails and activate or deactivate access. A first-login password change may be required.
- **Profiles.** Employees and HR can request changes to their own information. Reviewers compare existing and requested values, inspect the reason and approve or reject the request. The review queue and personal history are separate.
- **Delegation.** Account permissions can grant access to particular operations and employee scopes. Check the scope for each action, including viewing a directory, downloading a document, reviewing a submission and sending a reminder.
- **Organization Settings.** Company Admins manage organization details, branding, payroll cadence, authorized signatures and record retention. The organization contact email remains editable. The former **Email & Sender** card is absent from this page.
- **Audit and retention.** Use audit history to investigate recorded actions. Review the retention preview and affected records before enabling a policy. Use the pause control when appropriate.

### Document requests and signatures

Employees can request documents and track progress. HR and Company Admins handle requests in their assigned queues. A request may require additional information, review, a signature or release before the recipient can download a file.

| Workflow | What to check |
| --- | --- |
| Supporting documents | Verify the employee, organization, document type and access rights before preview or download |
| Offer letters | Review the generated document, required approval, signature and delivery state |
| Form I-983 | Use the dedicated review and signing workflow for the requested form |
| Spreadsheet preview | Use the authorized preview endpoint for supported spreadsheets. The preview is bounded and excludes hidden content |
| Notifications | Follow the request link from the inbox and check the current record before acting |

The document service stores metadata separately from file content. A successful upload alone does not establish identity, approval or release. Avoid deleting an attachment to correct a timesheet discrepancy. Use the correction workflow so the review history remains available.

### Reports and notifications

The Reports workspace includes workforce, employee hours and timesheet views. The available scope depends on the signed-in account. Check the date range, employee scope, filters and pagination before comparing an export with a dashboard. Reporting, payroll readiness and the submissions list can represent different sets of records.

The notification inbox tracks unread items and links to related records. Email is a separate delivery channel. Check the applicable sender configuration and delivery result when diagnosing a missing message.

## Timesheets and payroll readiness

### Enter and review time

1. Choose the period and enter hours manually or import a supported document. Review extracted dates, hours and entry types against the source before submitting. A blank weekday needs explicit input. Use quick fill only for days actually worked.
2. Record explicit zero-hour days, holidays, leave, compensatory time and non-working days accurately. Check weeks that cross a month boundary. A draft can be saved while the supporting document is pending.
3. Attach the required evidence and submit. The server checks document ownership and employee identity. A mismatch requires correction. An eligible unverified document requires individual review, confirmation and a note.
4. Reviewers can inspect details and approve or reject submissions. Use the correction and resubmission flow for errors. Recheck supporting evidence after changes.

**Company Admin controls.** In All Submissions, page selection applies to eligible records on the visible page. Batch approval uses individual review requests. It excludes missing or unmatched evidence, overtime and records that require manual review. Only server-confirmed approvals count as successful. Review the refreshed list before retrying failed decisions.

**Excel export.** The admin submissions export follows the active filters and sort order across pages. It includes employee ID, name, period, hours and status. It excludes internal user IDs and attachments. The browser refuses an export above 5,000 matching rows or 1,000,000 characters of cell data. Narrow the filters if the selection is too large.

### Read the payroll figures

Payroll Readiness tracks coverage, review status and follow-up. It does not calculate pay or issue payments. The payroll month selects the **previous calendar month's** timesheets. For example, select December 2026 to review work from November 1–30, 2026. Check the displayed required period because an employee's start date can shorten it.

| Field | How to interpret it |
| --- | --- |
| Total Hours (Incl. OT) | Work hours from the resolved daily entries. These can include unapproved time |
| Approved Hours | Work hours from approved entries only |
| Overtime | Approved work above the configured daily threshold. These hours are already included in work totals |
| Leave | Accounted separately from worked hours. A documented zero-hour entry can affect leave reporting |
| Coverage | Whether required dates have submissions. An explicit zero can cover a date without adding work hours. Drafts do not satisfy submission coverage |

For overlapping records, the [readiness service](backend/src/main/java/com/waypoint/service/PayrollReadinessService.java) resolves each date using record recency. If the latest entry is rejected, an earlier approved entry can still count. Use the row details to identify missing dates and the next responsible person. Permission to view a row and permission to send reminders are separate checks.

**Example reconciliation.** A month with 21 weekdays, 20 eight-hour workdays and one zero-hour holiday totals 160 work hours. If the submission shows 168, compare each daily entry with the supporting document. Check whether the holiday was recorded as work, whether adjacent-month days were included and whether a correction superseded an earlier entry. Verify the source before approving or requesting a correction.

## Wavy and the knowledge base

Wavy is the MyHR assistant. Its available answers depend on the user's role, organization, permissions and enabled features. It can use authorized records for questions about hours, requests and other HR tasks. When a person or period is ambiguous, clarify the request before relying on the answer.

Knowledge management supports document ingestion, extracted-text review, approval, replacement and activation. Retrieval and grounded chat have separate switches. Organization and document approvals govern external processing. Enabling chat alone does not grant permission to send private records to an external provider.

The backend contains routing, data minimization, answer verification, rate and concurrency controls. Claude, Ollama and Voyage have different roles and configuration. Review [Claude spending configuration](backend/src/main/java/com/waypoint/service/ClaudeSpendConfiguration.java) before enabling paid calls. A zero cumulative cap leaves cumulative spending uncapped. A positive cap requires a usable ledger file. The ledger is local to one instance, so configure provider-side spending limits as well.

## Architecture and source map

The web client uses React 19, React Router, Vite, Axios, React Hook Form and Zod. Capacitor packages the web application for Android and iOS. The backend runs on Java 21 and Spring Boot 4 with Spring Web MVC, validation, Spring Data MongoDB, JWT and BCrypt. Maven manages backend builds and npm manages the frontend.

```text
Browser or Capacitor app
  -> React routes and API clients
  -> Spring controllers and authenticated user resolution
  -> Domain services and authorization checks
     -> MongoDB records and GridFS
     -> Document storage (R2 or a local directory)
     -> OCR, email, location and AI providers when enabled
```

| Start here | What it contains |
| --- | --- |
| [Frontend routes](frontend/src/routes/AppRouter.jsx) and [API clients](frontend/src/api/) | Navigation, role guards, API base URL and requests |
| [Pages](frontend/src/pages/) and [shared components](frontend/src/components/) | Careers, employer and admin pages, forms, navigation, tables and dialogs |
| [MyHR features](frontend/src/pages/myhr/features/) | Workforce screens, document requests, payroll readiness, reports and settings |
| [Controllers](backend/src/main/java/com/waypoint/controller/) and [DTOs](backend/src/main/java/com/waypoint/dto/) | Endpoint mappings, request fields and response contracts |
| [Security](backend/src/main/java/com/waypoint/security/) and [services](backend/src/main/java/com/waypoint/service/) | Identity, authorization, workflows, integrations and scheduled work |
| [Entities](backend/src/main/java/com/waypoint/entity/), [repositories](backend/src/main/java/com/waypoint/repository/) and [storage](backend/src/main/java/com/waypoint/storage/) | Persistence, queries and file access |
| [Backend defaults](backend/src/main/resources/application.yaml) and [configuration classes](backend/src/main/java/com/waypoint/config/) | Environment variables, storage selection and service wiring |
| [Backend tests](backend/src/test/) and [frontend tests](frontend/src/test/) | Regression suites. Some frontend tests live beside their components |

### API guide

These are route prefixes. Consult the controller and DTO for the HTTP method, required role and payload. Some endpoints are conditional on feature flags.

| Area | API paths |
| --- | --- |
| Service status | `GET /health` and `GET /api` |
| Authentication | `/api/auth`, `/api/myhr/auth` |
| Recruiting and events | `/api/jobs`, `/api/events`, `/api/employer/jobs`, `/api/employer/events`, `/api/job-seeker/applications`, `/api/job-seeker/registrations` |
| Accounts and permissions | `/api/myhr/accounts`, `/api/myhr/access`, `/api/myhr/profile-change-requests` |
| Time and reports | `/api/myhr/timesheets`, `/api/myhr/payroll-readiness`, `/api/myhr/reports` |
| Files and approvals | `/api/myhr/documents`, `/api/myhr/document-requests`, `/api/myhr/offer-letter-approvals` |
| Organization and messaging | `/api/myhr/organization-settings`, `/api/myhr/notifications` |
| Wavy and policies | `/api/myhr/chat`, `/api/myhr/knowledge` |
| Platform administration | `/api/waypoint-admin`, `/api/waypoint-admin/organizations` |

## Security and data handling

- Protected requests use JWTs. Passwords use BCrypt. Account verification and password recovery use time-limited codes. Keep signing secrets and development credentials out of source control and logs.
- Resolve the actor from the authenticated request. Validate organization membership, role, delegation, reporting relationship and record ownership for the operation. A visible button or a client-supplied identifier is insufficient authorization.
- Preserve per-record checks during batch actions. Keep evidence access, employee identity verification, manual review and approval separate. A reviewer must never approve their own entry.
- MongoDB stores business records. GridFS supports resume and file storage. MyHR documents use a binary storage provider with metadata in MongoDB. Back up metadata and file content together and restrict access to both.
- Use synthetic records for tests, demos and screenshots. Keep employee attachments, payroll exports, credentials, OAuth tokens and private configuration out of commits, issue reports and CI logs.

## Local development

### Prerequisites

Use JDK 21, Node.js 24 with npm, Git and an isolated MongoDB instance. The repository includes the Maven wrapper. Install Tesseract with English language data for local scanned-document testing. Confirm that `tesseract --version` works in the backend process environment.

### Start the API

From the repository root, open PowerShell and use a fresh local database. The following settings apply to the current terminal. They disable real email, automatic reminders, development credential output and cloud document storage.

```powershell
Set-Location backend
$env:MONGODB_URI = "mongodb://127.0.0.1:27017/waypoint_local"
$env:MONGODB_DATABASE = "waypoint_local"
$env:SERVER_ADDRESS = "127.0.0.1"
$env:SERVER_PORT = "8081"
$key = New-Object byte[] 48
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($key)
$rng.Dispose()
$env:JWT_SECRET = [Convert]::ToBase64String($key)
$env:R2_ENABLED = "false"
$env:DOCUMENT_LOCAL_STORAGE_ROOT = Join-Path $env:LOCALAPPDATA "Waypoint-Dev\documents"
$env:MAIL_ENABLED = "false"
$env:GOOGLE_EMAIL_ENABLED = "false"
$env:GOOGLE_PLATFORM_SENDER_ENABLED = "false"
$env:MYHR_DEV_CREDENTIALS_ENABLED = "false"
$env:MYHR_DEV_PROVISIONING_ENABLED = "false"
$env:EXPOSE_DEV_OTP = "false"
$env:ORGANIZATION_REGISTRATION_DEV_OTP_ENABLED = "false"
$env:PAYROLL_READINESS_AUTOMATIC_REMINDERS_ENABLED = "false"
$env:DOCUMENT_REQUEST_REMINDERS_ENABLED = "false"
$env:MYHR_CHAT_ENABLED = "false"
.\mvnw.cmd spring-boot:run
```

On macOS or Linux, set the equivalent environment variables, choose a local document directory and run `./mvnw spring-boot:run` from `backend/`. Use a private random signing secret. Regenerating it invalidates tokens issued with the previous key.

Check [the local health endpoint](http://127.0.0.1:8081/health). A healthy API does not prove that a mail provider, object store or AI service is reachable. The startup example does not create accounts or deliver verification emails. Use an isolated test account or a controlled mail sandbox for authenticated workflows.

### Start the web client

In a second terminal from the repository root, run the following commands.

```sh
cd frontend
npm ci
npm run dev -- --host 127.0.0.1
```

Open [the local web app](http://127.0.0.1:5173) or the address Vite prints. The [Vite proxy](frontend/vite.config.js) forwards `/api` to `http://127.0.0.1:8081`. Leave `VITE_API_BASE_URL` unset to use that proxy. For a separate backend, include `/api` in the URL and allow the exact client origin in the backend configuration.

### Android and iOS

Check [Capacitor configuration](frontend/capacitor.config.json) and the selected API target before building. A phone's loopback address points to the phone. Use a reachable test API for device testing. Keep production credentials out of client builds.

From `frontend/`, run `npm run build:mobile` to build and sync the web assets. Use `npm run cap:android` or `npm run cap:ios` to open the native project with its platform tools. Android builds require Android Studio and an SDK. iOS builds require macOS and Xcode. Review the [mobile scripts](frontend/scripts/) before switching between live and standalone modes or building an APK.

## Configuration and integrations

The table lists common settings. Check [application.yaml](backend/src/main/resources/application.yaml), [render.yaml](render.yaml) and the target environment before making changes. Repository defaults and deployed settings can differ. Treat all `VITE_*` values as public browser configuration.

| Capability | Settings and behavior |
| --- | --- |
| Database and authentication | `MONGODB_URI` (or `MONGODB_URL`), `MONGODB_DATABASE`, `JWT_SECRET` and `JWT_EXPIRATION_MS`. Use a separate database and signing key per environment |
| Networking | `SERVER_ADDRESS`, `SERVER_PORT`, `APP_FRONTEND_URL` and `CORS_ALLOWED_ORIGINS`. Use `VITE_API_BASE_URL` for the web API and `VITE_MOBILE_API_BASE_URL` where appropriate |
| Document storage | Set `R2_ENABLED=false` for local storage. R2 uses `R2_ACCOUNT_ID`, `R2_BUCKET_NAME`, `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY` and the configured endpoint. The default multipart file and request limits are both 10 MB |
| SMTP | `MAIL_ENABLED`, `MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`, `MAIL_FROM_ADDRESS`, `MAIL_FROM_NAME` and `MAIL_AUTHORIZED_SENDER_DOMAINS` |
| Google email | `GOOGLE_EMAIL_ENABLED`, `GOOGLE_PLATFORM_SENDER_ENABLED`, OAuth client settings, redirect URI and token encryption key. Global and organization mail have distinct sender rules. Organization-bound delivery can require a valid organization grant |
| Payroll and reminders | `PAYROLL_READINESS_CUTOFF_DAY`, `PAYROLL_READINESS_STANDARD_WORKDAY_HOURS`, `PAYROLL_READINESS_REQUIRE_WEEKEND_COVERAGE`, `PAYROLL_READINESS_ZONE_ID` and `PAYROLL_READINESS_AUTOMATIC_REMINDERS_ENABLED`. Document reminders use `DOCUMENT_REQUEST_REMINDERS_ENABLED` and their own schedule |
| Document extraction | PDF and Office parsers handle supported structured files. Tesseract handles scanned content. Review `CLAUDE_TIMESHEET_OCR_API_KEY` and provider authorization before enabling external extraction |
| Assistant and knowledge | `MYHR_CHAT_ENABLED`, `MYHR_AI_PRIMARY_PROVIDER`, `CLAUDE_API_KEY`, `OLLAMA_BASE_URL`, `VOYAGE_API_KEY`, `MYHR_KNOWLEDGE_*` and `MYHR_CHAT_KNOWLEDGE_*` control separate capabilities. Review provider data flows and cost limits before use |
| Locations and weather | `OPENWEATHER_API_KEY` for forecasts, `GEOCODING_USER_AGENT` for Nominatim and `VITE_GEOAPIFY_API_KEY` for client-side address lookup |

Keep database initialization, storage migrations and account provisioning disabled unless you are deliberately running the corresponding operation in an approved environment. Check the target database and storage bucket before enabling any migration or scheduled job.

## Testing and delivery

### Run checks

Use isolated test resources. Run the backend and frontend commands from their respective directories.

| Directory | Command | Purpose |
| --- | --- | --- |
| `backend/` | `./mvnw -B test` or `.\mvnw.cmd -B test` on Windows | Spring, controller, service, authorization and persistence tests |
| `frontend/` | `npm ci` | Install the locked dependencies |
| `frontend/` | `npm test -- --run` | Complete Vitest suite, including React Testing Library checks |
| `frontend/` | `npm run lint` | ESLint checks |
| `frontend/` | `npm run build` | Production web bundle in `frontend/dist/` |

For a focused frontend run, use `npm test -- src/test/pages/myhr/TimesheetsPage.test.jsx --maxWorkers=1`. For review-sensitive changes, exercise the allowed and denied paths, including cross-organization access, self-approval, missing evidence, identity mismatch and failed-decision retry. Use synthetic attachments and mock external services.

### GitHub Actions and Render

[Production CI](.github/workflows/production-ci.yml) runs on pull requests targeting `production` and pushes to `production`. Its backend job uses Java 21 and Maven. Its frontend job uses Node 24, installs locked dependencies, runs the suite and builds the client. Verify both jobs on the proposed commit before merging.

The [Render Blueprint](render.yaml) tracks `production` and uses commit-triggered automatic deployment. A push can start deployment while CI is still running. Check CI and Render independently.

- **Backend.** The service uses plan `1c-2g` (1 CPU, 2 GB RAM), the [production Dockerfile](backend/Dockerfile), Java 21 and Tesseract. The Blueprint filters builds by backend paths. Health checks use `/health`.
- **Frontend.** Render builds from `frontend/` using `npm ci && npm run build`, publishes `dist` and rewrites client routes to `/index.html`.
- **Release verification.** Compare the deployed SHA with the intended commit. Check public pages, static assets and backend health. Use isolated accounts for authenticated tests. Never approve employee time, export payroll records or send real reminders as a smoke test.

## Troubleshooting

| Symptom | First checks |
| --- | --- |
| API fails to start | Confirm Java 21, database connectivity, the signing secret and the selected object storage provider |
| Browser cannot reach the API | Verify the backend port, Vite proxy, API URL and allowed origin. Restart Vite after changing client variables |
| Document import has incorrect hours | Compare the original calendar, month boundaries, zero days and entry types with the saved daily rows before approval |
| Readiness differs from the timesheet total | Confirm the payroll month, required dates, approval status, overlapping corrections and work versus leave classification |
| An email did not arrive | Identify whether the message uses a platform or organization sender. Check delivery settings and grant status without exposing tokens |
| A deployment appears stale | Check the tracked branch, service build filters, deployment SHA and the latest CI run |

## Additional documentation

- [Render deployment guide](docs/DEPLOY_RENDER.md)
- [Google OAuth pilot checklist](docs/GOOGLE_OAUTH_PILOT_CHECKLIST.md)
- [Employer job posting guide](docs/Employer_Job_Posting_Detailed_Guide.md)
- [Wavy evaluation authoring guide](docs/wavi-eval/AUTHORING_GUIDE.md)
- [Wavy mascot documentation](docs/WAVY_MASCOT.md)

## Team Responsibilities

The following credits cover the original shared platform, employer and job seeker work.

### Shared Platform and Security

#### Sai Pragna Paduchuri — Authentication, Authorization, Email Notifications, and In-App Notifications

Implemented the cross-cutting security and communication foundation used by both job seeker and employer portals:

- Job seeker and employer registration flows
- Email-verification OTP generation, persistence, expiration, and verification
- Login workflow and role-based dashboard redirection
- BCrypt password hashing
- JWT creation, validation, request interception, and current-user resolution
- Role-based and ownership-based authorization support
- Change-password and forgot/reset-password workflows
- SMTP configuration and reusable branded HTML email templates
- Application and event email-notification orchestration
- MongoDB-backed in-app notification creation and retrieval
- Unread counts, mark-as-read, and mark-all-as-read operations
- Job seeker and employer notification pages and notification-menu integration
- Shared authentication pages, API integration, protected routing, validation, and error handling

### Employer-Side Team

#### Geethanjali Nalla — Employer Home, Profile, and Event UI Contributions

Implemented and contributed to the employer-facing presentation and account-management experience:

- Employer home/dashboard page and summary-card presentation
- Dashboard views for jobs, applications, events, and registrations
- Employer profile page
- Company information viewing and editing
- Employer layout integration and profile navigation
- Event-management UI contributions, including visual structure, forms, tables, and responsive presentation

#### Jhansi Nalla — Job Postings and Application Management

Implemented the end-to-end employer recruiting workflow:

- Employer job-posting list and management page
- New job-posting form and generated job-code workflow
- Job editing, closing, and reopening
- Job search, status filtering, and pagination
- Job attributes including skills, salary, location, employment type, work mode, experience level, deadlines, and resume requirements
- Applicant list for each employer-owned job
- Applicant-detail page
- Resume preview and download from an application
- Application-status management
- Ownership checks that restrict job and applicant access to the correct employer
- Integration between job posting, job seeker applications, notifications, and dashboard counts

#### Arun — Events and Event Registration Management

Implemented the end-to-end employer event-management workflow:

- Employer event list and management page
- Event creation and editing forms
- Online, in-person, and hybrid event configuration
- Event scheduling, venue, meeting-link, capacity, deadline, and description fields
- Event closing and reopening
- Event search, status filtering, and pagination
- Employer event-registrant lists
- Event ownership and registrant-access enforcement
- Event registration counts and dashboard integration
- Coordination with job seeker registration, cancellation, weather, email, and in-app notification workflows

### Job seeker-Side Team

#### Mahesh and Giridhar — Job seeker Profile, Edit Profile, and Events

Implemented the job seeker professional-profile and event experience:

- Job seeker profile view
- Job seeker edit-profile form
- Personal information, contact details, skills, preferred roles, employment preferences, and salary preferences
- Profile-picture upload, display, replacement, and removal
- Resume upload and profile resume management
- Job seeker event discovery page
- Event search and filtering by keyword, location, distance, date, type, and mode
- Event detail presentation
- Event registration and cancellation workflows
- Registered-events tracking and calendar export integration
- Event weather and location information presentation

#### Vasavi and Manikumar — Job seeker Home and Careers

Implemented the job seeker dashboard and job-discovery experience:

- Job seeker home/dashboard page
- Profile-completion and summary presentation
- Recommended job and event information
- Application and registration dashboard metrics
- Careers/job discovery page
- Keyword, city, distance, date, employment-type, work-mode, and salary filtering
- Closest-first job ordering and results counts
- Job list and job-detail views
- Job-application form and submission workflow
- Application tracking integration
- Hiding jobs that the job seeker has already applied to
- Careers navigation, responsive layout, empty states, and loading/error presentation
