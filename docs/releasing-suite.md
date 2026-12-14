# Releasing the KSL suite

How to cut a `ksl-suite.zip` release so the one-command installers (`install.sh` /
`install.ps1`) have something to download. This is the **only** way the KSL apps, servers
and `kslpkg` are distributed.

The suite is OS-independent (JARs + plain-text launchers), so **one build on any one
OS** produces the payload for macOS, Windows, and Linux — there are no per-OS runners.

## Prerequisites

- **Java 21**, and the `gh` CLI authenticated to `rossetti/KSL`.
- Run every command below **from the repo root** (not from this file's directory).
- **Build and test wherever you work; `main` is needed only at the end.** Nothing about producing or
  checking a release requires `main`. The zip is built from whatever is checked out, and
  `./install.sh --from build/ksl-suite.zip` installs that file directly — no network, nothing
  published — so the whole install can be exercised, upgrade included, on a development branch.

  Exactly three things need `main`, and all three come after you are satisfied:

  1. **The tag.** `gh release create` tags a commit; it should be one on `main` so the release is
     reproducible from there.
  2. **`manifest.json`.** The installers read it from `main`, not from the release, so a new version
     is not live until it is committed there.
  3. **The `curl … | bash` smoke test.** It fetches `install.sh` from `main`, so it can only run
     afterwards — which is the point of it.

  So: merge to `main` when the thing is proven, then run steps 4–5 **from `main`** so the tag points
  at the merged commit and the manifest lands where the installers actually look.

- **Quit any running KSL Server (and the apps) before installing.** The installer unpacks with
  `unzip -o`, replacing every jar. It happens to unlink and recreate rather than truncate in place,
  so a running JVM keeps reading its old inode and does not crash — but it is then the *previous*
  release running against the *new* `examples/` folder, which the installer deletes and replaces
  outright and which is read by path, not from the pinned classpath. A server left running through
  an install can therefore load example bundles built against a KSLCore it does not have. Quit
  first and the question does not arise.

- **`install.sh`, `install.ps1` and `manifest.json` must exist on `main`.** The one-liner fetches the
  installers, and those in turn fetch the manifest, from `raw.githubusercontent.com/rossetti/KSL/main`.
  If they aren't there the install 404s before it ever reads the manifest. That was a real gate for the
  *first* release, when the distribution work was still on a feature branch; afterwards it is a check
  rather than an obstacle:

  ```
  git ls-tree --name-only origin/main -- install.sh install.ps1 manifest.json
  ```

  All three must be listed.
- If book content changed, the repo-root **`_book/`** must be freshly rendered before
  building — the **KSL Server** (`Servers/suite`, whose `book` capability backs
  `search_textbook`) bakes in that content and degrades *silently* to empty search if it was
  missing.
- **Build the animation web player before building the suite.** The Animation app's
  *Export to HTML…* action and the MCP `render_animation_html` tool both embed this bundle in
  the page they produce, and it is packaged into KSLApp as a resource. It is built by the
  standalone `KSLAnimationCore` project, which is deliberately **outside** the root build so
  that an ordinary `./gradlew build` needs no Node.js — which also means an ordinary build does
  not produce it, and a suite built without it ships an app whose export action is disabled.

  ```
  ./gradlew -p KSLAnimationCore jsBrowserProductionWebpack
  ./gradlew :KSLApp:checkAnimationPlayerPackaged
  ```

  The second command fails unless the player is built, is newer than every source it is compiled
  from, and is the copy packaged into KSLApp. The player compiles KSLCore's trace format and
  KSLApp's replay by path, so a change to either (a new trace event, a replay fix) reaches the
  exported animations only through a rebuild, and a stale player otherwise ships without a word.
  The first command needs Node.js, which Gradle downloads on first use — so this step (unlike the
  rest of a release) needs network access the first time it runs on a machine.

- **Check what the KSLCore changes do to the apps, before cutting.** The apps are updated with
  each release, and what a KSLCore change does to them is found either now or after the release,
  by someone using them. From the commit to be released:

  ```
  ./gradlew assemble test --continue
  ./gradlew -p KSLAnimationCore jsTest
  python3 -I docs/release-tools/api_diff.py <KSLCore-<previous release>.jar> KSLCore/build/classes/kotlin/main
  ```

  1. **Every module builds and passes.** The KSLExamples suite takes the longest; add
     `-Dksl.checkInvariants=true` when the release changes resources or the process view.
  2. **The browser player's own tests pass.** Its build is outside the root build, so nothing
     else compiles or tests it.
  3. **Old bundles still load.** The script lists the public JVM API of the previous release that
     the build no longer has; a bundle JAR compiled against that release calls those signatures.
     The previous release's jar is in the Gradle cache
     (`find ~/.gradle/caches -name 'KSLCore-<version>.jar'`) or on Maven Central.
  4. **Read the change for what the apps show.** A new `@KSLControl` property appears in every
     app's control list and in `describe_model`; a new trace event or resource state reaches the
     animation renderers; a change of results reaches the release notes and the book. Find them
     with `git diff <previous tag>..HEAD -- KSLCore/src/main`.

## Steps

1. **Set the version, and write the notes.** `kslSuiteVersion` in `gradle.properties` is the
   **single source of truth** — the shipped jars stamp their `Implementation-Version` from it,
   so `/version`, `/health`, the console, and the MCP `serverInfo` all report exactly this. Bump
   it to `X.Y.Z` and commit it **wherever the work lives** — bumping it before the merge means the
   commit that reaches `main` already carries the right version, so the tag names what the
   binaries report. Build and install from that branch to check the release before merging;
   the merge is then a fast-forward and step 2 rebuilds the same tree.

   **Two documents need a per-release touch, in the same commits, on the same branch** — so the
   commit reaching `main` carries them and the release body can link to an anchor that exists:

   - **`docs/release-notes.md`** — add a section for this version above the previous one. House
     style: `## X.Y.Z — a short subtitle naming the change`, then the date and whether KSLCore
     moved, then a bold lead sentence per user-visible change written from the user's side (what
     was wrong, what is different now), not from the code's. Add an **Upgrading** paragraph
     whenever the fix cannot deliver itself — see below.
   - **`README.md`**, the `## Release Notes` section — it carries **one blurb per cadence,
     current only**, deliberately: a reader at the top of the repository wants to know what they
     get by installing today, and history is one link away. Replace the suite blurb (and the
     library blurb if KSLCore also released), and update the version examples in the intro
     sentence. Do not append; the section grew to six stale releases once already.

   > **The recurring upgrade trap.** A fix inside `bin/ksl` or `bin/ksl.ps1` does not protect the
   > update that delivers it — the *previous* release's script runs that update. This bit 0.3.6
   > (the new `skills/` folder was left in `.support/`) and 0.3.7 (the running-server guard did
   > not guard its own arrival). Whenever a release touches the updater, say so in both the notes
   > and the GitHub release body. Fixes in `install.sh` / `install.ps1` are the opposite: the
   > one-liner fetches them from `main`, so they take effect the moment `main` is pushed.

