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
```

## Build

```
mvn verify          # JDK 21, produces target/cosign-agent-installer.hpi
```
