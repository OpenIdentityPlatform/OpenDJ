#!/usr/bin/env bash
#
#
# The contents of this file are subject to the terms of the Common Development and
# Distribution License (the License). You may not use this file except in compliance with the
# License.
#
# You can obtain a copy of the License at legal/CDDLv1.0.txt. See the License for the
# specific language governing permission and limitations under the License.
#
# When distributing Covered Software, include this CDDL Header Notice in each file and include
# the License file at legal/CDDLv1.0.txt. If applicable, add the following below the CDDL
# Header, with the fields enclosed by brackets [] replaced by your own identifying
# information: "Portions copyright [year] [name of copyright owner]".
#
# Copyright 2026 3A Systems, LLC.

# Check the real summary for absent, partial and complete disturbances, without Docker.
set -eE -o pipefail
# The fixture summaries must not be appended to the real GitHub Actions job summary.
unset GITHUB_STEP_SUMMARY
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
. "$HERE/collect.sh"
TOPOLOGY=rs534 ALL_NODES="d0 d1 r0 r1" DS_NODES="d0 d1" RS_ONLY="r0 r1"
DURATION=900 DISTURB_AT=300 LOAD_MOD_RATE=250 LOAD_ADD_RATE=50 SAMPLE_DATA=10000 PHASE_TIMES=
failed=0 checks=0
check() { # <case> <expected disturbance rows>
  summarize failed
  checks=$((checks + 1))
  got=$(sed -n '/^| disturbance |/p' "$OUT/summary.md")
  [ "$got" = "$2" ] || { echo "::error::$1: got '$got', expected '$2'"; failed=$((failed + 1)); }
}
DISTURBANCE=none
check "no disturbance" ""
for DISTURBANCE in restart-rs kill-rs; do
  . "$HERE/disturb-$DISTURBANCE.sh"
  rm -f "$OUT/disturbances.txt"
  unset LOAD_START_MS
  check "$DISTURBANCE load not started" "| disturbance | $DISTURBANCE at 300 s into the load, not started: the run ended before the load |"
  LOAD_START_MS=100000
  check "$DISTURBANCE not completed" "| disturbance | $DISTURBANCE scheduled at 300 s into the load, not completed: 0 of 1 steps completed |"
  how=restart
  [ "$DISTURBANCE" != kill-rs ] || how=kill
  echo "400000 445000 r0 $how" >"$OUT/disturbances.txt"
  check "$DISTURBANCE completed" "| disturbance | $how of r0 300 s into the load, serving again 45 s later |"
done
for DISTURBANCE in restart-ds kill-ds; do
  . "$HERE/disturb-$DISTURBANCE.sh"
  rm "$OUT/disturbances.txt"
  check "$DISTURBANCE not completed" "| disturbance | $DISTURBANCE scheduled at 300 s into the load, not completed: 0 of 1 steps completed |"
  how=restart
  [ "$DISTURBANCE" != kill-ds ] || how=kill
  echo "400000 435000 d1 $how" >"$OUT/disturbances.txt"
  check "$DISTURBANCE completed" "| disturbance | $how of d1 300 s into the load, serving again 35 s later |"
done
# The post-load failover must remain visible even if only one RS was checked.
DISTURBANCE=empty-rs DISTURB_STEPS=1 CONVERGED_IN=10
printf 'r0 r1 450\n' >"$OUT/failover.txt"
summarize failed
checks=$((checks + 1))
if ! grep -Fx '| failover | stopped r0; all directory servers connected to r1 after 450 s |' "$OUT/summary.md" >/dev/null \
   || ! grep -Fx '| failover | incomplete: 1 of 2 replication servers checked |' "$OUT/summary.md" >/dev/null; then
  echo '::error::partial failover is absent from the summary'
  failed=$((failed + 1))
fi
# The measured backlog belongs in the CI summary, not only the uploaded artifact.
DISTURBANCE=scale-rs-empty DISTURB_STEPS=1
printf '400000 900000 r1 scale-empty\n' >"$OUT/disturbances.txt"
check 'scale completed' '| disturbance | scale-empty of r1 300 s into the load, completed 500 s later |'
mkdir -p "$OUT/scale-checkpoint"
echo '50001 changes while the server was absent' >"$OUT/scale-checkpoint/backlog.txt"
summarize passed
checks=$((checks + 1))
if ! grep -Fx '| scale backlog | 50001 changes while the server was absent |' "$OUT/summary.md" >/dev/null; then
  echo '::error::scale backlog is absent from the summary'; failed=$((failed + 1))
fi