2. **Build + stamp.** From `main`, build `build/ksl-suite.zip` and write a stamped manifest to
   `build/release/manifest.json` — the version, the `suite-vX.Y.Z` asset URL, and the zip's
   SHA-256 (the `items` catalog is carried over unchanged):

   ```
   ./gradlew stampSuiteManifest -PkslVersion=R1_7_1
   ```

   The task builds the zip first (it depends on `packageKSLWork` → `assembleKSLWork`), then
   prints the exact `gh release create …` command for step 4.

   > **`-PkslVersion` names the KSLCore release the shipped code index cites** — the release
   > branch (`R1_7_1`, …) of the library this suite ships on. Every source link the KSL Server's
   > code search hands a student is a line range at that ref; left on `develop` they drift as
   > `develop` moves. The task refuses an index still citing `develop` or `main`;
   > `-PallowUnpinnedCodeIndex` overrides that, for a dry run only.

   > **`-PreleaseVersion=X.Y.Z` restamps the manifest and tag *only*** — it does **not** change
   > the version baked into the jars (that is always `kslSuiteVersion`). Passing a value that
   > differs from `kslSuiteVersion` would ship a server that reports a different version than
   > its own release. For a real release, set the version in step 1; use `-PreleaseVersion`
   > only for a dry run.

3. **Verify the payload.**

   - **An update over an older install starts the server.** Installs the zip into a scratch folder,
     plants an older release's jars, runs the real `ksl update --from` the zip, checks that a plain
     `ksl update` at the installed version stops with "already at", and requires
     `/health` to answer UP (macOS / Linux). 0.4.0 shipped without this and its server died on every
     updated install. It checks the zip step 2 built and stamped, and never rebuilds it:

     ```
     ./gradlew checkUpdateOverOldInstall
     ```

   - **The desktop icon families are complete.** This also runs during assembly, but invoke
     it directly when reviewing an artwork or export change:

     ```
     ./gradlew validateKSLAppIcons
     ```

   - **The stamped manifest's `items` catalog is intact** (its checksum is checked in step 4).
   - **The KSL Server's book capability has content.** The suite bakes `_book/` in at build
     time and degrades *silently* to empty search if it was missing, so verify rather than
     assume: start the KSL Server and check its console (or `/status`) — the **book**
     capability should report its chunk count, not "not rendered." **0 chunks / "not
     rendered"** means `_book/` wasn't rendered; render it, copy it into the repo root, and
     rebuild before releasing.

