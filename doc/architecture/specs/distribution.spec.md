---
title: Koma distribution
status: amended
author: Antoine Bouteiller
date: 2026-11-26
module:
  - .github/workflows/check.yml
  - .github/workflows/publish.yml
  - tools/release.nu
  - tools/commit-msg.nu
  - app/build.gradle.kts
  - buildSrc/
  - app/src/main/kotlin/app/koma/version/
  - app/src/main/kotlin/app/koma/update/
related:
  - doc/architecture/specs/app.spec.md
  - doc/architecture/specs/offline-reader.spec.md
---

# Koma distribution

## Why

Koma ships outside Google Play, to one phone. Each change to the app should reach that phone
without building on a Mac or uploading by hand. Every change ships as a new release APK on GitHub
Releases, and the installed app offers to download it, as ReVanced Manager and Morphe Manager do.

- `[G-1]` Install Koma from one stable link, which always serves the newest APK.
- ~~`[G-2]` An installed app says when a newer APK exists and downloads it on request.~~
- `[G-2.1]` An installed app says when a newer APK exists, downloads it on request, and opens
  Android's installer on it.
- `[G-3]` Publishing needs no manual step after a push to `main`, or to `develop` for a beta.
- `[NG-1]` Google Play or any other store.
- `[NG-3]` Silent APK installs. Android's installer asks each time.
- ~~`[NG-4]` Distributing the web host, or builds of branches other than `main` and `develop`.~~
- `[NG-4.1]` Builds of branches other than `main` and `develop`.
- ~~`[NG-5]` Over-the-air updates of the Contract, assets or `app.ts`.~~
- `[NG-5.1]` Over-the-air updates. Every change ships as an APK.

## Design

- `[PI-1]` One link. `https://github.com/antoine-bouteiller/koma/releases/latest/download/koma.apk`
  always serves the newest APK.
- `[PI-2]` CI is the only publisher. The release keystore lives in CI secrets; local builds never
  publish.
- `[PI-3]` The installed binary is the only version. Its `versionName` is the release's semantic
  version and its `versionCode` derives from it.
- ~~`[PI-4]` Commit messages decide releases. Conventional Commits drive semantic-release, as in
  `antoine-bouteiller/FanControl.LiquidCtl`.~~
- `[PI-4.1]` Commit messages decide releases. Conventional Commits drive `tools/release.nu`.

