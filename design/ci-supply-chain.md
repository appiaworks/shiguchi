# CI and Gradle supply chain: what is done, what is deliberately not

Context: the 2026-12-19 deployment review (findings on release secrets, Gradle trust, npm hooks, Trivy).

## Done

- `gradle-wrapper.properties` carries `distributionSha256Sum` (Renovate updates it with the wrapper).
- `mavenLocal()` is restricted to the `io.github.appiaworks` groups. The root build lists it after
  Maven Central (nothing in it needs a locally published library). The samples keep it first, on
  purpose, so the libraries under test shadow a release of the same version, but `~/.m2` can no
  longer shadow a third-party artifact.
- npm lifecycle scripts are off where credentials are present: `npm ci --ignore-scripts` and an
  exact npm version in `.github/scripts/publish-cursus-client.sh`, and
  `npmInstallCommand = ci` plus `--ignore-scripts` for the console build in `shiguchi-ui`
  (which also runs in the release job). Both frontends were built (and the client tested) from a
  clean `npm ci --ignore-scripts`: neither needs a hook. The PR jobs in `ci.yml` hold no secrets and
  keep plain `npm ci`.

## Not done

### Release secrets in a protected environment
`MAVEN_CENTRAL_*`, `SIGNING_KEY*` and `RELEASE_BOT_PRIVATE_KEY` are repository secrets that `ci.yml`
passes to `release-pipeline.yml` through `workflow_call`. Environment secrets are only visible to a
job that declares `environment:`, and the reusable workflow is called from the tag run, so the move is:

1. Create environment `release` with a deployment rule limited to tags `v*` (and `main`, for the
   rehearsal dispatch), optionally required reviewers.
2. Move the secrets there and add `environment: release` to the `publish-central` job (and the
   rehearsal's signing job) in `release-pipeline.yml`.
3. Drop the secrets from the `secrets:` block `ci.yml` passes.

Step 2 changes a file that every `ci.yml` run resolves from `main` (see CLAUDE.md), the secrets move
is a repository setting that a PR cannot make, and getting the order wrong stops the next tag run
with an empty signing key. So it needs the owner to do the settings change in the same sitting as the
workflow PR. Required reviewers would also stop the unattended tag run, so leave them off, or accept an approval click per release.

### Gradle dependency verification (`gradle/verification-metadata.xml`)
Not added. It is a per-build file, and this repository has four builds that would each need one:
the root, `buildSrc`, `samples/` (a standalone build) and the Maven sample. Plugin and toolchain
resolution (foojay, protobuf, node-gradle) must be covered too. The file has to be regenerated
(`--write-verification-metadata sha256`, with every task and configuration resolved, including the
samples against locally published artifacts) on every Renovate dependency bump, and Renovate
automerges, so without automation each bump would fail CI. The `io.github.appiaworks` artifacts
published from mavenLocal change on every build and would need trusting by group. Worth doing as its
own project: generate in CI, trust our group, and let Renovate regenerate the file (its `gradle`
manager runs `--write-verification-metadata` via a post-upgrade task).

### Trivy as a gate on the tag job
Left non-blocking. The image is already pushed when the scan runs, so failing the job does not stop
a bad image, it only turns the tag run red (and Trivy's own DB download fails now and then, v0.16.1).
The action is pinned to a commit SHA that was checked against the upstream tag `v0.36.0`. A real gate
belongs before the push (scan the built image, push only if clean) or in a scheduled scan of the
published image; neither exists today.
