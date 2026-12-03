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

# What a replication convergence run (#1090) leaves behind, sourced by run.sh: the summary of
# every run, and the state of every server of a failed one - what #534 could not get from its
# reporter.

# Trace files are unique to a server process. Copy the departing combined server before its
# empty-volume replacement, and every directory server after the final stop. A missing file or
# unsuccessful copy is an error; the validator also checks every expected process generation.
capture_csn_trace() { # <directory server>
  [ "${CSN_TRACE:-0}" = 1 ] || return 0
  mkdir -p "$OUT/csn-traces/$1" || return 1
  docker cp "$1:/opt/opendj/data/csn-trace/." "$OUT/csn-traces/$1/" || return 1
}

expect_csn_trace_restart() { # <directory server whose container is restarted>
  local token next file
  [ "${CSN_TRACE:-0}" = 1 ] || return 0
  token=$(cat "$OUT/csn-trace-tokens/$1") || return 1
  next=$(python3 -c 'import uuid; print(uuid.uuid4().hex)') || return 1
  file="$OUT/csn-trace-tokens/$1.restart"
  printf '%s\n' "$next" >"$file" || return 1
  # docker cp creates a root-owned file; the unprivileged server must read it.
  chmod 644 "$file" || return 1
  docker cp "$file" "$1:/opt/opendj/data/csn-trace-token-$token" || return 1
  printf '%s %s\n' "$1" "$next" >>"$OUT/csn-trace-expected.txt"
}

check_csn_traces() {
  local node failed=
  CSN_TRACES_COMPLETE=0
  [ "${CSN_TRACE:-0}" = 1 ] || return 0
  for node in $DS_NODES; do
    capture_csn_trace "$node" || failed=1
  done
  if [ -n "$failed" ]; then
    echo 'incomplete CSN allocation trace: could not copy every directory server trace' >"$OUT/csn-trace-validation.txt"
    echo '::error::CSN trace is incomplete; see csn-trace-validation.txt'
    return 1
  fi
  python3 -I "$HERE/csn-trace.py" "$OUT/csn-traces" "$OUT/csn-trace-expected.txt" \
    >"$OUT/csn-trace-validation.txt" 2>&1 || failed=1
  [ -z "$failed" ] || { echo '::error::CSN trace is incomplete; see csn-trace-validation.txt'; return 1; }
  CSN_TRACES_COMPLETE=1
}

# Preserve the live snapshot first (collect), then allow the running DS processes to close their
# traces before copying them again. Missing containers and killed processes remain incomplete.
# KEEP leaves the servers untouched and validation will report any still-open trace.
finalize_failure_csn_traces() {
  local node pid
  local -a pids=()
  [ "${CSN_TRACE:-0}" = 1 ] || return 0
  if [ "${KEEP:-0}" != 1 ]; then
    for node in $DS_NODES; do
      docker inspect "$node" >/dev/null 2>&1 || continue
      ( trap - ERR; docker stop -t 120 "$node" >/dev/null ) &
      pids+=("$!")
    done
    for pid in "${pids[@]}"; do wait "$pid" || true; done
  fi
  check_csn_traces || true
}

# Look up the first gaps reported for each replica on each RS. This is evidence only:
# local allocations include operations which may have failed and never committed.
diagnose_csn_gaps() {
  local pair
  local -a pairs=()
  [ "${CSN_TRACE:-0}" = 1 ] || return 0
  grep -Fx 'CSN allocation traces complete; local allocations may be uncommitted' \
    "$OUT/csn-trace-validation.txt" >/dev/null 2>&1 || return 0
  [ -d "$OUT/changelog" ] || return 0
  compgen -G "$OUT/changelog/*.txt" >/dev/null || return 0
  while IFS= read -r pair; do [ -z "$pair" ] || pairs+=("$pair"); done < <(
    awk '/^replica [0-9]+(:| \([^)]*\):)/ { id=$2; sub(/:$/, "", id) }
         /^  missing [0-9]+,/ { seq=$2; sub(/,$/, "", seq); if (id != "") print id ":" seq }' \
      "$OUT"/changelog/*.txt | sort -u
  )
  [ "${#pairs[@]}" -gt 0 ] || return 0
  python3 -I "$HERE/csn-trace.py" "$OUT/csn-traces" "$OUT/csn-trace-expected.txt" "${pairs[@]}" \
    >"$OUT/csn-trace-gaps.txt" 2>&1
}

