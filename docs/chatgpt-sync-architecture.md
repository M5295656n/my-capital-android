# MyCapital read-only ChatGPT sync

## Status

Implementation is in progress on `feature/read-only-chatgpt-sync`; `main` is unchanged.
The private Supabase schema, restricted SQL gateway, and four Edge Functions are deployed.
Android snapshot mapping, Android Keystore token storage, upload client, WorkManager scheduling,
pairing UI, disconnect UI, and an instrumented data-minimization test are committed to this branch.
No user portfolio snapshot, pairing code, or plaintext credential has been created or uploaded.
The Android branch has not yet passed CI and no APK has been built.

## Goal

Allow ChatGPT to request the latest MyCapital portfolio snapshot and selected history without requiring screenshots. Sync is initiated by the Android app after local portfolio changes and periodically while Android permits background work. ChatGPT reads the latest successfully synced snapshot on demand; this is not a live connection to the phone.

## Proposed architecture

- Android Room database remains the source of truth.
- Android builds a versioned, allow-listed DTO snapshot; it must never upload the raw Room database or backup archive.
- A Supabase project stores the latest snapshot and bounded history in private tables.
- An authenticated upload endpoint accepts writes from the user's registered app only.
- A separate bearer-authenticated read endpoint exposes the latest snapshot; a ChatGPT MCP/custom-connector layer remains subject to plan and connector availability.
- ChatGPT receives no write-capable credential and no endpoint can place broker orders or mutate the local portfolio.

Supabase is the proposed backend because it offers managed Postgres and Edge Functions. Deployment and plan limits must be confirmed in the user's own account before enabling sync. Do not create paid resources or exceed a free-tier quota without explicit approval.


## Deployed backend

Project ref: `apsqpdkmqfzetcevlxnw` (EU West / Frankfurt).

Private schema: `mycapital_private`. Tables:
- `portfolio_snapshots` — bounded latest snapshot history (retains 30 newest rows);
- `app_devices` — device-specific upload token hashes and revocation state;
- `chatgpt_read_tokens` — separate read-only token hashes and revocation state;
- `device_pairing_codes` — one-time pairing code hashes and expiry.

RLS is enabled on all four tables. No direct grants are given to `anon` or `authenticated`.
Public-schema SQL gateway functions are executable only by `service_role`; Edge Functions use the
server-side Supabase secret key and never expose it to Android.

Deployed functions:
- `mycapital-pair-device` — consumes a one-time 256-bit pairing code and returns a one-time upload token;
- `mycapital-upload-snapshot` — validates the strict allow-list, byte limit and SHA-256, then stores the snapshot;
- `mycapital-read-portfolio` — returns the newest snapshot and stale-data metadata using a separate read token;
- `mycapital-disconnect-device` — revokes the app token and deletes cloud snapshots.

All custom-token functions use `verify_jwt=false` because they validate their own high-entropy bearer token.
The app sends only the public Supabase publishable key in the `apikey` header; it grants no direct
access to the private schema. The database RPC gateway rejects direct execution by `anon` and
`authenticated`. Uploads are limited to one per device every 30 seconds; read-token calls are
limited to one every two seconds.

## Android implementation

- `PortfolioSyncSnapshotBuilder` emits JSON schema version 1 and omits Room IDs, broker account IDs,
  source keys, notes, account names, and arbitrary free text.
- The snapshot is capped at 1 MiB; operations, payouts and history are bounded.
- `PortfolioSyncTokenStore` encrypts the app upload token with AES-GCM using Android Keystore.
- `PortfolioSyncWorker` uploads only when the user has paired; network-required WorkManager jobs retry with backoff.
- A debounced upload is scheduled 15 minutes after observed portfolio data changes; a daily periodic sync is also scheduled.
- The app's disconnect action revokes the device and deletes cloud snapshots; local Room data remains unchanged.
- The instrumented snapshot test checks that private/local-only fields are absent and verifies the checksum.

## Data minimization

The exported schema may include:
- sync timestamp, schema version, app version, base currency;
- positions: ticker, display name, asset type, currency, quantity, average price, current price, market value and cost basis;
- cash totals and per-account display label/type (never broker account IDs);
- operations: date, settlement date, operation type, ticker, quantity, price and commission;
- payouts: ticker, payout type, amount, dates and status;
- portfolio history and asset allocation totals.

Never upload:
- broker login credentials, passwords, API keys, session cookies or signing keys;
- raw broker statements, original source keys, internal Room IDs or broker account identifiers;
- arbitrary user notes unless the user later explicitly opts in;
- the full SQLite database or backup ZIP.

## Security requirements

- HTTPS only.
- App upload token is device-specific, generated during pairing, stored using Android Keystore-backed encrypted storage, and revocable.
- ChatGPT read token is separate and read-only; store only a hash server-side.
- Never embed Supabase service-role keys or other server secrets in the APK, repository, CI logs, or client configuration.
- Enforce per-user row isolation in Postgres/RLS and authenticate every Edge Function request.
- Rate-limit uploads and reads; reject oversized, malformed, stale, or unsupported payloads.
- Include explicit disconnect/revoke and delete-cloud-data controls.
- No remote mutation tools. The MCP server must expose only read operations.
- Do not log portfolio payloads or tokens.

## Sync behavior

- Initial full snapshot after the user enables and pairs sync.
- Incremental change detection may be added later; first implementation may upload a compact full snapshot.
- WorkManager retries with backoff; latest local data remains available offline.
- Persist last successful sync time and error state locally.
- A failed upload must never block normal app use or modify portfolio records.
- ChatGPT responses must report the snapshot timestamp and warn when stale.

## Delivery phases

1. [Implemented; CI pending] Add DTO mapping and instrumented data-minimization tests; no Room schema migration is required.
2. [Implemented; CI pending] Add opt-in pairing UI, Android Keystore token storage, upload client, WorkManager sync and disconnect control.
3. [Deployed] Create private Supabase tables, restricted SQL gateway and authenticated custom-token Edge Functions.
4. [Pending] Provision a one-time pairing code and separate ChatGPT read token; determine the supported ChatGPT connector/MCP route for the user's plan.
5. [Pending] Validate end-to-end pairing, uploads, revocation, stale-data handling and read-only access.
6. [Pending] Merge only after CI passes and provide a signed APK using the established signing certificate.

## Acceptance criteria

- App continues working with sync disabled or offline.
- Only allow-listed portfolio DTO fields leave the device.
- Upload credential cannot read portfolio data; ChatGPT credential cannot write or delete data.
- No account IDs, broker credentials, source keys, raw statements, or free-form notes are exported.
- Snapshot timestamp, currency, totals, holdings, cash, operations, payouts, and history reconcile with the local app.
- Revoking either credential immediately blocks its respective access.
- Automated tests cover serialization, authorization, payload validation, stale snapshots, and no-write MCP tool surface.
