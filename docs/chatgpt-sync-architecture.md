# MyCapital read-only ChatGPT sync

## Current status (2026-12-07)

- Android implementation is merged into `main`; manual-only sync change is being prepared in `feature/manual-only-portfolio-sync`.
- Android app version before this change: `0.4.51` (`versionCode = 161`); next build: `0.4.52` (`versionCode = 162`).
- Supabase backend is deployed in EU West (Frankfurt).
- Android CI run `47757009388` passed: unit tests, signed release APK, signing-certificate verification, instrumented tests, MOEX checks and dividend-history coverage checks.
- The user installed version 0.4.51, paired the device, and the first snapshot was received successfully.
- Verified snapshot: schema v1; 22 positions, 178 operations, 163 payouts and 23 history points; payload 70,157 bytes. The positions' market values sum to 37,578.14 RUB, matching the snapshot's `summary.assetsValue`; cash is 101.95 RUB and total is 37,680.09 RUB. All three truncation flags are false.
- The snapshot was captured at 2026-12-07 05:41:11 UTC and received at 05:41:12 UTC.
- No remote trading or portfolio-mutation capability is implemented.

## Goal and sync behavior

Android Room remains the source of truth. The app builds a versioned allow-listed JSON snapshot and uploads it over HTTPS only after the user taps the manual sync button. Daily background uploads and delayed uploads after portfolio changes are disabled. On first launch after upgrading, the app cancels legacy periodic and delayed WorkManager jobs left by older versions. Pairing only saves the device token; it does not upload a snapshot. WorkManager still requires network access and retries transient failures for a manually requested upload.

ChatGPT reads the latest successfully uploaded snapshot on demand through the connected Supabase integration using the dedicated latest-snapshot SQL wrapper and SELECT queries. This is not a live connection to the phone. The snapshot can become stale if the phone is offline or the user does not manually sync. Responses should state the capture time and warn when stale.

The separate `mycapital-read-portfolio` Edge Function and read-token table are deployed as a future read path, but no separate ChatGPT read token has been provisioned or used. The current connected Supabase route is operationally used for read-only SELECT queries; it should not be described as a separately isolated read-only database credential.

## Supabase backend

Project ref: `apsqpdkmqfzetcevlxnw` (EU West / Frankfurt).

Private schema: `mycapital_private`. Tables:
- `portfolio_snapshots` — retains the newest 30 snapshots;
- `app_devices` — device-specific upload token hashes and revocation state;
- `chatgpt_read_tokens` — separate read-token hashes (future read path);
- `device_pairing_codes` — one-time pairing-code hashes and expiry.

RLS is enabled on all four tables. Direct grants to `anon` and `authenticated` are absent. Public-schema SQL gateway functions are executable only by `service_role`; Edge Functions use the server-side Supabase secret and do not expose it to Android.

Deployed Edge Functions:
- `mycapital-pair-device` — atomically consumes a one-time 256-bit pairing code and returns a device upload token;
- `mycapital-upload-snapshot` — validates the strict allow-list, byte limit and SHA-256, then stores the snapshot;
- `mycapital-read-portfolio` — future read-token endpoint, returns the latest snapshot and stale-data metadata;
- `mycapital-disconnect-device` — revokes the device and deletes its cloud snapshots.

The Android app sends only the public Supabase publishable key in the `apikey` header; it has no direct private-table privileges. Upload credentials are separate from read credentials. Uploads are rate-limited per device. The custom-token Edge Functions validate high-entropy bearer tokens and store only token hashes.

## Android implementation

- `PortfolioSyncSnapshotBuilder` emits JSON schema version 1. It explicitly maps fields rather than serializing Room entities.
- Exported position fields: ticker, display name, asset type, currency, quantity, average price, current price, market value, cost basis and update timestamp.
- Summary fields: assets value, cash value and total value.
- Exported operation fields: date, settlement date, operation type, ticker, quantity, price and commission.
- Exported payout fields: ticker, payout type, amount per unit, quantity, total amount, tax, dates, status and reported net amount.
- Exported history fields: date, capture timestamp, assets value, cash value, total value and external flow.
- Internal Room IDs, broker account IDs, source keys, account names, notes, raw broker statements and backup archives are not included.
- Payload is capped at 1 MiB; operations, payouts and history are bounded.
- `PortfolioSyncTokenStore` encrypts the app upload token with AES-GCM using Android Keystore.
- `PortfolioSyncWorker` uploads only after the user manually requests sync and the device is paired; WorkManager requires network and retries transient failures.
- Disconnect revokes the device token and deletes cloud snapshots; local Room data remains unchanged.
- The instrumented snapshot test checks data minimization and SHA-256 consistency.

## Privacy and security boundaries

- HTTPS only; no Supabase service-role secret is embedded in the APK.
- Upload token is device-specific, stored encrypted with Android Keystore and revocable.
- Server stores token hashes, not plaintext tokens.
- Raw Room database, backup ZIP, broker credentials, account identifiers, source keys and arbitrary notes are never uploaded.
- No broker order placement, remote portfolio edits or other remote mutation features exist.
- Disconnect removes the device's cloud snapshots and disables future uploads; it does not erase local portfolio data.
- The ChatGPT connector route currently uses SELECT queries against the latest-snapshot wrapper. Do not claim that this is a technically separate read-only database credential.

## Validation and delivery

1. [Complete] Add the versioned allow-listed DTO and data-minimization instrumented test; no Room schema migration was needed.
2. [Complete] Add opt-in pairing, Android Keystore token storage, upload client, WorkManager scheduling and disconnect UI.
3. [Complete] Deploy private Supabase tables, restricted SQL gateway and four custom-token Edge Functions.
4. [Complete] Pair the user's Android device and verify the first uploaded snapshot.
5. [Complete] Reconcile the snapshot's position total with the summary and verify record counts and truncation flags.
6. [Complete] Initial Android CI and signed APK validation passed for version 0.4.51; manual-only sync change requires a new CI run and signed APK.

## Remaining limitations

- No background portfolio uploads are scheduled. Only the manual sync button initiates an upload.
- ChatGPT sees the latest successfully uploaded snapshot, not instantaneous phone state.
- A separate isolated ChatGPT read-token/MCP integration is not active in the current ChatGPT plan; current reads use the connected Supabase integration and SELECT queries.