# The server id each directory server has in the replication domain of BASE_DN, which the
# samples name the servers by: "Directory server DS(<id>) <host:port>" (ReplicationMonitor)
record_server_ids() {
  local n
  for n in $DS_NODES; do
    admin_search $n "$MONITOR_DOMAIN" one "(objectClass=*)" 1.1 \
      | sed -n 's/^dn: cn=Directory server DS(\([0-9]*\)).*/\1/p' | sed "s/\$/ $n/"
  done >"$OUT/server-ids.txt"
  # the changelog check looks for the changes of each of them
  [ "$(wc -l <"$OUT/server-ids.txt")" -eq "$(echo $DS_NODES | wc -w)" ] \
    || fail "the server id of a directory server is missing, see server-ids.txt"
}

# A combined server can return with a new replica ID after a bootstrap reset,
# including on a retained volume. Keep every ID for the changelog checks.
record_rejoined_id() { # <directory server>
  local node=$1 result ids id owner
  result=$(admin_search "$node" "$MONITOR_DOMAIN" one '(objectClass=*)' 1.1) || return 1
  ids=$(printf '%s\n' "$result" | sed -n 's/^dn: cn=Directory server DS(\([0-9]*\)).*/\1/p')
  [ "$(printf '%s\n' "$ids" | awk 'NF { n++ } END { print n+0 }')" -eq 1 ] || return 1
  id=$ids
  owner=$(awk -v id="$id" '$1 == id { print $2 }' "$OUT/server-ids.txt") || return 1
  [ -z "$owner" ] || [ "$owner" = "$node" ] || return 1
  REJOINED_WITH_NEW_ID=0
  if [ -z "$owner" ]; then
    printf '%s %s\n' "$id" "$node" >>"$OUT/server-ids.txt" || return 1
    REJOINED_WITH_NEW_ID=1
  fi
}

# CLI failures carry the detailed cause in tmp/opendj-*.log. Read Docker archive
# streams so diagnostics survive a stopped container too, copying only regular
# tool logs (never passwords, worker FIFOs or unrelated temporary data).
collect_tool_logs() { # <node> <output directory>
  mkdir -p "$2" || return 1
  docker cp "$1:/opt/opendj/data/tmp/." - 2>/dev/null | python3 -c '
import pathlib, re, shutil, sys, tarfile
out = pathlib.Path(sys.argv[1])
with tarfile.open(fileobj=sys.stdin.buffer, mode="r|*") as archive:
    for item in archive:
        name = pathlib.PurePosixPath(item.name).name
        if item.isfile() and re.fullmatch(r"opendj-(setup|replication|status)-[^/]+[.]log", name):
            with archive.extractfile(item) as source, (out / name).open("wb") as target:
                shutil.copyfileobj(source, target)
' "$2" 2>/dev/null
}

# Every server's container log, logs/, config/ and changelogDb, packed into state.tgz; docker cp
# reads a stopped or killed container as well. Nothing here may fail the run a second time
collect() {
  local n
  for n in $ALL_NODES; do
    docker inspect $n >/dev/null 2>&1 || continue
    case " $DS_NODES " in *" $n "*) capture_csn_trace "$n" || true ;; esac
    mkdir -p "$OUT/state/$n"
    docker logs $n >"$OUT/state/$n/container.log" 2>&1 || true
    collect_tool_logs "$n" "$OUT/state/$n/tool-logs" || true
    docker cp "$n:/opt/opendj/.bootstrap-failed" "$OUT/state/$n/bootstrap-failed" >/dev/null 2>&1 || true
    docker cp $n:/opt/opendj/data/logs "$OUT/state/$n/" >/dev/null 2>&1 || true
    docker cp $n:/opt/opendj/data/config "$OUT/state/$n/" >/dev/null 2>&1 || true
    docker cp $n:/opt/opendj/data/changelogDb "$OUT/state/$n/" >/dev/null 2>&1 || true
  done
  [ ! -d "$OUT/state" ] || { tar czf "$OUT/state.tgz" -C "$OUT" state 2>/dev/null && rm -rf "$OUT/state"; } || true
}