4. **Publish the release** (uploads the zip). The body is what GitHub shows on the releases tab
   and in notification emails, so make it say what changed and carry any upgrade warning — most
   people never open `docs/release-notes.md`. Summarise this release in a sentence or two, link
   the section written in step 1, and repeat the upgrade trap if it applies. First confirm that the
   zip about to be uploaded is the one stamped: any build since step 2 that rebuilt it fails here,
   rather than in every install, which refuses a zip whose checksum is not the manifest's. If it
   fails, rerun step 2 with the same `-PkslVersion`, then this check.

   ```
   ./gradlew checkSuiteStamp
   ```

   ```
   gh release create suite-vX.Y.Z build/ksl-suite.zip \
     --title "KSL Suite X.Y.Z" \
     --notes "<one or two sentences on what changed>. Full notes:
   https://github.com/rossetti/KSL/blob/main/docs/release-notes.md#xyz--<anchor>

   <upgrade warning, when the release touches the updater>"
   ```

   The anchor is the release-notes heading lowercased with punctuation dropped and spaces as
   hyphens — `## 0.3.7 — installing over a running KSL` becomes
   `#037--installing-over-a-running-ksl`. Check the link after publishing; it only resolves once
   step 1's commit is on `main`.

5. **Commit the stamped manifest** so the installers see the new version:

   ```
   cp build/release/manifest.json manifest.json
   git commit -am "Release KSL Suite X.Y.Z"
   git push
   ```

