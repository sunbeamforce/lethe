# Releasing Lethe

This file is the checklist a release is run from. Every outward step (tag, environment approval, Publish in the Portal) needs the owner's explicit approval. `0.1.0` was released with it on 2026-12-13.

## One-time owner set-up (secrets never go into the repository, a file or a chat)
1. Mailbox `opensource@sunbeamforce.com` (named in `SECURITY.md`, `CODE_OF_CONDUCT.md` and the POMs).
2. Central Portal account (https://central.sonatype.com) with two-factor authentication; verify the namespace `com.sunbeamforce` with the DNS TXT record the Portal shows for `sunbeamforce.com`.
3. A signing key: `gpg --full-generate-key` (ed25519 or RSA 4096, expiry two years), publish the public key to a keyserver the Portal checks (keys.openpgp.org), keep the revocation certificate offline. Export the armored private key (`gpg --export-secret-keys --armor <key id>`, the TSK format the BouncyCastle signer reads) for the CI secret `MAVEN_GPG_KEY` and the passphrase for `MAVEN_GPG_PASSPHRASE`; a Portal user token goes into the `central` server entry of the release job's `settings.xml`.
4. GitHub organisation and repository (`github.com/sunbeamforce/lethe` is the URL written into the POMs; change `pom.xml` and `lethe-bom` if it differs), branch protection, the protected environment `central-release` (required reviewer: the owner; deployment allowed only from tags `v*`) holding the four secrets `MAVEN_GPG_KEY`, `MAVEN_GPG_PASSPHRASE`, `CENTRAL_USERNAME`, `CENTRAL_PASSWORD` (set by the owner in the web form; the repository itself holds no secrets), repository variables `PG16_LATEST` and `PG17_LATEST`.
5. Lawyer review of `CLA.md`, `TRADEMARK.md`, `NOTICE`/`THIRD-PARTY-NOTICES.md` and the export wording in `SECURITY.md`; name and trademark search for "Lethe".

## Per release
1. Run the feature probes and regenerate the gaps page (`mvn ... -Dtest=FeatureProbesAgainstLetheTest`, then `python3 tools/known-gaps.py`, and the catalog and function reports the same way (`CatalogCoverageReportTest` with `tools/catalog-coverage.py`, `FunctionSurfaceReportTest` with `tools/function-coverage.py`); update `probe-baseline.txt` with `-Dlethe.probes.update=true` when a gap closed) and set the `-Drevision` and version literals of `ci.yml` and the consumer checks to the release version; `docs/STATUS.md` and `CHANGELOG.md` current; every version number in `README.md` and `docs/` (snippets, coordinates) set to `X.Y.Z` and `python3 tools/docs-check.py --version X.Y.Z` clean (it also checks that the documentation snippets still match the tested code and that no link is dead); `python3 tools/spdx.py --check`, `python3 tools/licence-report.py`, `python3 tools/compat-matrix.py --check`, `tools/wasm/build-wasm.sh --check` green; the differential regression green for PostgreSQL 16 and 17 (commands in `CONTRIBUTING.md`).
2. Choose the version `X.Y.Z`; tag `vX.Y.Z` on the commit. The `release` workflow builds the native libraries on four platforms, builds and tests everything and stages an **unsigned** bundle (artifact `staged-bundle`, with provenance attestations); it uses no secrets and uploads nothing. A tag with a suffix (`vX.Y.Z-rc1`) stops here: release candidates are never uploaded to Central.
3. Download `staged-bundle`; run `python3 tools/validate-bundle.py <dir>` and `tools/consumer-smoke.sh <dir> X.Y.Z <jdk homes>` (Maven and Gradle consumers on JDK 17, 21 and 25, also with `CLASH=1`).
4. For a final tag the `publish` job waits for the owner to approve the environment `central-release`. After approval it (a) rehearses the **signed** bundle against a mock Portal on localhost and validates every signature, (b) uploads to the Central Portal with publishing type `USER_MANAGED` (the Portal validates the bundle and shows a deployment; **nothing is public**), (c) compares the uploaded jars with the staged ones byte for byte and writes the verdict into the job summary. If any jar differs, do not publish: drop the deployment and investigate.
5. After the Portal shows the release as published: create the GitHub release from the tag with the CHANGELOG entry (publishing it starts the `site` workflow, which rebuilds the website with the new version; check that run is green and the new version shows on the site. A release event runs the workflow files of the **tagged commit**, so this works for tags that contain `.github/workflows/site.yml`, that is from `0.1.1` on; `0.1.0` predates it and its site was deployed by running the workflow by hand: `gh workflow run site.yml --ref main`); bump `<revision>` to the next `-SNAPSHOT`.

## Pitfalls
* **`[skip ci]` in the tagged commit.** GitHub does not run push-triggered workflows, tag pushes included, when the commit the tag points to has `[skip ci]` (or `[ci skip]`, `[no ci]`, `[skip actions]`) in its message. A release tag must point to a commit whose message has no such marker, otherwise the `release` workflow silently does not start (this happened with `v0.1.0-rc1`).
* **Tag filter.** The workflow starts on tags matching `v[0-9]*.[0-9]*.[0-9]*`, which covers `v0.1.0` and `v0.1.0-rc1`; only tags without a suffix reach the `publish` job.

## What can be undone
* Before pressing Publish in the Portal: drop the deployment, fix, upload again.
* After Publish: nothing. A Central version is immutable and cannot be withdrawn. Ship a corrected version and mark the broken one in the CHANGELOG and the GitHub release (and, for a serious defect, in `SECURITY.md`).
* The tag can be deleted and recreated only before the Portal deployment; afterwards the tag must stay.

## Key loss or compromise
Revoke the key (the revocation certificate), tell Central support, publish a notice, rotate the CI secret, and sign the next release with a new key.