| Decision | Choice | Rationale |
| --- | --- | --- |
| ~~`[KD-1]` Host~~ | ~~GitHub Releases of the public `antoine-bouteiller/koma` repository. Each release is tagged `v<version>`, carries one asset, `koma.apk`, and semantic-release's notes. Releases from `develop` are prereleases (`1.2.0-beta.1`).~~ | ~~Free, no account beyond GitHub, a stable latest-asset URL, and an unauthenticated API the app can read.~~ |
| ~~`[KD-1.1]` Host~~ | ~~GitHub Releases of the public `antoine-bouteiller/koma` repository. Each release is tagged `v<version>`, carries one asset, `koma.apk`, and notes generated from its commits (`[CT-2.2]`). Releases from `develop` are prereleases (`1.2.0-beta.1`).~~ | ~~Free, no account beyond GitHub, a stable latest-asset URL, and an unauthenticated API the app can read.~~ |
| `[KD-1.2]` Host | GitHub Releases of the public `antoine-bouteiller/koma` repository. Each release is tagged `v<version>`, carries two assets, the universal `koma.apk` and `koma-arm64-v8a.apk` (`[KD-16]`), and notes generated from its commits (`[CT-2.3]`). Releases from `develop` are prereleases (`1.2.0-beta.1`). | Free, no account beyond GitHub, a stable latest-asset URL, and an unauthenticated API the app can read. |
| ~~`[KD-3]` Update banner~~ | ~~When the latest stable release's `versionCode` exceeds the installed `exactDelivery().version`'s, every screen shows "Koma X.Y.Z is available." with a Download button that opens the release's `koma.apk` URL in the browser (`[CT-3]`).~~ | ~~Exact has no API to hand an APK to Android's installer. The browser downloads it, and tapping the download installs it.~~ |
| ~~`[KD-3.1]` Update banner~~ | ~~When the latest stable release's `versionCode` exceeds the installed `BuildConfig.VERSION_NAME`'s, every screen shows "Koma X.Y.Z is available." with a Download button that opens the release's `koma.apk` URL in the browser (`[CT-3.1]`).~~ | ~~The browser downloads it, and tapping the download installs it, so the app needs no install permission.~~ |
| ~~`[KD-3.2]` Update pill~~ | ~~When the latest stable release's `versionCode` exceeds the installed `BuildConfig.VERSION_NAME`'s, every screen's header shows an Update pill. It opens a dialog, "Update available" for "Koma X.Y.Z", whose Download fetches `koma.apk` into the app's cache with its progress, then opens Android's installer on it through a `FileProvider` (`[CT-3.2]`). The app holds `REQUEST_INSTALL_PACKAGES`.~~ | ~~As in Morphe Manager: no trip through the browser and its downloads. Android's installer still asks each time (`[NG-3]`).~~ |
| `[KD-3.3]` Update pill | When the latest stable release's `versionCode` exceeds the installed `BuildConfig.VERSION_NAME`'s, every screen's header shows an Update pill. It opens a dialog, "Update available" for "Koma X.Y.Z", whose Download fetches the release's APK for the device's ABI (`[KD-16]`) into the app's cache with its progress, then opens Android's installer on it through a `FileProvider` (`[CT-3.3]`). The app holds `REQUEST_INSTALL_PACKAGES`. | As in Morphe Manager: no trip through the browser and its downloads. Android's installer still asks each time (`[NG-3]`). |
| ~~`[KD-4]` APK signing~~ | ~~One release upload keystore, used for every published APK: the keystore the AppDrop APKs used.~~ | ~~Android refuses to install over a different signer. Keeping it lets the AppDrop install update in place.~~ |
| `[KD-4.1]` APK signing | One release upload keystore, used for every published APK: the keystore the Exact APKs used. | Android refuses to install over a different signer, so every release keeps it. The AppDrop and Exact installs it updated in place are another application id, which `app.koma` does not replace. |
| ~~`[KD-6]` When an APK is built~~ | ~~When semantic-release finds a releasing commit since the last tag: `feat` (minor), `fix` or `perf` (patch), `build(deps)` (patch), or a breaking change (minor, `[KD-13]`). Its `prepare` step runs `tools/release.sh`.~~ | ~~Every release is offered to the installed app, so `docs`, `ci`, `chore`, `refactor`, `style` and `test` commits must not prompt an install.~~ |
| `[KD-6.1]` When an APK is built | When `tools/release.nu` finds a releasing commit since the last tag: `feat` (minor), `fix`, `perf` or `revert` (patch), `build(deps)` (patch), or a breaking change (minor, `[KD-13.1]`). A commit and a revert of it (`This reverts commit <hash>`) since the last tag both count as absent, from the version and the notes. It builds the APK before it publishes the release. | Every release is offered to the installed app, so `docs`, `ci`, `chore`, `refactor`, `style` and `test` commits must not prompt an install. |
| ~~`[KD-9]` Build number~~ | ~~`EXACT_VERSION` is the release version and `EXACT_BUILD_NUMBER` its `versionCode(version)` from `src/version.ts`: MAJOR·10⁶ + MINOR·10⁴ + PATCH·10² + the beta number, or 99 for a stable release. MINOR, PATCH and the beta number stay below 100.~~ | ~~Android installs over an APK only with a higher `versionCode`; a stable release outranks its betas. The first release, 0.1.0, is 10099, above every AppDrop APK.~~ |
| `[KD-9.1]` Build number | `app/build.gradle.kts` sets `versionName` from `KOMA_VERSION` (default `0.1.0`) and `versionCode` from `versionCode(versionName)` in `app/src/main/kotlin/app/koma/version/VersionCode.kt`, which `buildSrc` compiles too: MAJOR·10⁶ + MINOR·10⁴ + PATCH·10² + the beta number, or 99 for a stable release. MINOR, PATCH and the beta number stay below 100. | Android installs over an APK only with a higher `versionCode`; a stable release outranks its betas. One definition serves the build and the update check. |
| ~~`[KD-10]` Trigger~~ | ~~The `check` workflow runs separate `format`, `test` and `android` jobs.~~ | |
| `[KD-10.1]` Trigger | The `check` workflow runs on pull requests and manual dispatch. It runs `format` and a combined test and APK build job. The `publish` workflow runs on pushes to `main` and `develop` and on manual dispatch. It publishes only after `format` and `test` pass. A `develop` run fails unless `develop` contains `main`. Runs queue and are never cancelled. A release pushes only its tag, never a commit, so `develop` can be fast-forwarded to `main`. | `[G-3]`, `[NG-4.1]`. A run cancelled mid-release can leave a tag without its APK. |
| ~~`[KD-11]` Check timing~~ | ~~The app asks GitHub once per launch, and only when `version` is set. A missing release (404) means nothing to offer, not a failure.~~ | ~~GitHub allows 60 unauthenticated requests per hour per IP. The web build sets `version` only from `EXACT_VERSION`, which the dev shell defaults to native's `0.1.0`.~~ |
| `[KD-11.1]` Check timing | The app asks GitHub once per launch. A missing release (404) means nothing to offer, not a failure. | GitHub allows 60 unauthenticated requests per hour per IP. |
| ~~`[KD-12]` Commit convention~~ | ~~Conventional Commits, checked at `commit-msg` by commitlint with `@commitlint/config-conventional`, through the dev shell's git hooks.~~ | ~~A malformed message is a release semantic-release silently skips.~~ |
| `[KD-12.1]` Commit convention | Conventional Commits, checked at `commit-msg` by `tools/commit-msg.nu` through the dev shell's git hooks. The header must be `type(scope)!: subject`, at most 100 characters: type one of `build`, `chore`, `ci`, `docs`, `feat`, `fix`, `perf`, `refactor`, `revert`, `style` or `test`; scope lowercase; subject starting in lowercase, without a final period. Merge, `Revert "…"`, `fixup!`, `squash!` and `amend!` headers pass. The body is not checked. | A malformed message is a release `tools/release.nu` silently skips. |
| ~~`[KD-13]` Version line~~ | ~~Releases stay at 0.x: tag `v0.0.0` on the root commit is the base, so the first release is `0.1.0`, and a breaking change bumps the minor version. Leaving 0.x is a deliberate edit of that rule in `.releaserc.json`.~~ | ~~Koma is a pre-1.0 personal app; semantic-release would otherwise start at `1.0.0` and turn every breaking change into a major.~~ |
| `[KD-13.1]` Version line | Releases stay at 0.x: tag `v0.0.0` on the root commit is the base, so the first release is `0.1.0`, and a breaking change bumps the minor version. Leaving 0.x is a deliberate edit of `release-type` in `tools/release.nu`. | Koma is a pre-1.0 personal app. |
| `[KD-14]` Release tooling | One Nushell script, `tools/release.nu`, run from the dev shell, with the GitHub CLI. It replaces semantic-release, and `tools/commit-msg.nu` replaces commitlint, so the repository has no Node toolchain. Its versions and notes reproduce semantic-release's for every release up to `v0.6.0`. | semantic-release and commitlint were the only Node tools, and they brought a package manager, a lockfile and a pinned runtime that Renovate could bump but not lock. |
| `[KD-15]` Gradle cache | PR tests and APK assembly share a runner and restore once. The publish workflow's tests save the dependency cache and the signed build only restores it. The archive keeps downloaded dependencies, the wrapper distribution and Robolectric's Maven artifacts. It excludes transforms and task outputs. Exact keys prevent older dependencies from accumulating through fallback restores. | The old whole-directory archive grew to 4.87 GB. Parallel PR jobs restored it twice and raced to save it. |
| `[KD-16]` ABI split | `assembleRelease` packages `app-arm64-v8a-release.apk`, with only `arm64-v8a` native libraries, and `app-universal-release.apk`, with every ABI's, from one compilation. The update check picks the first `koma-<abi>.apk` among `Build.SUPPORTED_ABIS`, in the device's order, else `koma.apk`. All APKs of a release share one `versionCode`. | The native libraries of the other three ABIs are about half of the universal APK: 40.3 MB against 19.0 MB for `arm64-v8a`. The second APK costs one more packaging step, not a second build. Installs from before the split look for `koma.apk` only, and devices of other ABIs keep using it. |