6. **Smoke-test** on a clean machine (or a scratch `KSLWORK`):

   ```
   curl -fsSL https://raw.githubusercontent.com/rossetti/KSL/main/install.sh | bash
   ```

   Check more than successful startup:

   - **macOS:** all eight apps have distinct Launchpad and Finder icons; opening each app
     preserves that identity in the Dock. `plutil -p` reports a unique
     `io.github.rossetti.ksl.<app>` identifier and the expected `CFBundleIconFile`, and
     `codesign --verify --deep --strict` succeeds.
   - **Windows:** the KSL Start Menu folder shows eight distinct shortcut icons, and the
     matching icon remains on the running window and taskbar.
   - **Linux:** each generated desktop entry has the matching menu icon and launches normally.
   - On every available platform, run `ksl refresh`, a whole-suite `ksl update --force`, and one
     individual app update with `--force`; icons must remain correct after each entry point is
     rebuilt. From 0.4.4, a plain `ksl update` at the published version says "already at" and stops,
     so without `--force` nothing is rebuilt.
   - **The KSL Server works end to end.** The suite ships `Servers/suite` (the **KSL Server**).
     Open **KSL Server** (Launchpad / Start Menu → KSL / applications menu) so its menu-bar /
     system-tray lamp turns green, choose **Open Console** — it opens at
     `http://127.0.0.1:3001/admin` — click **Connect** to configure a client with one click,
     restart that client (needed after any server restart, not just the first configuration),
     and confirm a first tool call (e.g. *"search the textbook for event
     scheduling"*, which exercises the book capability from step 3). The console's **Usage
     study** region exports the local study log as `.jsonl` (all fields) or `.csv` (15
     columns), with filenames `ksl-usage[-<label>]-<date>.<ext>`.

## Notes

- **A `--from` install reports the *previous* version, and that is not a failed upgrade.** The
  installer prints whatever it finds in `manifest.json` (`VER=` in `install.sh`), and stamping
  deliberately writes `build/release/manifest.json` without touching the tracked file — copying it
  over is step 5. So `VERSIONS.txt` and `ksl list` show the old version while the shipped jars are
  the new one. To check the real version, read a jar's manifest
  (`unzip -p .../Servers/suite/ksl-server.jar META-INF/MANIFEST.MF | grep Implementation-Version`)
  or the server's `/version`; both come from `kslSuiteVersion`.
- **Restarting the KSL Server orphans the bridges that clients connect through.** Each MCP client
  session runs a `ksl-bridge` process pointed at `http://127.0.0.1:3001/`. Those survive a server
  restart, keep executing their old jar, and hang instead of reconnecting — a tool call times out
  rather than failing fast. `/status` settles it: if `served` is still 0, the request never
  arrived. Restart the client after restarting the server, not just when first configuring it.
- **Empty `sha256`** in the committed manifest is allowed — the installer just skips
  integrity verification. Stamping fills it so downloads are checked.
- **`ksl update`** on an already-installed machine re-reads the manifest and pulls the
  new zip; no reinstall needed. From 0.4.4 it stops when the published version is already installed;
  `ksl update --force` reinstalls it.
- **Release publishing stays manual.** Steps 2–5 are not automated: the release bakes in the
  git-ignored `_book/` (see the prerequisite above), so a CI runner would silently ship an empty
  textbook unless it first renders `_book/` and guards on a non-zero chunk count. Until that's
  solved, the manual path here is the source of truth. (A separate `build.yml` CI verifies
  compilation + tests on every PR to `main`, or when started by hand, but it does not publish.)

## The animation pack (a second, optional asset)

`ksl-animations.zip` is a **separate** release asset. It is not part of `ksl-suite.zip` and the installer
never looks at it: most people installing the apps will never open these, and a download nobody asked for
is the wrong place for 29 MB of simulation traces. Anyone who wants them takes the zip from the release
page.

Inside are fourteen self-contained pages — one per bundled animation model — plus an `index.html` that
links them. Each page carries its player, its trace and its polished layout inside it, so it plays by
double-clicking with nothing installed and nothing served, and a single page can be sent to a student on
its own. Compressed, the set is about 4 MB.

```bash
./gradlew -p KSLAnimationCore jsBrowserProductionWebpack   # the browser player
./gradlew packageAnimations                                # -> build/ksl-animations.zip
```

Two commands, from a fresh clone. `packageAnimations` runs any model whose trace is not already in
`build/showcase` — fourteen captures take about fifteen seconds — and uses the `.lay.toml` layouts committed
under `docs/animations/layouts`, so it needs nothing that is not in the repository. It deliberately does
**not** regenerate those layouts: that is the polish workflow (`polish-<model>.py` then
`publishAnimationLayouts`), and it depends on script output that is not committed.

If it reports a model with **no polished layout**, the bundle has gained a model nobody has polished. That
is a person's job, not something the release should paper over.

The flocking model is deliberately left out of the **download**: eighty agents stepping at a small interval
write 130,000 position events, so its trace alone would be a third of the pack. It still ships in the suite,
and its trace is still captured — everything downstream of a trace needs one, so the polish workflow works
straight after this task with nothing captured by hand. The exclusion list is `AnimationsPackage.excluded`,
with the reason beside it.

Upload `ksl-animations.zip` alongside `ksl-suite.zip` when publishing the release. Unlike the suite asset
it is not referenced by `manifest.json`, so nothing needs stamping and nothing breaks if it is absent.

## The published gallery (a separate repository)

[`rossetti/KSL-Animations`](https://github.com/rossetti/KSL-Animations) is the GitHub Pages site at
**https://rossetti.github.io/KSL-Animations/** — a landing page, a gallery, and one playable page per
bundled animation. It is a *generated* site living in its own repository, so nothing about it is part of
`ksl-suite.zip` and it is published by pushing, not by `gh release`.

**Regenerate it whenever the shipped models or the player change**, which a release is exactly the occasion for. The
pages, traces, layouts and posters are all derived from the animation bundle's manifest and the committed
`.lay.toml` layouts, so a release that adds, removes or re-polishes a model leaves the site describing the
previous one — and a stale generated site looks precisely like a current one.

From a KSL checkout, with `KSL-Animations` cloned beside it:

```
./gradlew -p KSLAnimationCore jsBrowserProductionWebpack
./gradlew buildAnimationSite -Pout=../KSL-Animations
```

The same player build the suite needs (see Prerequisites), so in a release you have already run it. The
second command writes the generated half — per-animation pages, gzipped traces, layouts as JSON,
`animations.json`, the poster images and the player — and leaves the hand-written half alone:
`index.html`, `gallery.html`, `assets/site.css` and `catalog.toml` belong to whoever writes them.

`-Pout` has no default, so the task cannot write into a checkout by accident. It refuses to run at all if a
shipped model has no polished layout or no entry in `catalog.toml`, rather than publishing an animation
with nothing said about it.

Then review the diff in that repository, commit and push; Pages serves from the root of `main`. Two things
worth knowing when you check the result:

- Pages sets `cache-control: max-age=600`, so a page you load straight after pushing may be the old one.
  Force a fresh load — and the stylesheet has its own cache, which a page reload does not clear.
- Traces are served gzipped and decompressed in the browser, which is what keeps all fifteen animations to
  about 4 MB. If GitHub ever began sending `Content-Encoding: gzip` for `.gz` files, the player would
  receive already-decompressed text and fail; the fallback is uncompressed traces at 39 MB, still well
  inside Pages' limits.
