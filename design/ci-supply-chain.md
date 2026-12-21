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
Added for the root build and `buildSrc` (SHA-256 checksums, signatures off). `samples/` has its own
file (`samples/gradle/verification-metadata.xml`): it trusts the `io.github.appiaworks` group
(`trusted-artifacts`) because those artifacts resolve from `~/.m2` and change on every build, and
pins everything third-party. It must be generated from an empty Gradle user home, or the `.pom`
files a warm cache skips are missing and CI's cold cache fails. The Maven sample is still not
covered. Platform binaries (protoc, protoc-gen-grpc-java, Node) are added by hand for the platforms the
generating machine did not download; CONTRIBUTING.md has the regenerate steps. Open: Renovate must
regenerate the file on its PRs (check the first one after merge), or automerge breaks on every bump.

### Trivy as a gate on the tag job
The `image` job's final scan step now fails on fixable HIGH or CRITICAL findings (`ignore-unfixed`),
after the SARIF report is uploaded; accepted findings go in `.trivyignore` with a reason and expiry.
The image is already pushed when the scan runs, so the gate turns the tag run red rather than
stopping a bad image, and a Trivy DB download failure turns it red too (re-run the job). A gate
before the push, or a scheduled scan of the published image, still does not exist.
