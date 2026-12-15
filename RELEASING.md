# Releasing

A release is a pushed `v*` tag. `.github/workflows/release.yml` builds everything; the **tag name
picks the channel**, and CI refuses a tag cut from the wrong branch.

| | Stable | Alpha |
|---|---|---|
| Tag | `v0.12.0` | `v0.12.0-alpha.1`, `-alpha.2`, … |
| Cut from | `main` | `dev` |
| GitHub Release | normal (becomes `releases/latest`) | pre-release (never `latest`) |
| Docker | `:v0.12.0` + `:latest` | `:v0.12.0-alpha.1` + `:alpha` |
| `supermux.dev/versions.json` | `channels.stable` (and `channels.alpha`, unless a newer alpha is out) | `channels.alpha` only — `channels.stable` is carried over untouched |
| Pinned `docker-compose.yml` on supermux.dev | rewritten | not touched |
| npm `@supermux/core` + `supermux-core` | `0.12.0` as `latest` | `0.12.0-alpha.1` as `next` |

## The core on npm

`@supermux/core` and its `supermux-core` alias ship with every tag, at the tag's version: the
`publish-core` job in `release.yml` stamps it (`scripts/set-core-version.mjs`) into both packages,
`LIBRARY_VERSION` and the examples, runs the core's checks, then publishes. The version in the
source is not bumped by hand. It runs after the GitHub Release, so a failed lane publishes nothing;
a rerun skips a version that is already on npm. Publishing uses npm trusted publishing: each
package's trusted publisher on npmjs.com must be GitHub, `UstaLabs/supermux`, `release.yml`.

## Cutting an alpha

```sh
git checkout dev && git pull
git tag v0.12.0-alpha.1 && git push origin v0.12.0-alpha.1
```

## Cutting a stable

```sh
git checkout main && git merge dev && git push
git tag v0.12.0 && git push origin v0.12.0
```

## What's new

Every stable release ships an in-app **What's new** edition for what it brings: the page the app offers once after
an update (`apps/ui/src/commonMain/composeResources/files/whatsnew/<version>.html`, listed in `EDITIONS` in
`ui/whatsnew/WhatsNew.kt`). Its chapters are the big new features, each a real-app scene from the website's kit
(UstaLabs/supermux-website `app/*-scene.js`, bundled by `bun scripts/sync-site-kit.ts <website sha>`), in English
and Turkish; smaller items are one line each under "Also in this release". Ahmet sees a preview before it is built.

- Start it while the release is being assembled, not at tag time: each landed card with something a user can see
  is a candidate chapter.
- The edition is the release's notes: `scripts/whatsnew-notes.ts` writes GitHub's "What's new" and the store text
  from it. A chapter can carry `"since"` (an earlier release that shipped without an edition); GitHub's notes leave
  those out, the store text keeps them.
- Gate: the release PR (`Release vX.Y.Z`, dev → main) fails CI's `whatsnew` job without the edition, and
  release.yml's classify job fails the tag. A release with nothing to show (a hotfix) says why on a line of its own
  in the release PR: `No What's new: <reason>`.

## Who gets prompted

A build follows a channel according to **its own version**: a build whose version has a
pre-release suffix (`0.12.0-alpha.1`) reads `channels.alpha`; every other build reads
`channels.stable`. So:

- Opting in to the alpha = installing an alpha build (from the GitHub pre-release). From then on
  it updates alpha → alpha → the next stable on its own.
- A stable install is never offered an alpha — nothing it reads changes on an alpha tag.
- Leaving the alpha = reinstalling a stable build. An alpha may have migrated `~/.mux`, so
  there is no automatic downgrade.

Pre-release numbers compare numerically (`alpha.9 < alpha.10`). Keep the `alpha.N` shape.

`workflow_dispatch` is a dry run: it builds and smokes everything and publishes nothing.