```mermaid
flowchart TB
  P["push to main or develop"] --> G["format · test"]
  G --> S["tools/release.nu: commits since the last tag"]
  S -->|"no releasing commit"| X["nothing published"]
  S -->|"next version X.Y.Z"| B["assembleRelease with KOMA_VERSION=X.Y.Z<br/>universal and arm64-v8a APKs, versionCode(X.Y.Z)"]
  B --> R[("GitHub release vX.Y.Z<br/>koma.apk · koma-arm64-v8a.apk · notes")]
  R --> Ph["phone: pill on launch → in-app download → installer"]
```

## Outcome

- `[SO-1]` The phone installs Koma from one stable GitHub Releases link, which serves the newest
  release-signed APK. — demonstrated by `[VC-1.2]`
- `[SO-2]` A push to `main` with a releasing commit publishes a new APK with a higher semantic
  version and `versionCode`, and the installed app offers it at its next launch; installing it
  takes the user's confirmation. — demonstrated by `[VC-1.2]`, `[VC-3.2]`
- ~~`[SO-3]` A push whose commits are none of `feat`, `fix`, `perf`, `build(deps)` or a breaking
  change publishes nothing. — demonstrated by `[VC-2]`~~
- `[SO-3.1]` A push whose commits are none of `feat`, `fix`, `perf`, `revert`, `build(deps)` or a
  breaking change publishes nothing. — demonstrated by `[VC-2]`, `[VC-4]`
