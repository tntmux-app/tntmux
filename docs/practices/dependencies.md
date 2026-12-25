# Dependencies

## Supply chain defense

This project pins and verifies everything it depends on:

- **Exact pins with integrity checks:** a committed `Cargo.lock`, with every
  build and test run `--locked`; Gradle's dependency locks and verification
  metadata; GitHub Actions pinned by full commit SHA; Docker images pinned by
  digest; submodules at pinned commits over HTTPS, where a bump is an upgrade;
  pinned toolchains; and, for anything a script downloads, a pinned URL with a
  SHA-256 checked before use.
- **A three-day cooling-off period:** this project adopts a version, new or
  upgraded, only once it has been public upstream for 3 days. A fix for a
  security advisory (RustSec, GHSA, or CVE) may land at once, and its commit
  cites the advisory.
- **Vetting:** this project checks a new dependency's publisher, exact package
  name (typosquatting), maintenance, and license before adding it.
- **Final download URLs:** pin the URL a download ends at, not one that
  redirects to it.
- **Checked in CI:** `scripts/check-repo-policy.py` refuses unpinned
  dependencies and toolchains, registries over plain HTTP, and downloads piped
  into a shell. ast-grep refuses a download in a script outside the pinned
  fetchers, and zizmor refuses an action not pinned by commit. `cargo-deny` and
  the dependency audit check shipped code's licenses. Their messages say what to
  fix.

## Add a dependency

- Write a few lines of your own when that's enough.
- Prefer ARCHITECTURE.md's
  [reuse inventory](../../ARCHITECTURE.md#reuse-inventory).
- Read the upgrade diff when you can, lockfile-only bumps included, and record
  what the review found in the commit or pull request.
- Refresh [dependency-audit.csv](../dependency-audit.csv) and
  [THIRD_PARTY_NOTICES](../../THIRD_PARTY_NOTICES) for shipped dependencies, and
  update [toolchain pins](../toolchain-pins.md) or the
  [vetting record](../dependency-vetting.md) when pin mechanics, license
  exceptions, or standing vetting notes change.
- For a new kind of dependency, such as a new language or package manager,
  extend the policy check in the same PR.

## Dependency update PRs

The **Dependency updates** workflow runs weekly on Monday at 07:17 UTC, and you
can also dispatch it manually from the default branch, to have Renovate propose
Cargo, GitHub Actions, and Gradle catalog updates. Renovate holds releases until
they are three days old. Its PRs go through the same CI and code-owner review as
other dependency changes.

- Check new Cargo lock entries against the dependency audit. The updater
  refreshes the audit and notices and checks the publication dates of new audit
  entries, including transitive crates.
- Check that Action references use the full commit SHA for the release and that
  any workflow copies use the same pin.
- Check every affected Gradle build's locks and SHA-256 verification metadata,
  including the standalone fixtures. Check upstream publication dates for new
  lock entries outside the shipped dependency audit.

To provision the workflow in a repository, install a private GitHub App on that
repository only. Give it read and write access to Contents, Pull requests,
Commit statuses, and Workflows, and read access to Issues. Turn off webhooks.
Store the App's Client ID and private key in the repository's Actions secrets
`RENOVATE_APP_CLIENT_ID` and `RENOVATE_APP_PRIVATE_KEY`. Add the App's bot login
to the DCO check when you set up the installation.
[Install a GitHub App](https://docs.github.com/en/apps/using-github-apps/installing-your-own-github-app)

## Licenses

- **The app:** this project accepts only MIT, Apache-2.0, BSD, or ISC-compatible
  licenses for anything linked into or shipped with the app.
- **MPL-2.0:** this project accepts MPL-2.0 only for FFI and bindings tooling,
  currently UniFFI. MPL-2.0's copyleft applies per file, so it binds only
  modified MPL files, never this project's MIT code.
- **Test and build tools:** this project accepts other vetted open source
  licenses, such as JUnit's and JaCoCo's EPL-2.0, for isolated test and
  build-analysis dependencies. This project packages test runtimes only in
  non-shipping test and coverage targets. Pins, verification, license review,
  and the cooling-off period still apply.
- **GPL and AGPL:** this project never accepts them in anything linked into or
  shipped with the app, so the installed APK stays usable under MIT. It accepts
  them for test and build tools and test-only dependencies when the repository
  can comply easily, and each one's pin entry says how. A tool that CI downloads
  unmodified from upstream and runs, such as ShellCheck, needs nothing, because
  this project never conveys it. This project never vendors or modifies one, or
  bundles one into anything it publishes: an artifact, a release, or an image.
