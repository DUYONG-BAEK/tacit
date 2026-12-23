#!/usr/bin/env bash
# Summarize a run of tools/profile.sh: settings, step times, metrics, and GPU, RAM and CPU every 30 s.
#
# Usage: tools/profile_summary.sh <output dir>
set -euo pipefail
if [ $# -ne 1 ]; then
    sed -n '2,4p' "$0"
    exit 1
fi
out=$1
echo "== command"
cat "$out/command.txt"
echo "== log"
grep -E "Reserving|memory is available|\[time\]|\(post-processing|[0-9] (image|pixel)_" "$out/log.txt" || true
echo "== steps"
sed -n '/ step  *seconds/,/ total /p' "$out/log.txt"
echo "== GPU (30 s): utilization, memory"
awk -F', ' '{n++; s += $2; if ($3 > m) m = $3} NR % 6 == 1 {split($1, t, " "); print t[2], $2 "%", $3 "MiB"}
    END {printf "mean utilization %.0f%%, max memory %d MiB\n", s / n, m}' "$out/gpu.csv"
echo "== RAM (30 s): available, swap used, shared memory (MB)"
awk '{split($2, a, "="); split($3, w, "="); split($4, h, "=")
    if (NR == 1) {w0 = w[2]; mw = w[2]}
    if (NR == 1 || a[2] < mn) {mn = a[2]; mt = $1}
    if (w[2] > mw) mw = w[2]
    if (h[2] > mh) mh = h[2]}
    NR % 6 == 1 {print}
    END {print "min available", mn, "MB at", mt, "| swap used: start", w0, "max", mw, "MB | max shmem", mh, "MB"}' "$out/mem.log"
echo "== CPU (30 s): us+sy, iowait, swap in/out"
awk '$1 ~ /^[0-9]+$/ {n++; s += $13 + $14; if (n % 6 == 1) print $NF, "cpu=" $13 + $14 "%", "iowait=" $16 "%", "si=" $7, "so=" $8}
    END {printf "mean cpu %.0f%%\n", s / n}' "$out/vmstat.log"
