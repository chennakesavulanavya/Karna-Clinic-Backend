# Karna Clinic — Backend

Production Spring Boot REST API powering **Karna Clinic**, a full-stack online healthcare consultation platform built with Java 17, Spring Boot 3.5, Spring Security, PostgreSQL (Supabase), Razorpay Payments, Google Calendar / Google Meet OAuth 2.0, Supabase Storage, Brevo Email, and Meta WhatsApp Cloud API.

- **Live Frontend:** [https://www.karnaclinic.com/](https://www.karnaclinic.com/)
- **Frontend Repository:** [Karna-Clinic-Frontend](https://github.com/chennakesavulanavya/Karna-Clinic-Frontend)
- **Author:** [chennakesavulanavya](https://github.com/chennakesavulanavya)

---

## Table of Contents

- [Overview & Responsibilities](#overview--responsibilities)
- [Technology Stack & Verified Versions](#technology-stack--verified-versions)
- [Architecture](#architecture)
- [Maven Project Structure](#maven-project-structure)
- [Layer Responsibilities](#layer-responsibilities)
- [API Reference](#api-reference)
- [Authentication & Authorization](#authentication--authorization)
- [Database Architecture & Entity Relationships](#database-architecture--entity-relationships)
- [Appointment Booking & Payment Workflow](#appointment-booking--payment-workflow)
- [Google OAuth 2.0 & Google Meet Integration](#google-oauth-20--google-meet-integration)
- [Email & WhatsApp Notifications](#email--whatsapp-notifications)
- [Environment Variables](#environment-variables)
- [Local Setup](#local-setup)
- [Maven Build & Test Commands](#maven-build--test-commands)
- [Database Setup & Migrations](#database-setup--migrations)
- [Deployment (Render)](#deployment-render)
- [Health Check](#health-check)
- [Security Practices](#security-practices)
- [Known Limitations & Future Improvements](#known-limitations--future-improvements)
- [Related Links & Author](#related-links--author)

---

## Overview & Responsibilities

The backend serves as the single authoritative boundary for all clinic workflows:

- **Booking & Slot Integrity:** Authoritative server-side doctor validation, `Asia/Kolkata` schedule enforcement, fee lookup from PostgreSQL, and `PESSIMISTIC_WRITE` Doctor-row locking to prevent double bookings.
- **Payment Processing & Verification:** 3-phase concurrency-safe Razorpay order creation, HMAC-SHA256 checkout signature verification, and raw-byte HMAC-SHA256 webhook reconciliation.
- **Google Calendar & Google Meet Lifecycle:** Encrypted OAuth 2.0 credential storage, automatic access-token refresh, deterministic Calendar event creation (`conferenceDataVersion=1`, `hangoutsMeet`), bounded retries via `MeetingRetryScheduler`, cancellation cleanup, rescheduling, and admin recovery for `FAILED_PERMANENT` bookings.
- **Notifications:** Independent Brevo email and Meta WhatsApp Cloud API delivery with per-channel leases, exponential backoff, retry bounds, and appointment reminders.
- **Private Medical Reports:** Magic-byte file validation, Supabase Storage private bucket uploads, independent patient email OTP verification (`X-Report-Token`), and short-lived authorized access URLs.
- **Digital Prescriptions:** Authoring, capability-token viewing, and iText PDF generation.
- **Authentication & RBAC:** Stateless HMAC-SHA256 `v2` Bearer tokens with per-request PostgreSQL active/role re-verification.

> **Feature Status Note:** All core features below are implemented and deployed. Items specifically marked *(local branch / opt-in)* — such as `InitialAdminPasswordSetup*` and `PaymentController` `502` error mapping — are present locally and disabled or awaiting separate release.

---

## Technology Stack & Verified Versions

Verified directly from `pom.xml` and `Dockerfile`:

| Category | Technology | Version |
| --- | --- | --- |
| Language | Java (compile target) | `17` |
| Framework | Spring Boot (`spring-boot-starter-parent`) | `3.5.3` |
| Web / Security / Validation | Spring Web, Spring Security, Spring Validation | Managed by Boot `3.5.3` |
| Persistence | Spring Data JPA / Hibernate | Managed by Boot `3.5.3` |
| Database Driver | PostgreSQL JDBC (`org.postgresql:postgresql`) | Managed by Boot `3.5.3` |
| Database | PostgreSQL (hosted on Supabase) | `17.6` (verified target) |
| Boilerplate | Lombok | Managed by Boot `3.5.3` |
| Payments | `com.razorpay:razorpay-java` | `1.4.8` |
| JSON | `org.json:json` | `20250517` |
| Google Calendar API | `google-api-services-calendar` | `v3-rev20250404-2.0.0` |
| Google API / Auth | `google-api-client` / `google-auth-library-oauth2-http` / `google-http-client-gson` | `2.7.0` / `1.30.0` / `1.45.0` |
| PDF Generation | `com.itextpdf:itextpdf` | `5.5.13.3` |
| Email | Spring Mail / Brevo HTTP API | Managed by Boot `3.5.3` |
| Build & Runtime Images | `maven:3.9.15-eclipse-temurin-17` / `eclipse-temurin:17-jre` | `3.9.15` / `17` |
| Hosting | Render (Docker container, Free tier JVM tuning) | — |

---

## Architecture

```mermaid
flowchart TB
    FE["React SPA (Vercel: www.karnaclinic.com)"] --> SC["Spring Security Filter Chain"]
    SC --> Filters["BearerTokenAuthFilter -> ReportUploadAuthPreFilter -> WebhookBodySizeLimitFilter"]
    Filters --> Controllers["REST Controllers (16)"]
    Controllers --> Services["Service Layer + MeetingRetryScheduler + AppointmentReminderService"]
    Services --> Repos["Spring Data JPA Repositories (9)"]
    Repos --> DB[("Supabase PostgreSQL 17.6")]
    Services --> RZP["Razorpay Orders & Webhooks"]
    Services --> GCal["Google OAuth 2.0 & Calendar v3 API (Meet)"]
    Services --> Storage["Supabase Storage (medical-reports / doctor-images)"]
    Services --> Brevo["Brevo Email API"]
    Services --> WA["Meta WhatsApp Cloud API"]
```

---

## Maven Project Structure

```text
Karna-Clinic-Backend/
├── Dockerfile                           # Multi-stage Maven 3.9.15 + Temurin 17 JRE build
├── pom.xml                              # Dependencies and Maven build configuration
├── mvnw / mvnw.cmd                      # Maven Wrapper scripts
└── src/
    ├── main/
    │   ├── java/com/karnaclinic/
    │   │   ├── KarnaClinicBackendApplication.java
    │   │   ├── config/                  # SecurityConfig, PasswordConfig, TokenSecretsValidator, ValidationExceptionHandler, CorsConfig, WebConfig, FileUploadConfig
    │   │   ├── controller/              # 16 REST controllers
    │   │   ├── dto/                     # Explicit request/response projections (21 classes)
    │   │   ├── entity/                  # JPA entities & status constant classes (12 classes)
    │   │   ├── exception/               # ResourceNotFoundException
    │   │   ├── repository/              # 9 Spring Data JPA repositories
    │   │   ├── security/                # AuthTokenService, BearerTokenAuthFilter, ReportUploadAuthPreFilter, WebhookBodySizeLimitFilter
    │   │   └── service/                 # Business logic, gateways, crypto, schedulers, impl/
    │   └── resources/
    │       ├── application.properties   # Environment-backed Spring Boot configuration
    │       └── db/migration/            # SQL migrations V1__base_schema.sql through V13__google_oauth_pending_states.sql
    └── test/
        └── java/com/karnaclinic/
            ├── KarnaClinicBackendApplicationTests.java
            ├── security/                # 25 security, migration, filter-chain, OAuth & payment test classes
            └── service/                 # 5 service reliability, timeout & Google Meet test classes
```

---

## Layer Responsibilities

- **Controllers (`controller/`):** Request validation, `@PreAuthorize` checks, ownership verification, and safe DTO projection. Never expose raw `Doctor` password hashes or raw `Appointment` `meetingLink`/`googleEventId`.
- **Services (`service/`):** Transactional coordination using `TransactionTemplate` with short `PESSIMISTIC_WRITE` row locks; all external HTTP calls (Razorpay, Google, Brevo, WhatsApp, Supabase Storage) execute **outside** database locks.
- **Repositories (`repository/`):** Spring Data JPA queries including explicit pessimistic locks (`findByIdForUpdate`, `findByAppointmentIdForUpdate`, `findByRazorpayOrderIdForUpdate`) and **native SQL** scheduler queries (`findDueMeetingWork`, `findReadyWithUnsentNotifications`, `findTodayAppointments`) to avoid ANTLR4 HQL heap spikes on 512 MB containers.
- **Entities (`entity/`):** Flat JPA mappings with explicit `@JsonIgnore` protection on sensitive columns (`passwordHash`, `meetingLink`, `googleEventId`, notification diagnostics).
- **Security (`security/` & `config/`):** Stateless HMAC-SHA256 `v2` Bearer tokens (`iss`, `aud`, `jti`, `exp`), domain-separated capability tokens (Meeting, Prescription, Report, OAuth State), startup secret validation (`TokenSecretsValidator`), pre-multipart upload auth, and webhook body-size enforcement.

---

## API Reference

### Health (`HealthController`)
| Method | Path | Access | Description |
| --- | --- | --- | --- |
| `GET` | `/api/health` | Public | Liveness probe returning HTTP `200` `"OK"`. |
| `GET` | `/api/` | Public | Startup banner response. |

### Authentication & Doctors (`DoctorAuthController`, `DoctorController`, `AdminSettingsController`, `InitialAdminPasswordSetupController`)
| Method | Path | Access | Description |
| --- | --- | --- | --- |
| `POST` | `/api/doctor/login` | Public | Email/password BCrypt login returning `DoctorLoginResponseDTO` + Bearer token. |
| `POST` | `/api/admin/settings/login` | Public | Legacy `admin_settings` login returning stamped `ROLE_ADMIN` token. |
| `GET` / `PUT` | `/api/admin/settings` | `ROLE_ADMIN` | Read/update legacy admin credentials. |
| `GET` | `/api/doctors/public` | Public | Active & available doctors (`PublicDoctorDTO` only — no email/phone/hash). |
| `GET` | `/api/doctors/admin-doctor` | Public | Designated admin doctor public profile (`PublicDoctorDTO`). |
| `GET` | `/api/doctors/{id}` | Public | Single active doctor (`PublicDoctorDTO`; `404` if missing/inactive). |
| `GET` | `/api/doctors/admin/all` | `ROLE_ADMIN` | Full doctor list (`AdminDoctorDTO`, no password hash). |
| `POST` | `/api/doctors/admin` | `ROLE_ADMIN` | Create doctor (`ROLE_DOCTOR`, BCrypt password hash). |
| `PUT` | `/api/doctors/admin/{id}` | `ROLE_ADMIN` | Update doctor profile (re-hashes password only if non-blank). |
| `PUT` | `/api/doctors/admin/{id}/toggle` | `ROLE_ADMIN` | Toggle availability (blocked when inactive). |
| `PUT` | `/api/doctors/admin/{id}/active` | `ROLE_ADMIN` | Activate/deactivate doctor (protects self & designated admin). |
| `DELETE` | `/api/doctors/admin/{id}` | `ROLE_ADMIN` | Delete unreferenced non-admin doctor (`409` if admin/self/FK-referenced). |
| `POST` | `/api/doctors/admin/upload` | `ROLE_ADMIN` | Upload doctor photo to Supabase Storage (`doctor-images`). |
| `POST` | `/api/admin/initial-password-setup` | Opt-in *(local branch, disabled by default)* | One-time initial setup pinned to `doctorId = 16`, gated by SHA-256 token + placeholder hash. |

### Appointments & Consultations (`AppointmentController`, `DoctorAppointmentController`, `AdminConsultationController`, `DoctorReassignmentController`)
| Method | Path | Access | Description |
| --- | --- | --- | --- |
| `POST` | `/api/appointments` | Public | Create new `PENDING_PAYMENT` (or zero-fee `BOOKED`) booking; rejects spoofed server fields. |
| `GET` | `/api/appointments/available-slots` | Public | Open `Asia/Kolkata` 30-min slots (`9:00 AM`–`4:00 PM`) for active/available doctor. |
| `GET` | `/api/appointments/all` | `ROLE_ADMIN` | All appointments (`AppointmentSummaryDTO`). |
| `GET` | `/api/appointments/recent` | `ROLE_ADMIN` | 5 most recent appointments. |
| `GET` | `/api/appointments/dashboard/stats` | `ROLE_ADMIN` | Clinic KPI aggregates. |
| `GET` | `/api/appointments/{id}` | `ADMIN` / `DOCTOR` | Single appointment (ownership checked). |
| `PUT` | `/api/appointments/{id}/status` | `ROLE_ADMIN` | Validated status transition (triggers Calendar cancellation when `CANCELLED`). |
| `DELETE` | `/api/appointments/{id}` | `ROLE_ADMIN` | Delete appointment (`409` if restricted by reports FK). |
| `GET` / `PUT` | `/api/appointments/doctor/{doctorId}/...` | `ADMIN` / `DOCTOR` | Doctor schedule, dashboard, patient details, start/complete consultation. |
| `GET` / `PUT` | `/api/doctor/...` | `ADMIN` / `DOCTOR` | Parallel doctor portal dashboard/schedule/consultation routes (`DoctorAppointmentController`). |
| `GET` / `PUT` | `/api/admin/consultations/{today,completed,patient/{id},{id}/complete}` | `ROLE_ADMIN` | Admin consultation lists and completion. |
| `GET` | `/api/admin/consultations/doctors/{doctorId}/upcoming-appointments` | `ROLE_ADMIN` | Reassignment eligibility for departing/inactive doctor. |
| `GET` | `/api/admin/consultations/pending-reassignments` | `ROLE_ADMIN` | Upcoming `BOOKED` appointments assigned to inactive doctors. |
| `GET` / `POST` | `/api/admin/consultations/appointments/{id}/reassign*` | `ROLE_ADMIN` | Audit history and atomic doctor reassignment. |
| `PUT` / `POST` | `/api/appointments/{id}/reports` *(legacy)* / `/upload-medical-reports` | Retired (`410 Gone`) | Replaced by Supabase-backed `/api/appointments/{id}/reports`. |

### Payments (`PaymentController`)
| Method | Path | Access | Description |
| --- | --- | --- | --- |
| `POST` | `/api/payment/create-order` | Public | Creates (or idempotently returns) Razorpay order using server-authoritative DB fee. |
| `POST` | `/api/payment/verify` | Public | Verifies Razorpay Checkout HMAC signature + order association, then finalizes payment. |
| `POST` | `/api/payment/webhook` | Public (HMAC) | Raw-byte `X-Razorpay-Signature` verified webhook (`payment.captured`, `payment.failed`). |
| `POST` | `/api/payment/admin/orders/{appointmentId}/reconcile` | `ROLE_ADMIN` | Reconciles `AMBIGUOUS` / expired-lease orders by receipt lookup. |

### Google OAuth & Meetings (`GoogleOAuthController`, `MeetingController`)
| Method | Path | Access | Description |
| --- | --- | --- | --- |
| `GET` | `/api/admin/google/oauth/status` | `ROLE_ADMIN` | Safe connection metadata (`connected`, `status`, `scopes`, UTC `connectedAt`, `lastError`). |
| `GET` | `/api/admin/google/oauth/authorize` | Designated Admin | Returns Google consent URL with durable single-use CSRF `state`. |
| `GET` | `/oauth2/callback/google` | Public (CSRF `state`) | Exchanges auth code, encrypts refresh token, redirects back to Admin Settings. |
| `POST` | `/api/admin/google/oauth/disconnect` | Designated Admin | Best-effort remote revoke + clears local token and RAM cache. |
| `GET` | `/api/appointments/{id}/meeting` | `ADMIN` / owner / `?token=` | Returns validated `https://meet.google.com/...` URL when `READY` (`409` otherwise). |
| `POST` | `/api/appointments/{id}/meeting/retry` | `ROLE_ADMIN` | Idempotent retry including recovery of `FAILED_PERMANENT` bookings. |
| `PUT` | `/api/appointments/{id}/reschedule` | `ADMIN` / owning `DOCTOR` | Validates slot, locks Doctor→Appointment, updates Calendar event in place. |

### Medical Reports, Prescriptions & Webhooks
| Method | Path | Access | Description |
| --- | --- | --- | --- |
| `POST` | `/api/appointments/{id}/reports/verification/request` | Public (appointment scoped) | Sends email OTP challenge to registered appointment email. |
| `POST` | `/api/appointments/{id}/reports/verification/verify` | Public (OTP) | Verifies OTP and issues `X-Report-Token` response header. |
| `POST` / `GET` | `/api/appointments/{id}/reports` | `ADMIN` / owner / `X-Report-Token` | Pre-auth upload (max 10 MB) and listing of report metadata. |
| `GET` | `/api/appointments/{id}/reports/{reportId}/access` | `ADMIN` / owner / `X-Report-Token` | Returns short-lived signed Storage access URL. |
| `DELETE` | `/api/appointments/{id}/reports/{reportId}` | `ROLE_ADMIN` | Deletes report object and metadata. |
| `POST` | `/api/prescription`, `/api/prescription/save` | `ADMIN` / `DOCTOR` | Saves digital prescription. |
| `GET` | `/api/prescription/{id}`, `/view/{id}`, `/search/{id}`, `/pdf/{id}` | Bearer or capability token | Retrieves prescription JSON or generated PDF. |
| `GET` | `/api/prescription/doctor/{doctorId}` | `ADMIN` / `DOCTOR` | Doctor prescription history. |
| `GET` / `POST` | `/api/whatsapp/webhook` | Public (verify token / `X-Hub-Signature-256`) | Meta webhook handshake and HMAC-verified event delivery. |

---

## Authentication & Authorization

- **Stateless Bearer tokens (`AuthTokenService`):** Custom HMAC-SHA256 `v2` tokens carrying issuer, audience, `jti`, subject (`doctorId` or `admin:<user>:<credentialStamp>`), role (`ADMIN` / `DOCTOR`), and expiry.
- **Per-request database validation (`BearerTokenAuthFilter`):** Re-checks `doctors.active`, `doctors.role`, and `doctors.is_admin` on every request so deactivated or demoted users lose access immediately. Legacy admin tokens include an irreversible credential stamp invalidated whenever legacy credentials change.
- **Designated admin separation:** Only `role = ADMIN` with `is_admin = true` can authorize or disconnect Google Calendar OAuth.
- **Domain-separated capability tokens:** Distinct signing secrets for `AUTH`, `GOOGLE_OAUTH_STATE`, `MEETING`, `PRESCRIPTION`, and `REPORT` (enforced by `TokenSecretsValidator` in `prod`/`staging` profiles).

---

## Database Architecture & Entity Relationships

```mermaid
erDiagram
    DOCTORS ||--o{ APPOINTMENTS : "attends (ON DELETE RESTRICT)"
    DOCTORS ||--o{ PRESCRIPTIONS : "writes (ON DELETE RESTRICT)"
    APPOINTMENTS ||--o{ APPOINTMENT_REPORTS : "has (ON DELETE RESTRICT)"
    APPOINTMENTS ||--o{ PATIENT_REPORT_OTP_CHALLENGES : "verifies"
    APPOINTMENTS ||--o{ APPOINTMENT_REASSIGNMENTS : "tracks"
    DOCTORS ||--o{ APPOINTMENT_REASSIGNMENTS : "previous / target doctor"
    ADMIN_SETTINGS {
        bigint id PK
        varchar username UK
        varchar password
    }
    GOOGLE_OAUTH_CREDENTIALS {
        bigint id PK
        text encrypted_refresh_token
        varchar scopes
        varchar status
        timestamp connected_at
        varchar last_error
    }
    GOOGLE_OAUTH_PENDING_STATES {
        varchar nonce_hash PK
        varchar admin_principal
        varchar purpose
        timestamp expires_at
    }
```

- **9 public tables:** `doctors`, `appointments`, `prescriptions`, `admin_settings`, `google_oauth_credentials`, `google_oauth_pending_states`, `appointment_reports`, `patient_report_otp_challenges`, and `appointment_reassignments`.
- **Key integrity guards:** Unique indexes `ux_appointments_razorpay_order_id` and `ux_appointments_doctor_date_slot_active` (for `BOOKED`, `IN_PROGRESS`, `COMPLETED`), `CHECK` constraint `chk_appointments_razorpay_order_status`, partial unique single-admin doctor index (V9), and admin role consistency guard (V11).
- **Row-Level Security:** Enabled on all application tables in Supabase PostgreSQL with zero public policies; backend connects via server-side datasource credentials.

---

## Appointment Booking & Payment Workflow

```mermaid
sequenceDiagram
    participant Client as React Frontend
    participant Appt as AppointmentController / Service
    participant Pay as PaymentController / RazorpayService
    participant DB as PostgreSQL
    participant RZP as Razorpay API
    participant Meet as MeetingService

    Client->>Appt: POST /api/appointments
    Appt->>DB: Lock Doctor row (PESSIMISTIC_WRITE), check slot & fee
    DB-->>Appt: Save PENDING_PAYMENT (server appointmentId & fee)
    Appt-->>Client: AppointmentSummaryDTO + meetingAccessToken
    Client->>Pay: POST /api/payment/create-order
    Pay->>DB: Short lock -> acquire CREATING lease (60s)
    Pay->>RZP: Create order (outside DB lock, authoritative fee * 100 paise, INR)
    RZP-->>Pay: order_id
    Pay->>DB: Persist CREATED + razorpay_order_id
    Pay-->>Client: orderId, amount, INR, publishable keyId
    Client->>RZP: Patient completes Checkout
    par Client verification
        Client->>Pay: POST /api/payment/verify (signature)
        Pay->>Pay: Verify HMAC signature + order association
    and Server webhook
        RZP->>Pay: POST /api/payment/webhook (payment.captured)
        Pay->>Pay: Verify raw-byte X-Razorpay-Signature, INR, captured, amount
    end
    Pay->>DB: Idempotent lock -> BOOKED / SUCCESS + enqueue Meet (PENDING)
    Pay->>Meet: Provision Google Meet (outside DB lock)
    Meet->>DB: Persist google_event_id, meeting_link, READY
    Meet->>Meet: Dispatch Email & WhatsApp independently with bounded retries
```

---

## Google OAuth 2.0 & Google Meet Integration

The backend implements the standard **OAuth 2.0 Authorization Code Flow** with offline access so the clinic administrator authorizes Google Calendar once and the server generates Meet rooms automatically after every verified payment.

```mermaid
sequenceDiagram
    actor Admin as Designated Clinic Admin
    participant UI as Admin Settings (GoogleCalendarCard)
    participant BE as GoogleOAuthController / Service
    participant DB as PostgreSQL
    participant Google as Google OAuth 2.0 & Calendar v3

    Admin->>UI: Click Connect Google Calendar
    UI->>BE: GET /api/admin/google/oauth/authorize (Admin Bearer)
    BE->>DB: Store SHA-256(nonce), adminPrincipal, purpose, expiresAt
    BE-->>UI: accounts.google.com/o/oauth2/v2/auth URL (calendar.events, offline, consent, state)
    UI->>Google: Browser redirects to Google Consent Screen
    Admin->>Google: Sign in & approve calendar.events access
    Google-->>BE: GET /oauth2/callback/google?code=...&state=...
    BE->>DB: Verify HMAC state & atomically DELETE single-use nonce
    BE->>Google: POST authorization code + client_id + client_secret + redirect_uri
    Google-->>BE: access_token (~1h) + refresh_token
    BE->>BE: AES-256-GCM encrypt refresh_token; cache access_token in RAM only
    BE->>DB: Save google_oauth_credentials (CONNECTED, scopes, UTC connected_at)
    BE-->>UI: Redirect back to Admin Settings (?googleCalendar=connected)
    Note over BE,Google: On each verified paid appointment:
    BE->>BE: Read RAM access token (or decrypt refresh_token -> refresh on expiry/401)
    BE->>Google: events.insert(primary, conferenceDataVersion=1, hangoutsMeet, deterministic event.id)
    Google-->>BE: Event ID + hangoutLink / video entryPoint (https://meet.google.com/...)
    BE->>DB: Persist event_id, validated meeting_link, status=READY
```

### Step-by-Step OAuth 2.0 Flow
1. **OAuth Client ID & Identification:** `GOOGLE_CLIENT_ID` identifies the Karna Clinic web application in Google Cloud Console; `GOOGLE_CLIENT_SECRET` stays strictly server-side.
2. **Authorization Request:** `GoogleOAuthService.buildAuthorizationUrl()` creates an HMAC-signed `state` bound to the initiating admin principal, stores only its SHA-256 digest in `google_oauth_pending_states` (10-minute TTL), and requests `access_type=offline`, `prompt=consent`, and `include_granted_scopes=true`.
3. **Google Account Identification & Consent Screen:** The admin signs in to Google and reviews the requested minimal scope: `https://www.googleapis.com/auth/calendar.events` (read/write consultation events only — not full calendar settings).
4. **Authorization Code & Redirect URI:** Google redirects the browser to `GOOGLE_REDIRECT_URI` (`/oauth2/callback/google`) with a one-time `code` and the signed `state`.
5. **Atomic CSRF Validation & Token Exchange:** `verifyAndConsumeSignedState()` verifies the HMAC signature, expiration, and consumes the nonce via conditional SQL `DELETE` so replays fail across restarts and instances. `GoogleCalendarApiGateway` then exchanges `code` server-to-server for `access_token` and `refresh_token`.
6. **Token Storage & Refresh:** The short-lived `access_token` is held **exclusively in RAM** (`synchronized` cache with a 60-second expiry buffer). The long-lived `refresh_token` is encrypted with **AES-256-GCM** (`GOOGLE_TOKEN_ENCRYPTION_KEY`, 32-byte Base64) before persisting in `google_oauth_credentials`. Early HTTP `401` errors clear the cache, refresh once, and retry. Revoked tokens (`invalid_grant`) mark the credential `DISCONNECTED` and stop infinite retries.
7. **Calendar Event & Google Meet Generation:** Uses `conferenceData.createRequest` with `conferenceSolutionKey.type = "hangoutsMeet"`, **`conferenceDataVersion = 1`**, a deterministic `requestId`, and a deterministic RFC-4648 base32hex **`event.id`** (so racing requests trigger HTTP `409` and recover the single existing event instead of creating duplicates). Only validated `https://meet.google.com/...` URLs are marked `READY`.

---

## Email & WhatsApp Notifications

- **Brevo Email (`EmailService`):** Sends booking confirmation, admin alerts, independent Google Meet-ready emails, OTP verification codes, and reminders using `BREVO_API_KEY` and `brevo.sender.email`.
- **Meta WhatsApp Cloud API (`WhatsAppService`):** Sends template-based messages (`v25.0`) for appointment confirmations, admin notifications, prescription-ready alerts, and reminders.
- **Independent Channel Tracking (`MeetingService` & `MeetingRetryScheduler`):** Email and WhatsApp each have separate `*_notify_status`, `*_notify_attempts`, `*_notify_next_attempt_at`, and sanitized `*_notify_error_code` columns. Both run under short `PESSIMISTIC_WRITE` leases with bounded exponential backoff (`1, 2, 4, 8, ...`, capped at `60` minutes, max `5` attempts) so a failure in one channel never duplicates or blocks the other and never flips `meetingStatus = READY`.
- **Reminders (`AppointmentReminderService`):** Scheduled reminder worker querying upcoming bookings with `reminder_sent = false`.

---

## Environment Variables

Configure these in your local shell/IDE or hosting dashboard. **Never commit secrets or real `.env` files.**

| Variable | Required | Description / Placeholder |
| --- | --- | --- |
| `SPRING_DATASOURCE_URL` | Yes | `jdbc:postgresql://your_host:5432/your_database?sslmode=require` |
| `SPRING_DATASOURCE_USERNAME` | Yes | `your_database_username` |
| `SPRING_DATASOURCE_PASSWORD` | Yes | `your_database_password` |
| `SPRING_PROFILES_ACTIVE` | Prod | `prod` (enables strict startup secret validation; default in `Dockerfile`) |
| `TOKEN_SECRETS_STRICT_VALIDATION` | Prod | `true` (enforces non-blank, distinct, >=32-byte secrets at boot) |
| `CORS_ALLOWED_ORIGINS` | Optional | Comma-separated explicit `http(s)` origins (no `*` or `null`) |
| `AUTH_TOKEN_SECRET` | Yes | `your_auth_token_secret_min_32_bytes` |
| `GOOGLE_OAUTH_STATE_SECRET` | Yes | `your_oauth_state_secret_min_32_bytes` |
| `MEETING_TOKEN_SECRET` | Yes | `your_meeting_token_secret_min_32_bytes` |
| `PRESCRIPTION_TOKEN_SECRET` | Yes | `your_prescription_token_secret_min_32_bytes` |
| `REPORT_TOKEN_SECRET` | Yes | `your_report_token_secret_min_32_bytes` |
| `AUTH/MEETING/PRESCRIPTION/REPORT_TOKEN_SECRET_PREVIOUS` | Optional | Previous keys during zero-downtime secret rotation |
| `LEGACY_CAPABILITY_TOKEN_SECRET` | Optional | Legacy grace verification key |
| `CAPABILITY_TOKENS_LEGACY_ENABLED` | Optional | `true` / `false` toggle for legacy capability token verification |
| `RAZORPAY_KEY_ID` | Yes | `your_razorpay_key_id` |
| `RAZORPAY_KEY_SECRET` | Yes | `your_razorpay_key_secret` |
| `RAZORPAY_WEBHOOK_SECRET` | Yes | `your_razorpay_webhook_secret_min_16_bytes` |
| `GOOGLE_CLIENT_ID` | Yes | `your_google_client_id.apps.googleusercontent.com` |
| `GOOGLE_CLIENT_SECRET` | Yes | `your_google_client_secret` |
| `GOOGLE_REDIRECT_URI` | Yes | `https://your-backend-host/oauth2/callback/google` |
| `GOOGLE_TOKEN_ENCRYPTION_KEY` | Yes | `your_base64_encoded_32_byte_aes_key` |
| `SUPABASE_URL` | Yes | `https://your_project_ref.supabase.co` |
| `SUPABASE_SERVICE_ROLE_KEY` | Yes | `your_supabase_service_role_key` |
| `SUPABASE_MEDICAL_REPORTS_BUCKET` | Optional | Default: `medical-reports` |
| `SUPABASE_DOCTOR_IMAGES_BUCKET` | Optional | Default: `doctor-images` |
| `BREVO_API_KEY` | Yes | `your_brevo_api_key` |
| `BREVO_SENDER_EMAIL` | Recommended | `your_verified_sender@example.com` |
| `ADMIN_EMAIL` | Yes | `your_admin_notification_email@example.com` |
| `FRONTEND_URL` | Yes | `https://your-frontend-domain` |
| `FRONTEND_PUBLIC_URL` | Yes | `https://your-frontend-domain` |
| `WHATSAPP_PHONE_NUMBER_ID` | Yes | `your_whatsapp_phone_number_id` |
| `WHATSAPP_ACCESS_TOKEN` | Yes | `your_whatsapp_access_token` |
| `WHATSAPP_APP_SECRET` | Yes | `your_meta_app_secret_min_16_bytes` |
| `WHATSAPP_WEBHOOK_VERIFY_TOKEN` | Yes | `your_whatsapp_verify_token_min_8_bytes` |
| `WHATSAPP_WABA_ID` | Optional | `your_whatsapp_business_account_id` |
| `ADMIN_WHATSAPP_NUMBER_1` / `_2` | Optional | `your_admin_whatsapp_number` |
| `ADMIN_INITIAL_SETUP_*` | Opt-in *(local)* | Disabled by default (`ADMIN_INITIAL_SETUP_ENABLED=false`) |

---

## Local Setup

### Prerequisites
- Java 17 (or JDK 21 targeting Java 17)
- PostgreSQL 17.x (local or disposable Docker container)
- Maven Wrapper (`./mvnw` or `.\mvnw.cmd`)

### Steps
```bash
git clone https://github.com/chennakesavulanavya/Karna-Clinic-Backend.git
cd Karna-Clinic-Backend
# Export required environment variables locally (never commit secrets)
# Apply SQL migrations V1 -> V13 to your local PostgreSQL database
./mvnw spring-boot:run
```

On Windows PowerShell, use `.\mvnw.cmd spring-boot:run`. By default, the API listens on port `8080` with `spring.jpa.hibernate.ddl-auto=validate`.

---

## Maven Build & Test Commands

```bash
# Run active unit & security test suite (excludes datasource-dependent bootstrap test)
./mvnw test -Dtest=!KarnaClinicBackendApplicationTests

# Package executable Spring Boot JAR
./mvnw clean package -DskipTests
```

Windows PowerShell example:
```powershell
.\mvnw.cmd test-compile test '-Dtest=!KarnaClinicBackendApplicationTests'
.\mvnw.cmd package -DskipTests
```

- **Local test coverage:** `src/test/` contains 30 test classes covering security filter chains, RBAC, CORS/URI validation, Razorpay concurrency & webhooks, Google OAuth state replay resistance, Google Meet retries & recovery, independent notification backoff, medical report OTP/storage rules, doctor lifecycle & reassignments, and migration safety.

---

## Database Setup & Migrations

Flyway is **not** wired for automatic runtime execution in `pom.xml`; SQL migrations live in `src/main/resources/db/migration/` and are applied manually in order during controlled releases:

| Migration | Purpose |
| --- | --- |
| `V1__base_schema.sql` | Base schema for fresh databases (`doctors`, `appointments`, `prescriptions`, `admin_settings`, `google_oauth_credentials`). |
| `V2__google_meet_alignment.sql` | Google Meet lifecycle columns and partial work index. |
| `V3__independent_meeting_notifications.sql` | Separate email and WhatsApp delivery tracking flags. |
| `V4__bounded_meeting_notification_retries.sql` | Per-channel status, attempt counters, leases, and error codes. |
| `V5__payment_and_slot_integrity_constraints.sql` | `razorpay_order_status` CHECK constraint and unique order/slot indexes. |
| `V6__appointment_reports.sql` | `appointment_reports` metadata table (`ON DELETE RESTRICT`). |
| `V7__patient_report_otp_challenges.sql` | Email OTP challenge table for patient report verification. |
| `V8__cancelled_notification_cleanup.sql` | Forward-only cleanup marking unsent notifications on `CANCELLED` rows `SKIPPED`. |
| `V9__single_admin_doctor_guard.sql` | Partial unique index enforcing at most one `is_admin = true` doctor. |
| `V10__appointment_reassignments.sql` | `appointment_reassignments` audit trail table. |
| `V11__admin_role_consistency_guard.sql` | `CHECK` constraint enforcing `role = 'ADMIN'` consistency with `is_admin`. |
| `V12__reassignment_channel_notifications.sql` | Independent reassignment notification tracking columns & snapshots. |
| `V13__google_oauth_pending_states.sql` | Durable single-use Google OAuth CSRF pending-state storage. |

Always verify a clean PostgreSQL backup and run `ddl-auto=validate` after applying migrations. On an existing legacy database, skip `V1` and apply only missing forward migrations (`V2`–`V13`) in order.

---

## Deployment (Render)

- **Build:** Multi-stage [Dockerfile](Dockerfile) using `maven:3.9.15-eclipse-temurin-17` (dependency caching layer + `mvn -B clean package -DskipTests`) and `eclipse-temurin:17-jre` runtime stage.
- **Process handling:** Uses `exec java` so the JVM runs as PID 1 and handles `SIGTERM` cleanly.
- **Render Free 512 MB JVM tuning (critical):**
  ```text
  -XX:+UseSerialGC -Xms64m -XX:MaxRAMPercentage=65.0 -XX:MaxMetaspaceSize=128m
  ```
- **Defaults:** `SPRING_PROFILES_ACTIVE=prod` and `TOKEN_SECRETS_STRICT_VALIDATION=true` (fail-closed startup if any mandatory secret is missing, weak, or reused).

---

## Health Check

```http
GET /api/health
```
Returns HTTP `200 OK` with plain-text body `OK` (database-free liveness probe used by Render and uptime monitors).

---

## Security Practices

- **Strict startup secret validation (`TokenSecretsValidator`):** Rejects missing, weak, placeholder, or reused secrets across security domains in `prod`/`staging`.
- **Fail-closed authorization:** Stateless HMAC `v2` tokens re-validated against PostgreSQL on every request; explicit DTO projections prevent leaking password hashes, raw meeting URLs, or internal diagnostics.
- **Webhook authenticity:** Razorpay verifies exact raw request bytes (`X-Razorpay-Signature`); Meta WhatsApp verifies `X-Hub-Signature-256` separately from the GET verify token.
- **Storage hardening:** Supabase Storage private buckets (`medical-reports`, `payment-screenshots`) are backend-mediated via service-role key; `doctor-images` uploads require `ROLE_ADMIN` and magic-byte validation.
- **OAuth token encryption:** Refresh tokens encrypted with AES-256-GCM; access tokens exist only in RAM; CSRF `state` nonces are single-use and DB-backed.
- **Sanitized operational logs:** Never log credentials, tokens, raw webhook payloads, meeting URLs, or patient PII.

---

## Known Limitations & Future Improvements

- **Manual migration execution:** Migrations are versioned SQL files applied manually rather than automated via Flyway/Liquibase.
- **Self-service password reset:** No forgot-password/reset flow exists for `doctors` accounts yet.
- **Pending local changes:** Certain targeted improvements (`PaymentController` `502` mapping, `RazorpayService` sanitized error logging & key trimming, `SecurityConfig` `DispatcherType.ERROR`, `ValidationExceptionHandler` `400` mappings, and opt-in `InitialAdminPasswordSetup*`) remain uncommitted locally awaiting review/release.
- **Departing-doctor notifications:** Business-approved as a separate future implementation phase.
- **Hibernate startup warnings:** Minor benign deprecation warnings (`PostgreSQLDialect` explicit property, `open-in-view` default) can be cleaned up in a future maintenance pass.
- **Scheduled backups on free tier:** Supabase Free tier excludes automatic backups/PITR; periodic manual backup procedures remain an operational recommendation.

---

## Related Links & Author

- **Live Website:** [https://www.karnaclinic.com/](https://www.karnaclinic.com/)
- **Frontend Repository:** [https://github.com/chennakesavulanavya/Karna-Clinic-Frontend](https://github.com/chennakesavulanavya/Karna-Clinic-Frontend)
- **Author:** **Navya Chennakesavula** — [@chennakesavulanavya](https://github.com/chennakesavulanavya)
