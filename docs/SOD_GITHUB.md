# GitHub in Sōd

GitHub connection is implemented in the app (device flow + personal access
token). What the code cannot do for you is register the OAuth App: that is a
one-time, owner-only step on github.com. Nothing secret is ever committed to
this repository, and the app never asks for a client secret.

## What works today, with no registration

**Personal access token.** Settings → GitHub → "Or connect with a token":
create a classic personal access token on GitHub
(Settings → Developer settings → Personal access tokens → Tokens (classic))
with the scopes `read:user`, `read:org`, `repo`, `workflow`, paste it in the
app, and it is verified against `GET /user` before it is saved. An invalid,
expired, or revoked token is rejected and nothing is stored.

## What the owner must register once (device-flow sign-in)

1. On github.com: **Settings → Developer settings → OAuth Apps → New OAuth App**.
2. Application name: `Sōd`. Homepage URL: the Sōd repository URL.
   Authorization callback URL: required by the form but unused by device
   flow — put the repository URL.
3. Register, then open the app and tick **Enable Device Flow**. Without this
   the app shows "Device flow is not enabled for this OAuth App".
4. Copy the **Client ID** (a public identifier, not a secret). Do not copy
   or share the client secret; device flow does not use it, and the app
   never accepts one.
5. In Sōd: **Settings → GitHub**, paste the client ID, save, then
   **Connect GitHub** and enter the one-time code on GitHub.

Alternatively bake the client ID into a build instead of pasting it:
`GITHUB_CLIENT_ID=<client id>` in the build environment, or
`-PGITHUB_CLIENT_ID=<client id>` on the Gradle command line. A client ID
saved in Settings overrides the build-time one. The client ID ends up in the
APK either way; that is expected — it identifies the app, it does not
authenticate it.

## Scopes requested (owner decision)

Device flow requests exactly `read:user read:org repo workflow`:

- `read:user` — identify the connected account.
- `read:org` — organization membership for organization repositories.
- `repo` — clone, push, pull requests, issues on public and private repos.
- `workflow` — push/modify `.github/workflows/` files. Kept knowingly:
  workflow files are code GitHub runs on its runners, potentially with
  repository secrets, so this scope is powerful.

Not requested: `gist`, `notifications`. The connected token stays available
to agents for repository work (owner decision); disconnect in
Settings → GitHub, and revoke in GitHub settings, to end that access.

## Honest failure states

- No client ID anywhere: the GitHub screen says sign-in cannot start and
  what to register/paste; the connect button is disabled, not silently dead.
- Wrong client ID: GitHub's rejection is shown as a client-ID problem.
- Device flow not enabled on the OAuth App: named, with where to enable it.
- Denied/expired authorization and invalid tokens: shown as such; nothing is
  saved on failure.