- `[SO-4]` PR tests and APK assembly share one dependency restore and the same local Gradle
  state. — demonstrated by `[VC-5.1]`
- `[SO-5]` An `arm64-v8a` phone updates from `koma-arm64-v8a.apk`; a device of another ABI, or a
  release without that asset, updates from `koma.apk`. — demonstrated by `[VC-6]`

## Contracts

### [CT-1.1] Build

Kind: config · Anchor: `app/build.gradle.kts`

~~`[CT-1]` Manifest~~: `app.json` is gone.

```kotlin
val komaVersion = System.getenv("KOMA_VERSION") ?: "0.1.0"
defaultConfig {
    applicationId = "app.koma"
    versionName = komaVersion
    versionCode = versionCode(komaVersion)
}
```

The APK links no update store (`[NG-5.1]`). A release build is signed by `KOMA_KEYSTORE` with
`KOMA_KEYSTORE_PASSWORD`, `KOMA_KEY_ALIAS` and `KOMA_KEY_PASSWORD`, else by the debug key.

### [CT-2.3] Publish job

Kind: boundary · Anchor: `tools/release.nu`

~~`[CT-2.2]` Publish job, carrying `koma.apk` alone~~: the same job, also carrying
`koma-arm64-v8a.apk` (`[KD-16]`).

~~`[CT-2]` Publish job, with the `EXACT_*` build variables~~: the same job, with `KOMA_*` ones.

~~`[CT-2.1]` Publish job, run by semantic-release~~: the same job, run by `tools/release.nu`.

```yaml
# .github/workflows/publish.yml, job `publish`; secrets list the job's inputs
on: { push: { branches: [main, develop] }, workflow_dispatch: {} }
needs: [format, test]
permissions: { contents: write }
env:
  GITHUB_TOKEN: "${{ github.token }}"
  KOMA_KEYSTORE_PASSWORD: "${{ secrets.EXACT_KEYSTORE_PASSWORD }}"
  KOMA_KEY_ALIAS: "${{ secrets.EXACT_KEY_ALIAS }}"
  KOMA_KEY_PASSWORD: "${{ secrets.EXACT_KEY_PASSWORD }}"
secrets:
  EXACT_KEYSTORE_BASE64:    # release upload keystore, base64; written to a file named by KOMA_KEYSTORE
```

