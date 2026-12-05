#!/usr/bin/env bash
set -Eeuo pipefail

max_memory_mib="${1:-450}"
if [[ ! "$max_memory_mib" =~ ^[0-9]+$ ]] || (( max_memory_mib < 1 || max_memory_mib > 512 )); then
  echo "Memory threshold must be an integer from 1 to 512 MiB." >&2
  exit 2
fi

repo_root="$(git rev-parse --show-toplevel)"
cd "$repo_root"

output_dir="${MEASURE_OUTPUT_DIR:-${RUNNER_TEMP:-/tmp}/indica-filmes-container-measurements}"
mkdir -p "$output_dir"
summary_file="${GITHUB_STEP_SUMMARY:-/dev/null}"
run_suffix="${GITHUB_RUN_ID:-local}-$$"
network="indica-measure-${run_suffix}"
mongo_name="indica-measure-mongo-${run_suffix}"
baseline_image="indica-filmes:baseline-${run_suffix}"
new_image="indica-filmes:new-${run_suffix}"
default_java_opts="-Xms64m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=32m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError -Dspring.jmx.enabled=false"
declare -a app_names=()
failures=0

cleanup() {
  for app_name in "${app_names[@]}"; do
    docker rm -f "$app_name" >/dev/null 2>&1 || true
  done
  docker rm -f "$mongo_name" >/dev/null 2>&1 || true
  docker network rm "$network" >/dev/null 2>&1 || true
  docker image rm "$baseline_image" "$new_image" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker network create "$network" >/dev/null
git show origin/main:Dockerfile > "$output_dir/Dockerfile.baseline"
docker build --file - --tag "$baseline_image" . < "$output_dir/Dockerfile.baseline" \
  2>&1 | tee "$output_dir/build-baseline.log"
docker build --file Dockerfile --tag "$new_image" . 2>&1 | tee "$output_dir/build-new.log"
docker run --detach --name "$mongo_name" --network "$network" --network-alias mongo mongo:7 \
  > "$output_dir/mongo-container-id.txt"

mongo_ready=0
for _ in $(seq 1 90); do
  if docker exec "$mongo_name" mongosh --quiet --eval 'db.adminCommand("ping").ok' 2>/dev/null \
      | grep -q '^1$'; then
    mongo_ready=1
    break
  fi
  sleep 2
done
if (( mongo_ready == 0 )); then
  docker logs "$mongo_name" > "$output_dir/mongo.log" 2>&1 || true
  echo "Local MongoDB did not become ready." >&2
  exit 1
fi

request() {
  local url="$1"
  local response
  response="$(curl --silent --show-error --output /dev/null --max-time 15 \
    --write-out '%{http_code} %{time_total}' "$url")"
  local status="${response%% *}"
  local seconds="${response#* }"
  if [[ ! "$status" =~ ^2[0-9][0-9]$ ]]; then
    echo "Expected a 2xx response from $url, got HTTP $status." >&2
    return 1
  fi
  printf '%s' "$seconds"
}

wait_for_boot() {
  local url="$1"
  local started_ns="$2"
  local deadline=$((SECONDS + 300))
  while (( SECONDS < deadline )); do
    local status
    status="$(curl --silent --output /dev/null --max-time 2 --write-out '%{http_code}' "$url" || true)"
    if [[ "$status" == "200" ]]; then
      local finished_ns
      finished_ns="$(date +%s%N)"
      awk -v start="$started_ns" -v end="$finished_ns" 'BEGIN { printf "%.3f", (end-start)/1000000000 }'
      return 0
    fi
    sleep 1
  done
  return 1
}

read_memory_file() {
  local container="$1"
  local filename="$2"
  docker exec "$container" sh -c "cat /sys/fs/cgroup/$filename 2>/dev/null" 2>/dev/null || true
}

printf '%s\n' \
  '## Constrained-container measurements' \
  '' \
  "Memory threshold for the new image: ${max_memory_mib} MiB. Both images run the current application sources; the baseline uses the Dockerfile from \`origin/main\`." \
  '' \
  '| Image | CPU | Boot to robots.txt (s) | First movies (s) | First random (s) | memory.current (MiB) | memory.peak (MiB) | OOMKilled |' \
  '|---|---:|---:|---:|---:|---:|---:|:---:|' >> "$summary_file"

for image_name in baseline new; do
  if [[ "$image_name" == baseline ]]; then image="$baseline_image"; else image="$new_image"; fi
  for cpu in 0.1 0.25; do
    container_name="indica-measure-${image_name}-${cpu//./}-${run_suffix}"
    app_names+=("$container_name")
    docker_host_port=""
    started_ns="$(date +%s%N)"
    docker run --detach --name "$container_name" --network "$network" \
      --memory=512m --memory-swap=512m --cpus="$cpu" \
      --publish 127.0.0.1::8080 \
      --env MONGODB_URI=mongodb://mongo:27017/indica-filmes \
      --env MONGODB_DATABASE=indica-filmes \
      --env PORT=8080 \
      --env FALLBACK_LOCAL_ENABLED=false \
      --env SWAGGER_ENABLED=false \
      --env TMDB_API_KEY= \
      --env TMDB_READ_ACCESS_TOKEN= \
      "$image" > "$output_dir/${image_name}-${cpu}-container-id.txt"
    docker_host_port="$(docker inspect --format '{{(index (index .NetworkSettings.Ports "8080/tcp") 0).HostPort}}' "$container_name")"
    app_url="http://127.0.0.1:${docker_host_port}"
    if ! boot_seconds="$(wait_for_boot "$app_url/robots.txt" "$started_ns")"; then
      docker logs "$container_name" > "$output_dir/${image_name}-${cpu}-app.log" 2>&1 || true
      echo "Image $image_name did not serve robots.txt within 300 seconds at $cpu CPU." >&2
      exit 1
    fi
    docker logs "$container_name" > "$output_dir/${image_name}-${cpu}-app.log" 2>&1

    movies_seconds="$(request "$app_url/api/v1/movies")"
    random_seconds="$(request "$app_url/api/v1/movies/random?generos=Drama")"
    for request_number in $(seq 1 200); do
      if (( request_number % 2 == 0 )); then
        request "$app_url/api/v1/movies" >/dev/null
      else
        request "$app_url/api/v1/movies/random?generos=Drama" >/dev/null
      fi
    done

    memory_current="$(read_memory_file "$container_name" memory.current)"
    memory_peak="$(read_memory_file "$container_name" memory.peak)"
    if [[ ! "$memory_current" =~ ^[0-9]+$ || ! "$memory_peak" =~ ^[0-9]+$ ]]; then
      docker stats --no-stream --format '{{.MemUsage}}' "$container_name" \
        > "$output_dir/${image_name}-${cpu}-docker-stats.txt"
      echo "Required cgroup memory.current/memory.peak metrics are unavailable for $container_name." >&2
      exit 1
    fi
    memory_current_mib="$(awk -v bytes="${memory_current:-0}" 'BEGIN { if (bytes == 0) printf "n/a"; else printf "%.1f", bytes/1048576 }')"
    memory_peak_mib="$(awk -v bytes="${memory_peak:-0}" 'BEGIN { if (bytes == 0) printf "n/a"; else printf "%.1f", bytes/1048576 }')"
    oom_killed="$(docker inspect --format '{{.State.OOMKilled}}' "$container_name")"
    printf '| %s | %s | %s | %s | %s | %s | %s | %s |\n' \
      "$image_name" "$cpu" "$boot_seconds" "$movies_seconds" "$random_seconds" \
      "$memory_current_mib" "$memory_peak_mib" "$oom_killed" >> "$summary_file"

    if [[ "$oom_killed" == true ]]; then
      failures=1
    fi
    if [[ "$image_name" == new && "$memory_peak_mib" != n/a ]] \
        && awk -v observed="$memory_peak_mib" -v limit="$max_memory_mib" \
          'BEGIN { exit !(observed > limit) }'; then
      failures=1
    fi
  done
done

printf '\n%s\n' \
  '### AppCDS class-loading evidence' \
  '' >> "$summary_file"

cds_name="indica-measure-cds-${run_suffix}"
app_names+=("$cds_name")
docker run --detach --name "$cds_name" --network "$network" \
  --memory=512m --memory-swap=512m --cpus=0.25 \
  --publish 127.0.0.1::8080 \
  --env MONGODB_URI=mongodb://mongo:27017/indica-filmes \
  --env MONGODB_DATABASE=indica-filmes \
  --env PORT=8080 \
  --env FALLBACK_LOCAL_ENABLED=false \
  --env SWAGGER_ENABLED=false \
  --env TMDB_API_KEY= \
  --env TMDB_READ_ACCESS_TOKEN= \
  --env JAVA_OPTS="$default_java_opts -Xlog:class+load=info:file=/tmp/cds.log" \
  "$new_image" > "$output_dir/cds-container-id.txt"
cds_port="$(docker inspect --format '{{(index (index .NetworkSettings.Ports "8080/tcp") 0).HostPort}}' "$cds_name")"
if ! wait_for_boot "http://127.0.0.1:${cds_port}/robots.txt" "$(date +%s%N)" >/dev/null; then
  docker logs "$cds_name" > "$output_dir/cds-app.log" 2>&1 || true
  echo "CDS evidence instance did not start." >&2
  exit 1
fi
request "http://127.0.0.1:${cds_port}/api/v1/movies" >/dev/null
request "http://127.0.0.1:${cds_port}/api/v1/movies/random?generos=Drama" >/dev/null
docker cp "$cds_name:/tmp/cds.log" "$output_dir/cds-class-load.log"
shared_count="$(grep -Ec 'org\.springframework\..*source: shared objects file' "$output_dir/cds-class-load.log" || true)"
jar_count="$(grep -Ec 'org\.springframework\..*source: (file:|jar:)' "$output_dir/cds-class-load.log" || true)"
printf '| Spring classes from CDS shared archive | Spring classes loaded from JAR |\n|---:|---:|\n| %s | %s |\n' \
  "$shared_count" "$jar_count" >> "$summary_file"
if (( shared_count <= jar_count )); then
  echo "AppCDS did not serve a majority of loaded Spring classes (shared=$shared_count, jar=$jar_count)." >&2
  failures=1
fi

printf '\n%s\n' '### Separate NMT diagnostic run' '' >> "$summary_file"
nmt_name="indica-measure-nmt-${run_suffix}"
app_names+=("$nmt_name")
docker run --detach --name "$nmt_name" --network "$network" \
  --memory=512m --memory-swap=512m --cpus=0.25 \
  --env MONGODB_URI=mongodb://mongo:27017/indica-filmes \
  --env MONGODB_DATABASE=indica-filmes \
  --env PORT=8080 \
  --env TMDB_API_KEY= \
  --env TMDB_READ_ACCESS_TOKEN= \
  --env JAVA_OPTS="$default_java_opts -XX:NativeMemoryTracking=summary" \
  "$new_image" > "$output_dir/nmt-container-id.txt"
nmt_ready=0
for _ in $(seq 1 300); do
  if docker logs "$nmt_name" 2>&1 | grep -q 'Started IndicaFilmesApplication'; then
    nmt_ready=1
    break
  fi
  sleep 1
done
if (( nmt_ready == 1 )); then
  if docker exec "$nmt_name" sh -c 'command -v jcmd >/dev/null 2>&1'; then
    docker exec "$nmt_name" jcmd 1 VM.native_memory summary \
      > "$output_dir/nmt-summary.txt" 2>&1 || true
    printf 'NMT output captured in the workflow artifact.\n\n' >> "$summary_file"
  else
    printf 'NMT was enabled, but jcmd is not present in the runtime image; see the container logs.\n\n' \
      >> "$summary_file"
  fi
else
  docker logs "$nmt_name" > "$output_dir/nmt-app.log" 2>&1 || true
  printf 'The separate NMT instance did not reach application startup; see the workflow artifact.\n\n' \
    >> "$summary_file"
fi

if (( failures != 0 )); then
  echo "Measurement failed an OOM or configured memory/CDS threshold." >&2
  exit 1
fi
