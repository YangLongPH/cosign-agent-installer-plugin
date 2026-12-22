package io.github.yanglongph.cosign;

import hudson.Util;

/** Renders the {@code bin/cosign} wrapper that sits on PATH in front of the real binary. */
final class Wrapper {

    static final String MARKER = "Managed by Jenkins plugin cosign-agent-installer";

    private Wrapper() {}

    private static String sq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static String unix(CosignGlobalConfiguration cfg, String real) {
        StringBuilder b = new StringBuilder();
        b.append("#!/usr/bin/env bash\n");
        b.append("# ").append(MARKER).append(". Do not edit: overwritten when the agent connects.\n");
        String proxy = Util.fixEmptyAndTrim(cfg.getHttpsProxy());
        if (proxy != null) {
            b.append("[ -n \"${HTTPS_PROXY:-}\" ] || HTTPS_PROXY=")
                    .append(sq(proxy))
                    .append('\n');
            b.append("[ -n \"${HTTP_PROXY:-}\" ] || HTTP_PROXY=")
                    .append(sq(proxy))
                    .append('\n');
            b.append("export HTTPS_PROXY HTTP_PROXY\n");
        }
        String noProxy = Util.fixEmptyAndTrim(cfg.getNoProxy());
        if (noProxy != null) {
            b.append("[ -n \"${NO_PROXY:-}\" ] || NO_PROXY=")
                    .append(sq(noProxy))
                    .append('\n');
            b.append("export NO_PROXY\n");
        }
        b.append("REAL=").append(sq(real)).append('\n');
        b.append("MODE=\"${COSIGN_TLOG_MODE:-").append(cfg.getTlogMode().name()).append("}\"\n");
        b.append("""
                online() {
                  case "$MODE" in ONLINE) return 0 ;; OFFLINE) return 1 ;; esac
                  local st="${TMPDIR:-/tmp}/.cosign-sigstore-online.$(id -u)"
                  if [ -n "$(find "$st" -mmin -10 2>/dev/null)" ]; then [ "$(cat "$st")" = 1 ]; return; fi
                  local ok=1 u
                  for u in https://tuf-repo-cdn.sigstore.dev/root.json https://rekor.sigstore.dev/api/v1/log \\
                           https://timestamp.sigstore.dev/api/v1/timestamp/certchain; do
                    curl -fsS -o /dev/null --connect-timeout 3 -m 5 "$u" 2>/dev/null || { ok=0; break; }
                  done
                  echo "$ok" > "$st" 2>/dev/null
                  [ "$ok" = 1 ]
                }
                extra=()
                case "${1:-}" in
                  sign|attest|sign-blob|attest-blob)
                    if ! online; then
                      echo "[cosign-wrapper] Sigstore unreachable (mode $MODE): signing without Rekor/TSA" >&2
                      extra=(--use-signing-config=false --tlog-upload=false)
                    fi ;;
                  verify|verify-attestation|verify-blob|verify-blob-attestation)
                    if ! online; then
                      echo "[cosign-wrapper] Sigstore unreachable (mode $MODE): verify ignores tlog" >&2
                      extra=(--insecure-ignore-tlog)
                    fi ;;
                esac
                if [ ${#extra[@]} -gt 0 ]; then exec "$REAL" "$1" "${extra[@]}" "${@:2}"; fi
                exec "$REAL" "$@"
                """);
        return b.toString();
    }

    /** Windows has no AUTO probe: AUTO behaves like ONLINE, OFFLINE appends the offline flags. */
    static String windows(CosignGlobalConfiguration cfg, String real) {
        StringBuilder b = new StringBuilder();
        b.append("@echo off\r\n");
        b.append("rem ").append(MARKER).append(". Do not edit.\r\n");
        b.append("setlocal\r\n");
        String proxy = Util.fixEmptyAndTrim(cfg.getHttpsProxy());
        if (proxy != null) {
            b.append("if not defined HTTPS_PROXY set \"HTTPS_PROXY=")
                    .append(proxy)
                    .append("\"\r\n");
            b.append("if not defined HTTP_PROXY set \"HTTP_PROXY=")
                    .append(proxy)
                    .append("\"\r\n");
        }
        String noProxy = Util.fixEmptyAndTrim(cfg.getNoProxy());
        if (noProxy != null) {
            b.append("if not defined NO_PROXY set \"NO_PROXY=").append(noProxy).append("\"\r\n");
        }
        if (cfg.getTlogMode() == CosignGlobalConfiguration.TlogMode.OFFLINE) {
            b.append("set \"X=\"\r\n");
            b.append(
                    "for %%c in (sign attest sign-blob attest-blob) do if /I \"%~1\"==\"%%c\" set \"X=--use-signing-config=false --tlog-upload=false\"\r\n");
            b.append(
                    "for %%c in (verify verify-attestation verify-blob verify-blob-attestation) do if /I \"%~1\"==\"%%c\" set \"X=--insecure-ignore-tlog\"\r\n");
            b.append("\"").append(real).append("\" %* %X%\r\n");
        } else {
            b.append("\"").append(real).append("\" %*\r\n");
        }
        b.append("exit /b %ERRORLEVEL%\r\n");
        return b.toString();
    }
}