```sh
tools/release.nu [--dry-run]   # branch from GITHUB_REF_NAME: main or develop, else it fails
# last: the highest tag v<version> reachable from HEAD; on main, stable tags only
# next on main:    last bumped by the highest release type since last (`[KD-6.1]`)
# next on develop: last bumped, with -beta.1; after a beta, the higher of that beta's
#                  next number and the latest stable version bumped, with -beta.1
# --dry-run prints next and its notes, and stops
KOMA_VERSION=<next> ./gradlew --no-daemon assembleRelease
cp app/build/outputs/apk/release/app-universal-release.apk koma.apk
cp app/build/outputs/apk/release/app-arm64-v8a-release.apk koma-arm64-v8a.apk
git fetch origin <branch>      # unless origin/<branch> is HEAD or behind it: nothing published, exit 0
gh release create v<next> koma.apk koma-arm64-v8a.apk --target <HEAD> --title v<next> --notes-file - [--prerelease]
```

```md
## [<next>](<repo>/compare/<last>...v<next>) (<UTC date>)

### ⚠ BREAKING CHANGES        # the `BREAKING CHANGE:` footer, else the subject
### 🎉 New Features           # feat
### 🐛 Bug Fixes              # fix
### 📦 Dependency Updates     # build(deps)
### 📚 Documentation          # docs

* **<scope>:** <subject> ([<short hash>](<repo>/commit/<hash>))
```

Empty sections are left out, and other types are not listed. Entries sort by scope, then subject.
Several `build(deps)` bumps of one package in a release, titled
`update <package> ( <from> ➜ <to> )` by Renovate, make one entry from the oldest `<from>` to the
newest `<to>`, linking every commit.

The keystore file is written under `$RUNNER_TEMP`, never into the workspace. A failed step fails
the job. A failed build creates no tag or release, since `gh release create` creates the tag with
the release. A run whose branch moved on during its build publishes nothing, so the newer run
releases its commits too, as semantic-release did. The secrets keep their `EXACT_*` names; renaming them is a change in the repository
settings.

### [CT-3.3] Update pill

Kind: api · Anchor: `app/src/main/kotlin/app/koma/update/`

~~`[CT-3.2]` Update pill, offering `koma.apk` alone~~: the same pill, offering the APK for the
device's ABI (`[KD-16]`).

~~`[CT-3]` Update banner, in `app.contract` and `app.ts`~~: the same behavior, in `update/`.

~~`[CT-3.1]` Update banner~~: a header pill and an in-app download replace the banner and its
browser download.

```kotlin
data class Release(val version: String, val url: String)   // url: the chosen APK asset

// GET /repos/antoine-bouteiller/koma/releases/latest (stable only), 10 s timeout.
// 404 → null. The APK is the first asset of koma-<abis[0]>.apk, koma-<abis[1]>.apk, …, koma.apk;
// none of them → IOException. versionCode(V) of tag `v<V>` > versionCode(installed) → Release;
// otherwise null. Any other failure throws.
fun newerRelease(http: OkHttpClient, installed: String, abis: List<String>): Release?

// Writes <apk>.part, then moves it to apk; a non-2xx reply throws HttpException.
fun downloadApk(http: OkHttpClient, url: String, apk: File, onProgress: (done: Long, total: Long?) -> Unit)

sealed interface UpdateStep { Offered · Downloading(done: Long, total: Long?) · Downloaded · Failed }
// null: no pill. The dialog's body is a Summary (installed → offered version) or a Progress.
fun updateState(step: UpdateStep?, dialogOpen: Boolean, installed: String): UpdateState?

// Asks once, with BuildConfig.VERSION_NAME and Build.SUPPORTED_ABIS; a failed check shows no pill and is not retried.
// act(): Offered or Failed → download to cacheDir/update/koma.apk, then installApk;
//        Downloaded → installApk again, without downloading.
class UpdateViewModel(container: AppContainer) : ViewModel() { val state: StateFlow<UpdateState?> }

// AppContainer seam: ACTION_VIEW on a FileProvider URI (authority <applicationId>.update).
val installApk: (File) -> Unit
```

The dialog follows Morphe Manager's update dialog in the app's own parts: a 28 dp card headed by
the launcher icon, the step's title in the header font and "Koma X.Y.Z" under it. The body is a
card of version pills, "v0.1.0 → v2.0.0", over the step's message, or, while downloading, a wavy
ring around the percent and the megabytes fetched. A full-width tonal `PillButton` carries the
step's action, over an outlined one that closes the dialog.

