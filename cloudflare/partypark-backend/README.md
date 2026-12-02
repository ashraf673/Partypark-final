# Partypark Cloudflare Worker backup

Captured from the deployed Cloudflare Worker `partypark-backend` on 2026-12-02.

- Worker name: `partypark-backend`
- Compatibility date: `2026-11-12`
- Usage model: `standard`
- Handlers: `fetch`, `scheduled`
- Cron trigger: `17 2 * * *`
- D1 binding: `DB` (database ID: `e67cd149-336b-4f50-90dd-f1265bfa1d3f`)
- Secret bindings (values intentionally not exported): `FIREBASE_WEB_API_KEY`, `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`, `GOOGLE_REFRESH_TOKEN`

The deployed source is saved in [index.js](./index.js).

This is a source/configuration backup only. Cloudflare secrets and D1 database contents are not included.
