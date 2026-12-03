# Authentication System - Backend

This document describes the authentication architecture implemented in the Media Store API.

## Overview

The system implements a **dual-token security model** with OAuth2 social login:

```
┌─────────────┐     ┌─────────────┐     ┌─────────────┐
│   OAuth2    │────▶│   Backend   │────▶│   Frontend  │
│  Provider   │     │   (tokens)  │     │  (consumer) │
└─────────────┘     └─────────────┘     └─────────────┘
```

## Token Types

### Access Token
- Short-lived JWT
- Contains minimal identity claims
- Delivered in JSON response body
- Used for API authorization via `Authorization: Bearer` header

### Refresh Token
- Long-lived JWT with an **absolute** lifetime fixed at login (rotation never extends it)
- Delivered exclusively via **HttpOnly, Secure, SameSite cookie**
- Never exposed in response body
- Automatically attached by browser on refresh requests
- **Rotated on every refresh**, with reuse detection (see [Refresh Token Rotation](#refresh-token-rotation))

## Authentication Flow

### 1. OAuth2 Login

```
User ──▶ OAuth2 Provider ──▶ Backend Callback ──▶ Frontend Callback
                                    │
                                    ▼
                           Generate temp UUID
                           Store with user data
                           Redirect with UUID
```

The backend generates a temporary identifier after successful OAuth2 authentication and redirects to the frontend callback page.

### 2. Session Creation

```
Frontend ──▶ Session Endpoint (with UUID header)
                    │
                    ▼
            Validate UUID (TTL ~2 min)
            Start a refresh-token family (fid + jti)
            Generate Access Token
            Generate Refresh Token
                    │
                    ▼
            Response: { accessToken: "..." }
            Cookie: [refresh token, HttpOnly]
```

### 3. Token Refresh

```
Frontend ──▶ Refresh Endpoint
                    │
            Browser auto-attaches cookie
                    │
                    ▼
            Validate refresh token (signature, tenant, ban)
            Rotate: atomically swap the family's current jti
            Generate new Access Token
                    │
                    ▼
            Response: { accessToken: "..." }
            Cookie: [NEW refresh token, same absolute expiry]
```

The refresh token **is rotated** on every refresh. The SPA does not need to do
anything: the cookie is HttpOnly and the browser replaces it transparently.

### 4. Logout

```
Frontend ──▶ Logout Endpoint
                    │
                    ▼
            Revoke the cookie's refresh-token family (server side)
            Clear refresh cookie (Max-Age=0)
            Response: 200
```

Revocation is best effort: logout always clears the cookie, even if the
revocation write fails.

## Refresh Token Rotation

### Model

Every login starts a **family**: all the refresh tokens that descend, by
rotation, from that login. Each refresh token carries:

- `fid`: the family id (random UUID)
- `jti`: the id of this token (random UUID)

The family state lives in the `refresh_token_families` collection. Only
identifiers are stored, never tokens.

| Field | Meaning |
|-------|---------|
| `_id` | family id |
| `tenantId`, `userId` | owner; every query is scoped by both |
| `currentJti` | the only jti that can be rotated |
| `previousJti`, `rotatedAt` | the jti superseded by the last rotation and when |
| `revoked`, `revokedReason`, `revokedAt` | `reuse` or `logout` |
| `createdAt`, `expiresAt` | `expiresAt` = the refresh token's `exp`; TTL index `idx_rtf_expires_ttl` purges the document after that |

Revoked families are kept until their TTL, so a revoked token keeps being refused.

### Refresh decision

`/api/auth/refresh` runs the existing checks first: signature, `tenant_id` must
match the request tenant, and the ban gate. Only then does it touch the family
state:

1. **CAS** `currentJti: presented → new` on a non-revoked family of the same
   tenant and user. If it wins, the response sets a new cookie with the new jti.
2. If the CAS loses, the presented jti equals `previousJti`, and less than
   **10 s** (`REUSE_GRACE`) have passed since `rotatedAt`: **grace**. The
   response mints an access token but no new cookie. This happens when several
   tabs refresh at the same time: the cookie jar is shared, and the winning
   response already carries the new cookie.
3. Any other superseded jti is **reuse**: the whole family is revoked, the
   response is `401`, and the cookie is cleared. The legitimate holder's latest
   token dies too, which forces a fresh login.
4. Unknown, revoked, or foreign-tenant family: `401` and the cookie is cleared.
   The family is not modified, so a cross-tenant replay cannot revoke another
   tenant's session.

The CAS makes concurrent requests safe across Cloud Run instances: exactly one
request rotates.

### Media entitlements (`RefreshCookieAuthFilter`)

`/api/media/entitlements/**` authenticates with the refresh cookie but
**never rotates it**. That path runs on GET requests from the CDN Worker. It
only performs a read-only check: the token must be the family's current jti,
or the previous jti inside the grace window, in a non-revoked family.
Otherwise the request is treated as anonymous. The CDN Worker keys its
entitlement cache on the cookie, so rotation only causes one cache miss per
rotation.

### Legacy tokens (minted before rotation)

These tokens have no `fid` or `jti`. They keep working until their first
refresh, so nobody loses their session on deploy:

- On that first refresh the token is adopted into a family whose id is
  `legacy-` + SHA-256(token), with jti `legacy`. From then on it follows the
  same rules: replaying it after the grace window is reuse.
- Logout with a legacy token creates that family already revoked.
- A legacy token that has never been rotated is still accepted by the
  entitlements filter.

### Rollback flag

The flag is `mediastore.auth.refreshRotation`, env
`MEDIASTORE_AUTH_REFRESHROTATION`, default `true`. With `false`, the service
behaves exactly as before rotation existed:

- stateless refresh tokens without `fid`/`jti`;
- no Mongo reads or writes;
- no new cookie on refresh, no server-side revocation on logout.

Tokens minted while the flag was on keep working statelessly. When the flag
is turned back on, the family state resumes where it was, and tokens minted
while it was off are adopted as legacy. Changing the flag only needs a new
Cloud Run revision, not a code change.

### Known edge case

The user is logged out on their next refresh if all of this happens:

- the client never receives a rotated cookie (response lost after the server
  committed the rotation);
- the old cookie is presented again after the grace window.

The old cookie is then indistinguishable from a stolen one. This is the
accepted trade-off of reuse detection.

## Response Codes

| Scenario | Code | Description |
|----------|------|-------------|
| Success | 200 | Token issued/refreshed |
| Logout | 200 | Session cleared (cookie + family revoked) |
| Invalid UUID | 401 | UUID expired or not found |
| Invalid Token | 401 | Token missing, expired, malformed, or from another tenant |
| Rotated token reused | 401 | Family revoked, cookie cleared |
| Revoked / unknown family | 401 | Cookie cleared |
| Banned account | 403 | `ACCOUNT_BANNED` payload |

## Security Considerations

### Cookie Configuration
- `HttpOnly`: Prevents JavaScript access
- `Secure`: HTTPS only (enforced in production)
- `SameSite=Strict`: CSRF protection
- `Path=/`: Available for all routes

### JWT Claims
Access tokens contain minimal claims:
- Subject (user identifier)
- Issued at / Expiration
- Token type

Refresh tokens contain:
- Subject (user identifier)
- Issued at / Expiration (absolute, carried over on rotation)
- `tenant_id` (must match the request tenant)
- `fid` + `jti` (rotation family and token id; absent on legacy tokens)

### Protected Endpoints
All non-public endpoints require valid Bearer token. The `AuthTokenFilter` validates tokens and establishes security context for each request.

## OAuth2 Providers

Currently supported:
- **X (Twitter)**: Primary identity provider, provides username for public profiles

Future considerations:
- Google: Viewer-only accounts (no public profile)

## User Roles

| Provider | Role | Public Profile | Username Source |
|----------|------|----------------|-----------------|
| X | Creator | Yes | OAuth username |
| Google | Viewer | No | N/A |

## Implementation References

| Component | Location |
|-----------|----------|
| Security Config | `infrastructure/security/` |
| Auth Controller | `web/auth/` |
| Auth Service | `application/auth/` |
| Refresh rotation | `application/auth/RefreshTokenRotationService` |
| Family storage | `infrastructure/persistence/auth/` (+ TTL index in `CoreIndexMigration`) |
| JWT Utilities | `infrastructure/security/jwt/` |
| OAuth2 Handlers | `infrastructure/security/oauth2/` |