| Step | Pill | Title | Body | Action | Dismiss |
| --- | --- | --- | --- | --- | --- |
| Offered | Update | Update available | Koma downloads it, then Android's installer asks to replace this version. | Download | Later |
| Downloading | `N%`, or Downloading | Downloading update | Ring: `N%`, "3.2 MB of 18.4 MB" (or "3.2 MB"); indeterminate without a size | none | Close |
| Downloaded | Install | Ready to install | Android's installer asks to replace this version. | Install | Later |
| Failed | Update | Download failed | Version pills, then an error notice: The download failed. Check the connection and try again. | Retry | Later |

Test tags: `update-pill`, `update-dialog`, `update-title`, `update-subtitle`, `update-message`,
`update-error`, `update-progress`, `update-size`, `update-action`, `update-dismiss`. Dismissing
closes the dialog; a download under way goes on. The planned Android progress notification and
APK cancellation are specified in `doc/architecture/specs/offline-reader.spec.md` `[CT-5]`.

### [CT-4] Publication invariants

Kind: invariant · Anchor: null

- Every published APK is signed by the release keystore, and its `versionCode` is higher than the
  one before.
- A release tagged `v<version>` carries an APK whose `versionName` is `<version>` and whose
  `versionCode` is `versionCode(<version>)`.

## Acceptance

`[VC-1.1]`, `[VC-2]` and `[VC-4]` are manual qualifications against GitHub and a phone, which CI
does not have.

- ~~`[VC-1]` Given Koma installed from release `v4` or the AppDrop link, when the first push after
  this change runs `publish`, then release `v0.1.0` exists with `koma.apk` and notes, the
  latest-asset link serves it, and installing it replaces the earlier install without
  uninstalling. Given `v0.1.0` installed, when a `fix:` commit is pushed to `main`, then release
  `v0.1.1` appears, and the next launch shows "Koma 0.1.1 is available."; Download opens the
  browser on `v0.1.1`'s `koma.apk`.~~
- ~~`[VC-1.1]` When the first push of the restarted history runs `publish`, then release `v0.1.0`
  exists with `koma.apk` and notes, it is the only release, the latest-asset link serves it, and
  installing it by hand adds `app.koma`. Given `v0.1.0` installed, when a `fix:` commit is pushed
  to `main`, then release `v0.1.1` appears, and the next launch shows "Koma 0.1.1 is available.";
  Download opens the browser on `v0.1.1`'s `koma.apk`, and installing it updates in place.~~
- `[VC-1.2]` When the first push of the restarted history runs `publish`, then release `v0.1.0`
  exists with `koma.apk` and notes, it is the only release, the latest-asset link serves it, and
  installing it by hand adds `app.koma`. Given `v0.1.0` installed, when a `fix:` commit is pushed
  to `main`, then release `v0.1.1` appears, and the next launch shows the Update pill; its
  dialog's Download fetches `v0.1.1`'s `koma.apk`, Android's installer opens on it, and installing
  it updates in place. — demonstrates `[SO-1]`, `[SO-2]`
- `[VC-2]` When a push to `main` carries only `docs:` and `ci:` commits, then the `publish` run
  ends with "There are no relevant changes, so no new version is released" and no release.
  — demonstrates `[SO-3]`
- ~~`[VC-3]` In `app.test.contract`, with `version` 0.1.0: a stubbed latest release `v2.0.0` with
  `koma.apk` shows `update-text` "Koma 2.0.0 is available." and holds that asset's URL; a stubbed
  `v0.1.0` shows no `update-banner`.~~
- ~~`[VC-3.1]` In a Robolectric test with installed version 0.1.0: a stubbed latest release `v2.0.0`
  with `koma.apk` shows `update-text` "Koma 2.0.0 is available.", and `update-now` opens that
  asset's URL; a stubbed `v0.1.0` shows no `update-banner`.~~
- `[VC-3.2]` In a Robolectric test with installed version 0.1.0: a stubbed latest release `v2.0.0`
  with `koma.apk` shows `update-pill`; its dialog is titled "Update available" for "Koma 2.0.0",
  and `update-action` downloads the stubbed APK and hands that file to `installApk`. Tapping it again
  hands the file over again without a second request. A failing download says so and retries.
  A stubbed `v0.1.0` shows no `update-pill`. — demonstrates `[SO-2]`

