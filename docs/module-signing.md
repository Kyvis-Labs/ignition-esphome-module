# Ignition module signing

Ignition 8.3 installs only signed modules unless the gateway runs in developer mode. This module is signed with a **self-signed** certificate, `CN=lokomoti`, using Inductive Automation's [module-signer](https://github.com/inductiveautomation/module-signer). A self-signed certificate proves that a module comes from whoever holds the key. It does not prove the publisher's identity to a third party, so gateway administrators must decide whether to trust it, ideally after checking the fingerprint published in [`signing/lokomoti-signing.sha256`](../signing/) and in each release's notes.

References: [Ignition 8.3 module signing](https://www.sdk-docs.inductiveautomation.com/docs/8.3/getting-started/create-a-module/module-signing), [IA module-signer](https://github.com/inductiveautomation/module-signer).

## How it fits together

All tooling runs in one Docker image built from [`tools/Dockerfile`](../tools/Dockerfile): JDK 17, Maven, OpenSSL, zip, actionlint, shellcheck, and the module signer built from a reviewed, pinned commit. The devcontainer, the wrapper scripts and the release workflow all use this image, so nothing needs to be installed on the host apart from Docker.

| Piece | Where |
|---|---|
| Tooling image | `tools/Dockerfile` |
| Signing, verification and tamper-test scripts | `tools/bin/*.sh`, `tools/src/VerifyModuleSignature.java` |
| Host wrapper | `scripts/tools.ps1` (Windows), `scripts/tools.sh` (Linux/macOS) |
| Public certificate, chain and fingerprint | `signing/` (committed) |
| **Private keystore** | `%USERPROFILE%\.ignition-signing\lokomoti-signing.p12` (never in the repo, never in OneDrive) |
| Release automation | `.github/workflows/release-modl.yml` |

The private key folder is mounted into a container only by `create-identity` (read-write) and `sign` (read-only). Both run with `--network none` and the container is deleted afterwards. The devcontainer never mounts it.

## Wrapper commands

Run these from the repository root in PowerShell. On Linux or macOS, `scripts/tools.sh` takes the same commands.

| Command | What it does |
|---|---|
| `.\scripts\tools.ps1 image` | Build the tooling image `lokomoti/esphome-tools:local` |
| `.\scripts\tools.ps1 test` | `mvn test` in the container |
| `.\scripts\tools.ps1 build` | `mvn package`: tests plus `ESP-Home-device-driver-unsigned.modl` |
| `.\scripts\tools.ps1 shell` | Shell in the container with the repo at `/work` |
| `.\scripts\tools.ps1 lint` | actionlint on the workflows, shellcheck on the scripts |
| `.\scripts\tools.ps1 create-identity` | Create the signing key (once) |
| `.\scripts\tools.ps1 sign` | Sign the unsigned module, then verify it |
| `.\scripts\tools.ps1 verify [file] [sha256]` | Verify a signed module against the committed fingerprint |
| `.\scripts\tools.ps1 tamper-test [file] [sha256]` | Confirm that modified copies of a signed module are rejected |
| `.\scripts\tools.ps1 add-ca "<subject>"` | Trust a TLS-inspecting proxy CA in the image (see below) |

The key folder can be changed with `$env:IGNITION_SIGNING_DIR`. The wrapper refuses a folder inside OneDrive or inside the repository.

### Behind a TLS-inspecting proxy

If Maven fails in the container with `PKIX path building failed`, the network is re-signing HTTPS traffic. Export the proxy's root CA from the Windows certificate store and rebuild the image:

```powershell
.\scripts\tools.ps1 add-ca "<proxy root CA name>"
.\scripts\tools.ps1 image
```

The certificate goes to `tools/certs/`, which is gitignored. CI does not need it.

## 1. Create the signing identity (once)

```powershell
.\scripts\tools.ps1 image
.\scripts\tools.ps1 create-identity
```

`keytool` prompts for a keystore password. Choose a strong one and store it in a password manager; it is needed for every signing run and for the CI secret. The command refuses to overwrite an existing identity. It creates, in `%USERPROFILE%\.ignition-signing`:

| File | Content |
|---|---|
| `lokomoti-signing.p12` | **Private.** PKCS12 keystore, alias `lokomoti`, RSA 3072, SHA256withRSA, 825 days |
| `lokomoti-signing.crt` | Public certificate (PEM) |
| `lokomoti-signing.p7b` | Public PKCS#7 chain (DER), embedded in signed modules |
| `lokomoti-signing.sha256` | Certificate SHA-256 fingerprint |

Then:

1. Copy the three **public** files into `signing/` and commit them. `.gitignore` blocks `*.p12` and other keystore formats as a safety net.
2. Make an **encrypted backup** of `lokomoti-signing.p12` (and the password, separately) outside OneDrive and any synced folder.
3. Record the expiry date printed by the command and plan renewal well before it.

## 2. Sign and verify locally

```powershell
.\scripts\tools.ps1 build
.\scripts\tools.ps1 sign
```

`sign` prompts for the keystore password, signs into a temporary file, verifies it, and only then writes `esphome-device-build/target/ESP-Home-device-driver-signed.modl`. If anything fails, no signed module is left behind. Verification checks that:

- the module carries `signatures.properties` and `certificates.p7b`;
- the embedded certificate matches the committed fingerprint and is within its validity dates;
- every file in the module has a valid SHA256withRSA signature, with no missing, extra or duplicate entries.

`.\scripts\tools.ps1 tamper-test` additionally checks that a copy with a modified entry, and a copy with an added unsigned entry, are both rejected.

The signer only accepts passwords as command-line arguments. They are visible only to processes inside the short-lived, network-less signing container.

### Gateway check

Before the first signed release, install the signed module on a disposable Ignition 8.3 gateway that is **not** in developer mode:

1. Install the module, review the certificate prompt, compare its fingerprint with `signing/lokomoti-signing.sha256`, and accept it.
2. Confirm the module loads and devices can be created.
3. Install a tampered copy (for example one modified as in `tamper-test.sh`) and confirm the gateway rejects it.
4. Add the prompts and any warnings to this document for users.

Never enable developer mode on production gateways.

## 3. Signed releases in GitHub Actions

Pushing a version tag (for example `2026.12.0`) runs `release-modl.yml`:

- **build**: builds the tooling image, lints, runs `mvn package` (with tests) in the image, and uploads the unsigned module as a workflow artifact. No secrets are available to this job.
- **release-unsigned**: runs while the repository variable `MODULE_SIGNING` is not `enabled`. It publishes the unsigned module, clearly labeled.
- **release-signed**: runs when `MODULE_SIGNING=enabled`, in the protected `module-signing` environment. It rebuilds the image (including the signer) before touching secrets, fails if a secret or the committed chain or fingerprint is missing, decodes the keystore into `$RUNNER_TEMP` with `umask 077`, signs and verifies in a network-less container, deletes the keystore in an `always()` step, runs the tamper test, and publishes **only** the signed module. The release notes include the certificate fingerprint and the module's SHA-256.

All third-party actions are pinned to commit SHAs.

### Enable signing in CI

Do this after the identity exists, the public files are committed, and the gateway check passed.

1. In **Settings → Environments**, create `module-signing`. Limit its deployment branches and tags to the release tag pattern, and add required reviewers if your plan supports them.
2. Add two environment secrets:
   - `IGNITION_SIGNING_KEYSTORE_B64`: the keystore, base64-encoded. Produce it without the password ever touching the command line, for example:
     ```powershell
     [Convert]::ToBase64String([IO.File]::ReadAllBytes("$env:USERPROFILE\.ignition-signing\lokomoti-signing.p12")) | Set-Clipboard
     ```
     Paste it into the secret, then clear the clipboard.
   - `IGNITION_SIGNING_PASSWORD`: the keystore password.
3. Protect release tags (**Settings → Rules**) so only you can create them.
4. Set the repository variable `MODULE_SIGNING` to `enabled`.
5. Push a test tag and check the release.

Anyone who can change and run the release workflow with access to the environment can exfiltrate the key. Keep the environment restricted to protected tags, and review workflow changes.

## Key expiry, loss and compromise

- **Expiry**: create a new identity before the old certificate expires (`create-identity` with a fresh key folder), commit the new public files, update the CI secrets, and announce the new fingerprint in the release notes. Test how gateways handle the switch before the old certificate expires. The signer does not add a trusted timestamp, so do not assume old signatures stay valid after expiry.
- **Loss**: restore the encrypted backup. Without a backup, treat it as a rotation.
- **Compromise**: stop signing, set `MODULE_SIGNING` to anything other than `enabled`, delete the CI secrets, create a new identity, publish the new fingerprint through a trusted channel, and tell users to distrust the old certificate.
