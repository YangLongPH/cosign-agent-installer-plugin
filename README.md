# Cosign Agent Installer (Jenkins plugin)

Every agent that connects to the controller gets a pinned, sha256-verified
[cosign](https://github.com/sigstore/cosign) — no manual setup per agent, and
**agents never reach the Internet**.

```
controller                                       agent (any root dir, Linux / macOS / Windows)
$JENKINS_HOME/cosign-agent-installer/<ver>/  ──channel──▶  <root>/tools/cosign/<ver>/cosign   (real binary)
  cosign-linux-amd64 (fetched once, sha256)                <root>/tools/cosign/bin/cosign    (wrapper, on PATH)
```

## How it works

- **On connect** (`ComputerListener.preOnline`, before the agent takes builds) and when the
  configuration is saved, the plugin checks `<root>/tools/cosign/<ver>/cosign` against the configured sha256.
  Up to date → nothing is copied (reconnects cost two checksum reads).
- **Binary source**: the controller downloads the asset once from *Download URL* (through
  *Manage Jenkins → System → HTTP Proxy*), verifies sha256 and caches it in `$JENKINS_HOME/cosign-agent-installer/<ver>/`.
  Agents receive it over the existing agent channel. For an air-gapped controller, point the URL at an internal
  mirror (Nexus raw, Harbor, `file://`) or drop the file into the cache directory.
- **PATH**: pipeline steps inside `node {}` and freestyle builds get `<root>/tools/cosign/bin` prepended,
  so a Jenkinsfile just calls `cosign`.
- **Wrapper** (`bin/cosign`): optional `HTTPS_PROXY`/`NO_PROXY` defaults and a Sigstore mode:
  - `AUTO` – probe TUF/Rekor/TSA (result cached 10 min); if unreachable, `sign` adds
    `--use-signing-config=false --tlog-upload=false` and `verify` adds `--insecure-ignore-tlog`.
  - `OFFLINE` – always the offline flags, never contacts Sigstore (key-based signing only).
  - `ONLINE` – plain cosign.
  - Override per build with `COSIGN_TLOG_MODE=OFFLINE|ONLINE|AUTO`.

## Safety when upgrading / migrating from a manual install

- Versions live in separate directories; installing `v3.2.0` never touches `v3.1.7/`. Rollback = set the old version back.
- A file that would be replaced (binary in the same version dir, or the wrapper) is first renamed to `*.bak-<timestamp>`.
- A new binary or wrapper must pass `cosign version` on the agent **before** it replaces anything; otherwise
  the old one stays and the error is written to the agent log. A failure never keeps the agent offline.
- A manual install at the same layout (`<root>/tools/cosign/<ver>/cosign` with the same sha256) is adopted as-is;
  only the wrapper is rewritten (old one kept as `cosign.bak-*`).

## Signing key in Vault / OpenBao transit (optional, off by default)

Instead of a private-key file credential, keep the key in a transit engine: it is created there, cannot be exported,
and cosign only sends digests to `transit/sign/<key>`. Every signature is in the Vault audit log.

```groovy
withCosignTransit {                       // or withCosignTransit(key: 'release', credentialsId: 'other-secret-id')
  sh 'cosign sign --key "$COSIGN_KEY" --yes "$IMAGE@$DIGEST"'
}
sh 'cosign verify --key cosign.pub "$IMAGE@$DIGEST"'   // verify needs only the public key
```

- The **controller** logs in with AppRole (`role_id` in the config, `secret_id` as a *Secret text* credential), so the
  secret_id never reaches the agent. The block gets `VAULT_ADDR`, `VAULT_TOKEN` (masked in the log),
  `TRANSIT_SECRET_ENGINE_PATH` and `COSIGN_KEY=hashivault://<key>`; the token is revoked when the block ends, also on failure.
- Disabled until *Signing key in Vault/OpenBao transit* is ticked; the step then fails with a clear message.

Vault / OpenBao side:

```sh
bao secrets enable transit
bao auth enable approle
bao policy write jenkins-cosign - <<'P'
path "transit/sign/cosign"   { capabilities = ["update"] }
path "transit/sign/cosign/*" { capabilities = ["update"] }
path "transit/keys/cosign"   { capabilities = ["read"] }
P
bao write auth/approle/role/jenkins-cosign token_policies=jenkins-cosign token_ttl=10m token_max_ttl=30m
VAULT_ADDR=... VAULT_TOKEN=<admin> cosign generate-key-pair --kms hashivault://cosign   # writes cosign.pub
bao read -field=role_id auth/approle/role/jenkins-cosign/role-id
bao write -f -field=secret_id auth/approle/role/jenkins-cosign/secret-id               # → Jenkins secret text
```

Tested end to end against OpenBao 2.7 + cosign v3.1.7 (`CosignTransitStepTest#realOpenBaoSignAndVerify`,
runs when `COSIGN_E2E_BIN`, `BAO_E2E_ADDR`, `BAO_E2E_ROLE_ID`, `BAO_E2E_SECRET_ID`, `BAO_E2E_KEY` are set).

## Install

Download `cosign-agent-installer.hpi` from [Releases](../../releases) → *Manage Jenkins → Plugins → Advanced → Deploy plugin*,
restart, then *Manage Jenkins → System → Cosign Agent Installer*: version, checksums (paste lines from
`cosign_checksums.txt`), download URL. Configuration as Code:

```yaml
unclassified:
  cosignAgentInstaller:
    version: v3.1.7
    downloadUrl: "https://nexus.example.com/repository/raw-tools/cosign/{version}/{asset}"
    checksums: |
      51c91de4d1a42872db0067b48518175e8cb08f6c1d53c21bdc8cb1c552f53afe  cosign-linux-amd64
    tlogMode: OFFLINE
    transitEnabled: false        # true + vaultAddr/roleId/secretIdCredentialsId/transitKey to use withCosignTransit
```

## Build

```
mvn verify          # JDK 21, produces target/cosign-agent-installer.hpi
```