- `[VC-4]` In a clone where a published release's tag is deleted, `tools/release.nu --dry-run` at
  that tag's commit prints its version and its published notes, for every release up to `v0.6.0`.
  On `develop`, a `fix` after `v0.1.0` gives `0.1.1-beta.1`, then `0.1.1-beta.2`; a `feat` after
  `v0.1.1-beta.1` gives `0.2.0-beta.1`. — demonstrates `[SO-3.1]`
- ~~`[VC-5]` In GitHub Actions, run a PR check twice with unchanged Gradle inputs. The first run
  saves one dependency archive on a miss. The second restores it once, then runs tests and lint
  and uploads the debug-signed release APK from the same job.~~
- `[VC-5.1]` In GitHub Actions, run a PR check twice with unchanged Gradle inputs. The first run
  saves one dependency archive on a miss. The second restores it once, then runs tests and lint
  and uploads the debug-signed universal and `arm64-v8a` release APKs from the same job.
  — demonstrates `[SO-4]`
- `[VC-6]` In `NewerReleaseTest`, with ABIs `arm64-v8a` then `armeabi-v7a`, a release carrying
  `koma.apk`, `koma-armeabi-v7a.apk` and `koma-arm64-v8a.apk` offers `koma-arm64-v8a.apk`. With
  ABIs `x86_64` then `x86`, a release carrying `koma.apk` and `koma-arm64-v8a.apk` offers
  `koma.apk`. A release with neither `koma.apk` nor a matching ABI asset throws `IOException`.
  — demonstrates `[SO-5]`

## Caveats

- ~~`[C-1]` Not yet run: `publish` on a runner, and the banner on Android. Exact's native `fetch`
  is assumed to send the explicit `User-Agent` header GitHub requires. `[VC-1]` is the first run
  of both.~~
- ~~`[C-1.1]` Not yet run: `publish` on a runner, and the banner on Android. OkHttp sends
  `User-Agent: koma`, which GitHub requires, on every request. `[VC-1.1]` is the first run of both.~~
- ~~`[C-1.2]` Not yet run: `publish` on a runner, and the pill's download and installer hand-off on
  Android. OkHttp sends `User-Agent: koma`, which GitHub requires, on every request. `[VC-1.2]` is
  the first run of both.~~
- `[C-1.3]` Not yet run: the pill's download and installer hand-off on Android. OkHttp sends
  `User-Agent: koma`, which GitHub requires, on every request. `[VC-1.2]` is its first run.
- ~~`[C-2]` The AppDrop install (version 3) and release `v4` have no banner for semantic-version
  tags. Each moves to `v0.1.0` by one manual install, after which it updates in place.~~
- `[C-2.1]` The AppDrop and Exact installs (`io.github.antoinebouteiller.koma`) have no path to
  `app.koma`. Release `v0.1.0` is installed by hand beside them, and they are uninstalled by hand.
- ~~`[C-3]` Tests that do not stub GitHub reach the real API, because the dev shell sets
  `version`. They assert nothing about the banner, so a rate limit or a new release does not
  change their outcome.~~
- `[C-4]` The check runs at launch only. An app kept in the background sees a newer release at its
  next cold launch.
- `[C-5]` Losing the release keystore means uninstalling Koma before installing an APK signed by a
  new one. The keystore is kept outside the repository, in a password manager, as well as in CI
  secrets.
- `[C-6]` Anyone with the link can install Koma. Accepted for a personal app.
- `[C-7]` A beta install is offered only stable releases, since `releases/latest` skips
  prereleases. A newer beta is installed by hand from the Releases page.
- `[C-8]` Android blocks opening the installer from the background. When the download ends after
  the user left Koma, nothing opens, and the dialog's Install opens it on return.
- `[C-9]` The first install from the app makes Android ask to let Koma install unknown apps.
- ~~`[C-10]` Not yet run: `tools/release.nu` publishing on a runner. `[VC-4]` covers its versions and
  notes, not `gh release create`. The next releasing push is its first run.~~
- `[C-11]` Unlike semantic-release, the notes do not link issue references, and a release does not
  comment on the pull requests it ships.
