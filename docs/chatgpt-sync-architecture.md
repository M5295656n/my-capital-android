# MyCapital read-only ChatGPT sync

## Status

Architecture baseline for the feature branch `feature/read-only-chatgpt-sync`.
No production endpoint, credentials, or user portfolio data are committed here.

## Goal

Allow ChatGPT to request the latest MyCapital portfolio snapshot and selected history without requiring screenshots. Sync is initiated by the Android app after local portfolio changes and periodically while Android permits background work. ChatGPT reads the latest successfully synced snapshot on demand; this is not a live connection to the phone.

## Proposed architecture

- Android Room database remains the source of truth.
- Android builds a versioned, allow-listed DTO snapshot; it must never upload the raw Room database or backup archive.
- A Supabase project stores the latest snapshot and bounded history in private tables.
- An authenticated upload endpoint accepts writes from the user's registered app only.
- A separate read-only MCP endpoint exposes portfolio tools to ChatGPT.
- ChatGPT receives no write-capable credential and no endpoint can place broker orders or mutate the local portfolio.

Supabase is the proposed backend because it offers managed Postgres and Edge Functions. Deployment and plan limits must be confirmed in the user's own account before enabling sync. Do not create paid resources or exceed a free-tier quota without explicit approval.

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

1. Add DTO mapping and deterministic serialization tests in Android; no Room schema migration should be needed.
2. Add secure opt-in pairing, token storage, upload client, and WorkManager sync.
3. Deploy private Supabase tables and authenticated Edge Functions using the user's connected Supabase project.
4. Add an MCP read-only endpoint and connect it in ChatGPT, subject to connector availability in the user's ChatGPT plan.
5. Validate isolation, revocation, stale-data handling, and read-only guarantees; increment Android versionCode/versionName before every APK build.
6. Merge only after CI passes and the user receives a signed APK with the established signing certificate.

## Acceptance criteria

- App continues working with sync disabled or offline.
- Only allow-listed portfolio DTO fields leave the device.
- Upload credential cannot read portfolio data; ChatGPT credential cannot write or delete data.
- No account IDs, broker credentials, source keys, raw statements, or free-form notes are exported.
- Snapshot timestamp, currency, totals, holdings, cash, operations, payouts, and history reconcile with the local app.
- Revoking either credential immediately blocks its respective access.
- Automated tests cover serialization, authorization, payload validation, stale snapshots, and no-write MCP tool surface.
