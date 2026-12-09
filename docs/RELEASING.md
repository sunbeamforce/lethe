# Releasing Lethe

Nothing here is done until the owner has approved P5 (private repository, public repository, Maven Central). This file is the checklist the release is run from.

## One-time owner set-up (secrets never go into the repository, a file or a chat)
1. Mailbox `opensource@sunbeamforce.com` (named in `SECURITY.md`, `CODE_OF_CONDUCT.md` and the POMs).
2. Central Portal account (https://central.sonatype.com) with two-factor authentication; verify the namespace `com.sunbeamforce` with the DNS TXT record the Portal shows for `sunbeamforce.com`.
3. A signing key: `gpg --full-generate-key` (ed25519 or RSA 4096, expiry two years), publish the public key to a keyserver the Portal checks (keys.openpgp.org), keep the revocation certificate offline. Export the armored private key (`gpg --export-secret-keys --armor <key id>`, the TSK format the BouncyCastle signer reads) for the CI secret `MAVEN_GPG_KEY` and the passphrase for `MAVEN_GPG_PASSPHRASE`; a Portal user token goes into the `central` server entry of the release job's `settings.xml`.
4. GitHub organisation and repository (`github.com/sunbeamforce/lethe` is the URL written into the POMs; change `pom.xml` and `lethe-bom` if it differs), branch protection, the repository secrets above, repository variables `PG16_LATEST` and `PG17_LATEST`.
5. Lawyer review of `CLA.md`, `TRADEMARK.md`, `NOTICE`/`THIRD-PARTY-NOTICES.md` and the export wording in `SECURITY.md`; name and trademark search for "Lethe".

## Per release
1. `docs/STATUS.md` and `CHANGELOG.md` current; `python3 tools/spdx.py --check`, `python3 tools/licence-report.py`, `python3 tools/compat-matrix.py --check`, `tools/wasm/build-wasm.sh --check` green; the differential regression green for PostgreSQL 16 and 17 (commands in `CONTRIBUTING.md`).
2. Choose the version `X.Y.Z`; tag `vX.Y.Z` on the commit; the `release` workflow builds the native libraries on four platforms, builds and signs everything, validates the bundle and attaches `staged-bundle` and the provenance attestations. Nothing is uploaded by that workflow.
3. Download `staged-bundle`; run `python3 tools/validate-bundle.py <dir> --signed` and `tools/consumer-smoke.sh <dir> X.Y.Z <jdk homes>` (Maven and Gradle consumers on JDK 17, 21 and 25).
4. Upload with `mvn -B -Prelease,central -Drevision=X.Y.Z -Dgpg.skip=false deploy` from the tagged checkout on a trusted machine or the release job (publishing type `USER_MANAGED`): the Portal validates the bundle and shows a deployment; **nothing is public until a person presses Publish** in the Portal after inspecting the deployment.
5. After the Portal shows the release as published: create the GitHub release from the tag with the CHANGELOG entry; bump `<revision>` to the next `-SNAPSHOT`.

## What can be undone
* Before pressing Publish in the Portal: drop the deployment, fix, upload again.
* After Publish: nothing. A Central version is immutable and cannot be withdrawn. Ship a corrected version and mark the broken one in the CHANGELOG and the GitHub release (and, for a serious defect, in `SECURITY.md`).
* The tag can be deleted and recreated only before the Portal deployment; afterwards the tag must stay.

## Key loss or compromise
Revoke the key (the revocation certificate), tell Central support, publish a notice, rotate the CI secret, and sign the next release with a new key.
