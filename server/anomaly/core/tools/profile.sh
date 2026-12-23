#!/usr/bin/env bash
# Run example.py on one MVTec AD 2 category in Docker, logging GPU, RAM and CPU every 5 s.
#
# Usage: tools/profile.sh <category dir> <output dir> [example.py options...]
# Example: tools/profile.sh mvtec_ad_2/walnuts ~/results/profile/new --seed 0 --backbone vit_large_patch16_dinov3
#
# Writes to <output dir>: the results of example.py, log.txt (its output, each line timestamped),
# gpu.csv, mem.log, vmstat.log and command.txt (date, Docker image id, data and options).
# Summarize with tools/profile_summary.sh <output dir>. Needs the image built as `superadd`.
set -euo pipefail
if [ $# -lt 2 ]; then
    sed -n '2,9p' "$0"
    exit 1
fi
data=$(realpath "$1")
out=$(realpath -m "$2")
shift 2
image=superadd
mkdir -p "$out"
{
    echo "date: $(date '+%F %T %Z')"
    echo "image: $(docker image inspect --format '{{.Id}}' "$image")"
    echo "data: $data"
    echo "options: $*"
} > "$out/command.txt"

nvidia-smi --query-gpu=timestamp,utilization.gpu,memory.used --format=csv,noheader,nounits -l 5 > "$out/gpu.csv" &
pids=$!
vmstat -t 5 > "$out/vmstat.log" &
pids="$pids $!"
# MemAvailable counts reclaimable cache as free, unlike vmstat's "free".
while true; do
    awk -v t="$(date +%T)" '/^MemAvailable:/ {a = $2} /^SwapTotal:/ {st = $2} /^SwapFree:/ {sf = $2} /^Shmem:/ {sh = $2}
        END {printf "%s avail=%d swap_used=%d shmem=%d\n", t, a / 1024, (st - sf) / 1024, sh / 1024}' /proc/meminfo
    sleep 5
done > "$out/mem.log" &
pids="$pids $!"
trap 'kill $pids 2>/dev/null' EXIT

# --shm-size: --workers pass image batches through shared memory (Docker default: 64 MB).
docker run --rm --gpus all --shm-size 2g -e PYTHONUNBUFFERED=1 \
    -v "$data":/data:ro \
    -v "$HOME/.cache/huggingface":/root/.cache/huggingface \
    -v "$out":/results \
    "$image" python example.py \
    --train-dir /data/train/good \
    --test-dir /data/test_public --mask-dir /data/test_public/ground_truth \
    --output /results "$@" 2>&1 |
    while IFS= read -r line; do echo "$(date +%T) $line"; done | tee "$out/log.txt"