# Split request/response logging only puts the synchronization flag on the request.
# Replay, client and unrelated LDAP operations can all return result 51.
TOPOLOGY=combined DISTURBANCE=scale-kept IMAGE=test
mkdir -p "$OUT/access-logs" "$OUT/csn-stall"
docker() {
  local command=${!#}
  command=${command//\/opt\/opendj\/data\/logs/$OUT/access-logs}
  sh -c "$command" || return 1
  return "${DOCKER_READ_STATUS:-0}"
}
cat >"$OUT/scale-checkpoint/first.ldif" <<'LDIF'
dn: uid=scale-backlog-cv-c3,ou=People,dc=example,dc=com
description: scale-1
ds-sync-hist: description:000001a23b05eae414840000bc4a:repl:scale-1
LDIF
cat >"$OUT/scale-checkpoint/writer.ldif" <<'LDIF'
dn: uid=scale-backlog-cv-c3,ou=People,dc=example,dc=com
description: scale-50001
ds-sync-hist: description:000001a23b0a247214840001c3c0:repl:scale-50001
LDIF
cat >"$OUT/access-logs/access.20261203083219Z" <<'LOG'
[03/Dec/2026:08:29:30 +0000] CONNECT conn=4 from=127.0.0.1:1000 to=127.0.0.1:4444 protocol=LDAPS
[03/Dec/2026:08:32:10 +0000] MODIFY REQ conn=-1 op=109870 msgID=109871 dn="uid=user.7184,ou=People,dc=example,dc=com" type=synchronization
LOG
cat >"$OUT/access-logs/access" <<'LOG'
[03/Dec/2026:08:32:19 +0000] MODIFY RES conn=-1 op=109870 msgID=109871 transactionId=example result=51 message="cannot obtain a write lock" etime=9000
[03/Dec/2026:08:32:20 +0000] MODIFY REQ conn=4 op=1 msgID=2 dn="uid=user.2,ou=People,dc=example,dc=com"
[03/Dec/2026:08:32:29 +0000] MODIFY RES conn=4 op=1 msgID=2 result=51 etime=9000
[03/Dec/2026:08:32:30 +0000] ADD RES conn=-1 op=109890 msgID=109891 result=51 etime=9000
[03/Dec/2026:08:34:08 +0000] MODIFY REQ conn=-1 op=125045 msgID=125046 dn="uid=user.6100,ou=People,dc=example,dc=com" type=synchronization
[03/Dec/2026:08:34:17 +0000] MODIFY RES conn=-1 op=125045 msgID=125046 result=51 etime=9000
LOG
printf 'max-observed-stall-s=9.125\nactive-s=30.002\nsamples=17\nerrors=0\ncaptures=2\ncapture-errors=0\n' >"$OUT/csn-stall/summary.txt"
comparison() { # <mode> <result> <expected Markdown row>
  MODRATE_UID_MODE=$1 summarize "$2"
  checks=$((checks + 1))
  if ! grep -Fx "$3" "$OUT/summary.md" >/dev/null; then
    echo "::error::missing comparison row '$3' in summary"; failed=$((failed + 1))
  fi
}
window='2026-12-03T08:29:33Z .. 2026-12-03T08:34:10Z'
comparison shared passed "| shared | passed | $window | 1 | 9.125 | 30.002 | 17 / 0 | 2 / 0 |"
DOCKER_READ_STATUS=1 comparison shared failed '| shared | failed | unavailable | unavailable | 9.125 | 30.002 | 17 / 0 | 2 / 0 |'
cp "$OUT/access-logs/access" "$OUT/original-access"
sed 's/transactionId=example result=51/transactionId=example result=0/' "$OUT/original-access" >"$OUT/access-logs/access"
comparison partitioned passed "| partitioned | passed | $window | 0 | 9.125 | 30.002 | 17 / 0 | 2 / 0 |"
mv "$OUT/original-access" "$OUT/access-logs/access"
rm "$OUT/access-logs/access.20261203083219Z"
printf 'max-observed-stall-s=9.125\nactive-s=30.002\nsamples=17\nerrors=2\ncaptures=2\ncapture-errors=1\n' >"$OUT/csn-stall/summary.txt"
comparison partitioned failed "| partitioned | failed | $window | incomplete (0 confirmed) | 9.125 | 30.002 | 17 / 2 (partial) | 1 / 1 |"
cat >"$OUT/access-logs/access" <<'LOG'
[03/Dec/2026:08:29:30 +0000] CONNECT conn=4 from=127.0.0.1:1000 to=127.0.0.1:4444 protocol=LDAPS
[03/Dec/2026:08:29:33 +0000] MODIFY REQ conn=-1 op=1000 msgID=1001 dn="uid=user.2,ou=People,dc=example,dc=com" type=synchronization
[03/Dec/2026:08:34:17 +0000] DISCONNECT conn=4 reason="Client Disconnect"
LOG
comparison shared passed "| shared | passed | $window | incomplete (0 confirmed) | 9.125 | 30.002 | 17 / 2 (partial) | 1 / 1 |"
rm "$OUT/scale-checkpoint/writer.ldif" "$OUT/csn-stall/summary.txt"
comparison shared failed '| shared | failed | unavailable | unavailable | unavailable | unavailable | unavailable | unavailable |'

echo "summary: $((checks - failed)) checks passed, $failed failed"
[ "$failed" -eq 0 ]