# Read the retained cv-c0 volume even after the offline checks stopped the server.
# Stream its access rotations once, oldest first; the successful arm keeps only the
# metric. A rotation during a live failure snapshot makes that capture ambiguous.
fill_replay_busy() {
  local dir="$OUT/scale-checkpoint"
  [ -s "$dir/first.ldif" ] && [ -s "$dir/writer.ldif" ] || return 1
  SCALE_DEADLINE_ACTIVE=0 docker run --rm --network none --log-driver none \
    -v vol-cv-c0:/opt/opendj/data:ro --entrypoint sh "$IMAGE" -c '
      cd /opt/opendj/data/logs || exit 1
      set -- access.[0-9]* access
      initial="$*"
      for file do
        [ "$file" != "access.[0-9]*" ] || continue
        cat "$file" || exit 1
      done
      set -- access.[0-9]* access
      [ "$initial" = "$*" ]
    ' | python3 -I "$HERE/fill-replay-busy.py" "$dir"
}

summarize_scale_comparison() { # <result>
  local busy stall='unavailable | unavailable | unavailable | unavailable'
  busy=$(fill_replay_busy) || busy='unavailable | unavailable'
  if [ -f "$OUT/csn-stall/summary.txt" ]; then
    stall=$(awk -F= '$2 ~ /^[0-9]+([.][0-9]+)?$/ { value[$1]=$2 }
      END { max=active=samples=captures="unavailable"
            if (("samples" in value) && value["samples"] > 0 &&
                ("max-observed-stall-s" in value) && ("active-s" in value)) {
              max=value["max-observed-stall-s"]; active=value["active-s"]
            }
            if (("samples" in value) && ("errors" in value))
              samples=value["samples"] " / " value["errors"] (value["errors"] > 0 ? " (partial)" : "")
            if (("captures" in value) && ("capture-errors" in value))
              captures=(value["captures"] - value["capture-errors"]) " / " value["capture-errors"]
            print max " | " active " | " samples " | " captures }' "$OUT/csn-stall/summary.txt")
  fi
  echo
  echo '| modrate UIDs | run | fill (UTC seconds, inclusive) | cv-c0 replay MODIFY BUSY during fill | cv-c0 max observed stall while writing (s) | cv-c0 sampled active time (s) | samples / errors | stall captures complete / failed |'
  echo '|---|---|---|---|---|---|---|---|'
  echo "| ${MODRATE_UID_MODE:-shared} | $1 | $busy | $stall |"
}

# The summary of the run, into $OUT/summary.md and, in GitHub Actions, the job summary
summarize() { # <result>
  local completed=0
  {
    echo "### Replication convergence ($TOPOLOGY): $1"
    echo
    echo "| | |"
    echo "|---|---|"
    echo "| servers | $ALL_NODES |"
    case $DISTURBANCE in
      scale-*) echo "| load | ${ROLLING_ELAPSED:--} s elapsed (limit $DURATION s), at most $LOAD_MOD_RATE modifications and $LOAD_ADD_RATE adds or deletes a second per directory server |" ;;
      *) echo "| load | $DURATION s on each directory server, at most $LOAD_MOD_RATE modifications and $LOAD_ADD_RATE adds or deletes a second |" ;;
    esac
    echo "| seeded users | $SAMPLE_DATA |"
    if [ -s "$OUT/disturbances.txt" ]; then
      completed=$(wc -l <"$OUT/disturbances.txt")
      awk -v start="${LOAD_START_MS:-0}" '{ action = ($4 ~ /^scale-/ ? "completed" : "serving again")
                                            printf "| disturbance | %s of %s %d s into the load, %s %d s later |\n",
                                              $4, $3, ($1 - start) / 1000, action, ($2 - $1) / 1000 }' "$OUT/disturbances.txt"
    fi
    if [ "$DISTURBANCE" != none ] && [ -z "${LOAD_START_MS:-}" ]; then
      # run.sh sets LOAD_START_MS as the load starts
      echo "| disturbance | $DISTURBANCE at $DISTURB_AT s into the load, not started: the run ended before the load |"
    elif [ "$DISTURBANCE" != none ] && [ "$completed" -lt "$DISTURB_STEPS" ]; then
      if [ "$completed" -eq 0 ]; then
        echo "| disturbance | $DISTURBANCE scheduled at $DISTURB_AT s into the load, not completed: 0 of $DISTURB_STEPS steps completed |"
      else
        echo "| disturbance | $DISTURBANCE not completed: $((completed)) of $DISTURB_STEPS steps completed |"
      fi
    fi
    if [ -f "$OUT/scale-checkpoint/backlog.txt" ]; then
      awk '/^[0-9]+ changes while the server was absent$/ { printf "| scale backlog | %s |\n", $0 }' \
        "$OUT/scale-checkpoint/backlog.txt"
    fi
    echo "| converged | ${CONVERGED_IN:--} s after the load |"
    if [ "$DISTURBANCE" = empty-rs ] && [ -n "${CONVERGED_IN:-}" ]; then
      if [ -s "$OUT/failover.txt" ]; then
        awk '{ printf "| failover | stopped %s; all directory servers connected to %s after %d s |\n", $1, $2, $3 }' "$OUT/failover.txt"
        completed=$(( $(wc -l <"$OUT/failover.txt") ))
      else
        completed=0
      fi
      if [ "$completed" -lt 2 ]; then
        echo "| failover | incomplete: $completed of 2 replication servers checked |"
      fi
    fi
    if [ -s "$OUT/samples.txt" ]; then
      awk '{ t[$1] = 1 } END { for (s in t) { n++; if (!min || s < min) min = s; if (s > max) max = s }
             printf "| samples of the monitor | %d, one every %d s |\n", n, (n > 1 ? (max - min) / (n - 1) : 0) }' "$OUT/samples.txt"
    fi
    if [ "$TOPOLOGY:$DISTURBANCE" = combined:scale-kept ]; then
      summarize_scale_comparison "$1"
    fi
    if [ -s "$OUT/samples.txt" ] && [ -s "$OUT/server-ids.txt" ]; then
      echo
      echo "Peaks during the load, over every replication server (a restart resets the counters, so these are maxima of the samples, not sums), and the connections to a replication server again after the topology came up, whatever made them:"
      echo
      echo "| directory server | peak missing-changes | peak approximate-delay (s) | reconnections |"
      echo "|---|---|---|---|"
      awk 'FILENAME == ARGV[1] { reconnections[$1] = $2; next }
           FILENAME == ARGV[2] { name[$1] = $2; next }
           ($3 in name) { if ($4 > m[$3]) m[$3] = $4; if ($5 > d[$3]) d[$3] = $5; seen[$3] = 1 }
           END { for (id in seen) printf "| %s | %d | %d | %s |\n", name[id], m[id], d[id], \
                   (name[id] in reconnections) ? reconnections[name[id]] : "-" }' \
        "$([ -f "$OUT/reconnections.txt" ] && echo "$OUT/reconnections.txt" || echo /dev/null)" \
        "$OUT/server-ids.txt" "$OUT/samples.txt" | sort
    fi
    if ls "$OUT"/changelog/*.txt >/dev/null 2>&1; then
      echo
      echo "Changes of the load missing from the changelog of each replication server (gaps in the sequence numbers of a replica; which ones in changelog/):"
      echo
      echo '```'
      for f in "$OUT"/changelog/*.txt; do
        grep -E ' [1-9][0-9]* missing$|cannot be read|encrypted|no domain' "$f" | sed "s/^/$(basename "$f" .txt): /"
      done | grep . || echo "none"
      echo '```'
    fi
    if ls "$OUT"/logs/*.expected >/dev/null 2>&1; then
      echo
      echo "Errors logged while a disturbed server went down and came back, which the disturbance expects - failed handshakes, and what a kill leaves behind (logs/*.expected):"
      echo
      echo '```'
      for f in "$OUT"/logs/*.expected; do
        sed "s/^/$(basename "$f" .expected): /" "$f"
      done
      echo '```'
    fi
    if ls "$OUT"/load/*.csv >/dev/null 2>&1; then
      echo
      echo "| client | average ops/s | intervals |"
      echo "|---|---|---|"
      for f in "$OUT"/load/*.csv; do
        awk -F, -v c="$(basename "$f" .csv)" '$1 ~ /^[0-9.]+$/ { rows++; avg = $3 } END { printf "| %s | %s | %d |\n", c, avg, rows }' "$f"
      done
    fi
    echo
    echo '```'
    sort -rn <<<"${PHASE_TIMES%$'\n'}"
    echo '```'
  } >"$OUT/summary.md" 2>/dev/null || true
  [ -z "${GITHUB_STEP_SUMMARY:-}" ] || cat "$OUT/summary.md" >>"$GITHUB_STEP_SUMMARY" || true
}
