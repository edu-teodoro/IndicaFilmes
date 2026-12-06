#!/usr/bin/env bash
set -uo pipefail

max_memory_mib="${1:-450}"
require_cds="${2:-false}"
if [[ ! "$max_memory_mib" =~ ^[0-9]+$ ]] || (( max_memory_mib < 1 || max_memory_mib > 512 )); then
  echo "Memory threshold must be an integer from 1 to 512 MiB; using 450 MiB to finish measurements." >&2
  max_memory_mib=450
  input_error=1
else
  input_error=0
fi
if [[ "$require_cds" != true && "$require_cds" != false ]]; then
  echo "require_cds must be true or false; using false to finish measurements." >&2
  require_cds=false
  input_error=1
fi

repo_root="$(git rev-parse --show-toplevel 2>/dev/null || pwd)"
cd "$repo_root" || exit 1
output_dir="${MEASURE_OUTPUT_DIR:-${RUNNER_TEMP:-/tmp}/indica-filmes-container-measurements}"
mkdir -p "$output_dir" || exit 1
summary_file="${GITHUB_STEP_SUMMARY:-/dev/null}"
run_suffix="${GITHUB_RUN_ID:-local}-$$"
network="indica-measure-${run_suffix}"
mongo_name="indica-measure-mongo-${run_suffix}"
baseline_image="indica-filmes:baseline-${run_suffix}"
new_image="indica-filmes:new-${run_suffix}"
default_java_opts="-Xms64m -Xmx256m -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=32m -Xss512k -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:+ExitOnOutOfMemoryError -Dspring.jmx.enabled=false"
scenario_file="$output_dir/scenarios.tsv"
issues_file="$output_dir/issues.tsv"
cds_file="$output_dir/cds.tsv"
declare -a app_names=()
declare -A image_ready=([baseline]=false [new]=false)
failures="$input_error"

: > "$scenario_file"
: > "$issues_file"
: > "$cds_file"

clean_field() {
  printf '%s' "${1:-}" | tr '\t\r\n' '   '
}

add_issue() {
  local severity="$1" category="$2" target="$3" message="$4" value="${5:-}"
  printf '%s\t%s\t%s\t%s\t%s\n' \
    "$severity" "$(clean_field "$category")" "$(clean_field "$target")" \
    "$(clean_field "$message")" "$(clean_field "$value")" >> "$issues_file"
  if [[ "$severity" == ERROR ]]; then failures=1; fi
}

record_scenario() {
  printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' \
    "$@" >> "$scenario_file"
}

cleanup() {
  local app_name
  for app_name in "${app_names[@]}"; do docker_timeout 10 rm -f "$app_name" >/dev/null 2>&1 || true; done
  docker_timeout 10 rm -f "$mongo_name" >/dev/null 2>&1 || true
  docker_timeout 10 network rm "$network" >/dev/null 2>&1 || true
  docker_timeout 10 image rm "$baseline_image" "$new_image" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker_timeout() {
  local seconds="$1"
  shift
  timeout "${seconds}s" docker "$@"
}

if (( input_error != 0 )); then
  add_issue ERROR input validation "workflow inputs" "Invalid workflow input; a safe default was used to complete measurements." "$max_memory_mib MiB, require_cds=$require_cds"
fi

printf '%s\n' \
  '## Constrained-container measurements' \
  '' \
  "Configured new-image memory ceiling: ${max_memory_mib} MiB. The baseline uses the fixed original Dockerfile at \`scripts/baseline/Dockerfile\`; it runs \`java -jar app.jar\` without a non-root user or JVM memory flags." \
  '' \
  '| Image | CPU | Docker run to HTTP 200 (s) | Spring Started in (s) | First movies (HTTP / s) | First random (HTTP / s) | memory.current (MiB) | memory.peak (MiB) | OOMKilled | JVM | Status |' \
  '|---|---:|---:|---:|---:|---:|---:|---:|:---:|---|---|' > "$output_dir/results.md"

if docker_timeout 20 network create "$network" > "$output_dir/network.log" 2>&1; then
  network_ready=true
else
  network_ready=false
  add_issue ERROR docker_network "$network" "Failed to create measurement network." "$(tail -n 1 "$output_dir/network.log")"
fi

if docker_timeout 600 build --file scripts/baseline/Dockerfile --tag "$baseline_image" . \
    > "$output_dir/build-baseline.log" 2>&1; then
  image_ready[baseline]=true
else
  add_issue ERROR build baseline "Failed to build the unoptimized baseline image." "$(tail -n 1 "$output_dir/build-baseline.log")"
fi
if docker_timeout 600 build --file Dockerfile --tag "$new_image" . > "$output_dir/build-new.log" 2>&1; then
  image_ready[new]=true
else
  add_issue ERROR build new "Failed to build the optimized image." "$(tail -n 1 "$output_dir/build-new.log")"
fi

mongo_ready=false
if [[ "$network_ready" == true ]] \
    && docker_timeout 30 run --detach --name "$mongo_name" --network "$network" --network-alias mongo mongo:7 \
      > "$output_dir/mongo-container-id.txt" 2> "$output_dir/mongo-run.err"; then
  for _ in $(seq 1 90); do
    mongo_state="$(docker_timeout 5 inspect --format '{{.State.Status}}' "$mongo_name" 2>/dev/null || true)"
    if [[ "$mongo_state" != running ]]; then break; fi
    if docker_timeout 5 exec "$mongo_name" mongosh --quiet --eval 'db.adminCommand("ping").ok' 2>/dev/null \
        | grep '^1$' >/dev/null; then
      mongo_ready=true
      break
    fi
    sleep 2
  done
fi
if [[ "$mongo_ready" != true ]]; then
  docker_timeout 10 logs "$mongo_name" > "$output_dir/mongo.log" 2>&1 || true
  add_issue ERROR mongo "local MongoDB" "MongoDB did not become ready; app scenarios will still be attempted." ""
fi

request_timing() {
  local response status seconds url="$1"
  response="$(curl --silent --show-error --output /dev/null --connect-timeout 1 --max-time 10 \
    --write-out '%{http_code}\t%{time_total}' "$url" 2>/dev/null || true)"
  status="${response%%$'\t'*}"
  seconds="${response#*$'\t'}"
  [[ "$status" =~ ^[0-9]{3}$ ]] || status=000
  [[ "$seconds" =~ ^[0-9]+([.][0-9]+)?$ ]] || seconds=n/a
  printf '%s\t%s' "$status" "$seconds"
  [[ "$status" =~ ^2[0-9][0-9]$ ]]
}

wait_for_boot() {
  local container="$1" url="$2" started_ns="$3" deadline=$((SECONDS + 90)) status finished_ns
  status="$(docker_timeout 5 inspect --format '{{.State.Status}}' "$container" 2>/dev/null || true)"
  if [[ "$status" != running ]]; then return 1; fi
  while (( SECONDS < deadline )); do
    status="$(curl --silent --output /dev/null --connect-timeout 1 --max-time 3 \
      --write-out '%{http_code}' "$url" 2>/dev/null || true)"
    if [[ "$status" == 200 ]]; then
      finished_ns="$(date +%s%N)"
      awk -v start="$started_ns" -v end="$finished_ns" 'BEGIN { printf "%.3f", (end-start)/1000000000 }'
      return 0
    fi
    sleep 1
  done
  return 1
}

read_memory_file() {
  docker_timeout 5 exec "$1" sh -c "cat /sys/fs/cgroup/$2 2>/dev/null" 2>/dev/null || true
}

measure_scenario() {
  local image_name="$1" cpu="$2" image container_name host_port app_url started_ns boot_seconds=n/a
  local spring_started=n/a movies_result random_result movies_http=000 movies_seconds=n/a
  local random_http=000 random_seconds=n/a memory_current=n/a memory_peak=n/a oom_killed=unknown
  local java_version=n/a app_log status=partial mixed_failures=0 request_number

  if [[ "$image_name" == baseline ]]; then image="$baseline_image"; else image="$new_image"; fi
  container_name="indica-measure-${image_name}-${cpu//./}-${run_suffix}"
  app_log="$output_dir/${image_name}-${cpu}-app.log"
  app_names+=("$container_name")

  if [[ "${image_ready[$image_name]}" != true ]]; then
    add_issue ERROR scenario "$image_name/$cpu" "Scenario skipped because its image did not build." ""
    record_scenario "$image_name" "$cpu" n/a n/a 000 n/a 000 n/a n/a n/a unknown n/a skipped "image build failed"
    return
  fi

  started_ns="$(date +%s%N)"
  if docker_timeout 30 run --detach --name "$container_name" --network "$network" \
      --memory=512m --memory-swap=512m --cpus="$cpu" \
      --publish 127.0.0.1::8080 \
      --env MONGODB_URI=mongodb://mongo:27017/indica-filmes \
      --env MONGODB_DATABASE=indica-filmes \
      --env PORT=8080 \
      --env FALLBACK_LOCAL_ENABLED=false \
      --env SWAGGER_ENABLED=false \
      --env TMDB_API_KEY= \
      --env TMDB_READ_ACCESS_TOKEN= \
      "$image" > "$output_dir/${image_name}-${cpu}-container-id.txt" \
      2> "$output_dir/${image_name}-${cpu}-docker-run.err"; then
    :
  else
    run_status=$?
    add_issue ERROR docker_run "$image_name/$cpu" "Could not start the scenario container." "exit=$run_status; $(tail -n 1 "$output_dir/${image_name}-${cpu}-docker-run.err")"
    record_scenario "$image_name" "$cpu" n/a n/a 000 n/a 000 n/a n/a n/a unknown n/a failed "docker run failed"
    return
  fi

  host_port="$(docker_timeout 5 inspect --format '{{(index (index .NetworkSettings.Ports "8080/tcp") 0).HostPort}}' "$container_name" 2>/dev/null || true)"
  if [[ "$host_port" =~ ^[0-9]+$ ]]; then app_url="http://127.0.0.1:${host_port}"; else app_url="http://127.0.0.1:0"; fi

  if [[ "$host_port" =~ ^[0-9]+$ ]] \
      && boot_seconds="$(wait_for_boot "$container_name" "$app_url/robots.txt" "$started_ns")"; then
    :
  else
    add_issue ERROR boot "$image_name/$cpu" "No HTTP 200 from /robots.txt within 90 seconds." "$boot_seconds"
  fi

  if [[ "$host_port" =~ ^[0-9]+$ ]]; then
    movies_result="$(request_timing "$app_url/api/v1/movies")"
    movies_http="${movies_result%%$'\t'*}"
    movies_seconds="${movies_result#*$'\t'}"
    if [[ ! "$movies_http" =~ ^2[0-9][0-9]$ ]]; then
      add_issue ERROR first_request "$image_name/$cpu /api/v1/movies" "First movies request did not return 2xx." "HTTP $movies_http, ${movies_seconds}s"
    fi

    random_result="$(request_timing "$app_url/api/v1/movies/random?generos=Drama")"
    random_http="${random_result%%$'\t'*}"
    random_seconds="${random_result#*$'\t'}"
    if [[ ! "$random_http" =~ ^2[0-9][0-9]$ ]]; then
      add_issue ERROR first_request "$image_name/$cpu /api/v1/movies/random" "First random request did not return 2xx." "HTTP $random_http, ${random_seconds}s"
    fi

    for request_number in $(seq 1 200); do
      if (( request_number % 2 == 0 )); then
        request_timing "$app_url/api/v1/movies" >/dev/null || ((mixed_failures+=1))
      else
        request_timing "$app_url/api/v1/movies/random?generos=Drama" >/dev/null || ((mixed_failures+=1))
      fi
    done
    if (( mixed_failures > 0 )); then
      add_issue ERROR mixed_requests "$image_name/$cpu" "Some of the 200 mixed requests failed." "$mixed_failures/200 failed"
    fi
  else
    add_issue ERROR endpoint_requests "$image_name/$cpu" "Cannot query app endpoints because Docker did not publish a host port." ""
  fi

  docker_timeout 10 logs "$container_name" > "$app_log" 2>&1 || true
  spring_started="$(grep -Eo 'Started IndicaFilmesApplication in [0-9]+([.][0-9]+)? seconds' "$app_log" \
    | tail -n 1 | awk '{print $4}')"
  [[ "$spring_started" =~ ^[0-9]+([.][0-9]+)?$ ]] || spring_started=n/a
  if [[ "$spring_started" == n/a ]]; then
    add_issue ERROR spring_start "$image_name/$cpu" "Spring 'Started in' duration was not found in container logs." "$app_log"
  fi
  java_version="$(grep -Eo 'using Java [^ ]+' "$app_log" | tail -n 1 | awk '{print $3}')"
  [[ -n "$java_version" ]] || java_version=n/a
  if [[ "$java_version" == n/a ]]; then
    add_issue ERROR java_version "$image_name/$cpu" "Java version was not found in application logs." ""
  fi

  memory_current="$(read_memory_file "$container_name" memory.current)"
  memory_peak="$(read_memory_file "$container_name" memory.peak)"
  if [[ ! "$memory_current" =~ ^[0-9]+$ || ! "$memory_peak" =~ ^[0-9]+$ ]]; then
    add_issue ERROR cgroup_memory "$image_name/$cpu" "Could not read numeric cgroup memory.current and memory.peak." "current=${memory_current:-missing}, peak=${memory_peak:-missing}"
    memory_current=n/a
    memory_peak=n/a
  fi

  oom_killed="$(docker_timeout 5 inspect --format '{{.State.OOMKilled}}' "$container_name" 2>/dev/null || true)"
  if [[ "$oom_killed" == true ]]; then
    add_issue ERROR OOMKilled "$image_name/$cpu" "Docker reports the app container was OOM-killed." "OOMKilled=true"
  elif [[ "$oom_killed" != false ]]; then
    oom_killed=unknown
    add_issue ERROR OOMKilled "$image_name/$cpu" "Could not determine the container OOMKilled state." "OOMKilled=unknown"
  fi
  if [[ "$image_name" == new && "$memory_peak" =~ ^[0-9]+$ ]]; then
    if (( memory_peak > max_memory_mib * 1048576 )); then
      add_issue ERROR memory_peak "$image_name/$cpu" "New image exceeded the configured cgroup memory peak ceiling." "$((memory_peak / 1048576)) MiB > ${max_memory_mib} MiB"
    fi
  fi

  status=ok
  if [[ "$mongo_ready" != true ]]; then status=partial; fi
  if grep -Fq "$image_name/$cpu" "$issues_file"; then status=partial; fi
  record_scenario "$image_name" "$cpu" "$boot_seconds" "$spring_started" \
    "$movies_http" "$movies_seconds" "$random_http" "$random_seconds" \
    "$memory_current" "$memory_peak" "$oom_killed" "$java_version" "$status" ""
}

for image_name in baseline new; do
  for cpu in 0.1 0.25; do
    measure_scenario "$image_name" "$cpu"
  done
done

while IFS=$'\t' read -r image cpu boot_seconds spring_started movies_http movies_seconds \
    random_http random_seconds memory_current memory_peak oom_killed java_version status; do
  current_mib=n/a
  peak_mib=n/a
  movies_measure="$movies_http / n/a"
  random_measure="$random_http / n/a"
  if [[ "$movies_seconds" =~ ^[0-9]+([.][0-9]+)?$ ]]; then movies_measure="$movies_http / ${movies_seconds}s"; fi
  if [[ "$random_seconds" =~ ^[0-9]+([.][0-9]+)?$ ]]; then random_measure="$random_http / ${random_seconds}s"; fi
  if [[ "$memory_current" =~ ^[0-9]+$ ]]; then
    current_mib="$(awk -v bytes="$memory_current" 'BEGIN { printf "%.1f", bytes/1048576 }')"
  fi
  if [[ "$memory_peak" =~ ^[0-9]+$ ]]; then
    peak_mib="$(awk -v bytes="$memory_peak" 'BEGIN { printf "%.1f", bytes/1048576 }')"
  fi
  printf '| %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s |\n' \
    "$image" "$cpu" "$boot_seconds" "$spring_started" "$movies_measure" \
    "$random_measure" "$current_mib" "$peak_mib" "$oom_killed" \
    "$java_version" "$status" >> "$output_dir/results.md"
done < "$scenario_file"

printf '%s\n' '## AppCDS evidence' '' \
  '| Spring classes from shared archive | Spring classes loaded from JAR | CDS status |' \
  '|---:|---:|---|' >> "$output_dir/results.md"

cds_shared=0
cds_jar=0
cds_status=unavailable
cds_name="indica-measure-cds-${run_suffix}"
if [[ "${image_ready[new]}" == true && "$network_ready" == true ]]; then
  cds_opts="$default_java_opts -Xlog:cds=info:file=/tmp/cds-startup.log:uptime -Xlog:class+load=info:file=/tmp/class-load.log:uptime"
  app_names+=("$cds_name")
  if docker_timeout 30 run --detach --name "$cds_name" --network "$network" \
      --memory=512m --memory-swap=512m --cpus=0.25 --publish 127.0.0.1::8080 \
      --env MONGODB_URI=mongodb://mongo:27017/indica-filmes \
      --env MONGODB_DATABASE=indica-filmes --env PORT=8080 \
      --env FALLBACK_LOCAL_ENABLED=false --env SWAGGER_ENABLED=false \
      --env TMDB_API_KEY= --env TMDB_READ_ACCESS_TOKEN= \
      --env JAVA_OPTS="$cds_opts" "$new_image" \
      > "$output_dir/cds-container-id.txt" 2> "$output_dir/cds-docker-run.err"; then
    cds_port="$(docker_timeout 5 inspect --format '{{(index (index .NetworkSettings.Ports "8080/tcp") 0).HostPort}}' "$cds_name" 2>/dev/null || true)"
    cds_url="http://127.0.0.1:${cds_port:-0}"
    if [[ "$cds_port" =~ ^[0-9]+$ ]]; then
      wait_for_boot "$cds_name" "$cds_url/robots.txt" "$(date +%s%N)" >/dev/null || true
      request_timing "$cds_url/api/v1/movies" >/dev/null || true
      request_timing "$cds_url/api/v1/movies/random?generos=Drama" >/dev/null || true
    fi
    docker_timeout 20 cp "$cds_name:/tmp/cds-startup.log" "$output_dir/cds-startup-full.log" \
      > "$output_dir/cds-copy-startup.log" 2>&1 || true
    docker_timeout 20 cp "$cds_name:/tmp/class-load.log" "$output_dir/cds-class-load.log" \
      > "$output_dir/cds-copy-classes.log" 2>&1 || true
    if [[ -f "$output_dir/cds-startup-full.log" ]]; then
      grep -E '^\[[[:space:]]*(0([.][0-9]+)?|1([.]0+)?)s\]' "$output_dir/cds-startup-full.log" \
        > "$output_dir/cds-first-second.log" || true
    else
      : > "$output_dir/cds-first-second.log"
    fi
    if [[ -f "$output_dir/cds-class-load.log" ]]; then
      cds_shared="$(grep -Ec 'org\.springframework\..*source: shared objects file' "$output_dir/cds-class-load.log" || true)"
      cds_jar="$(grep -Ec 'org\.springframework\..*source: (file:|jar:)' "$output_dir/cds-class-load.log" || true)"
    fi
    if (( cds_shared > cds_jar )); then
      cds_status=used
    else
      cds_status=not_used
    fi
  else
    echo "Could not start CDS diagnostic container." > "$output_dir/cds-docker-run.err"
    : > "$output_dir/cds-first-second.log"
  fi
else
  printf 'CDS diagnostic skipped because the new image or Docker network is unavailable.\n' \
    > "$output_dir/cds-diagnostic-skipped.log"
  : > "$output_dir/cds-first-second.log"
fi

printf '%s\t%s\t%s\n' "$cds_shared" "$cds_jar" "$cds_status" > "$cds_file"
printf '| %s | %s | %s |\n' "$cds_shared" "$cds_jar" "$cds_status" >> "$output_dir/results.md"
if [[ "$cds_status" != used ]]; then
  if [[ "$require_cds" == true ]]; then
    add_issue ERROR CDS "new image" "AppCDS did not serve a majority of Spring classes from the shared archive." "shared=$cds_shared, jar=$cds_jar"
  else
    add_issue WARNING CDS "new image" "AppCDS did not serve a majority of Spring classes from the shared archive." "shared=$cds_shared, jar=$cds_jar"
  fi
fi

if node - "$output_dir" "$max_memory_mib" "$require_cds" <<'NODE'
const fs = require("node:fs");
const path = require("node:path");

const directory = process.argv[2];
const memoryLimit = Number(process.argv[3]);
const requireCds = process.argv[4] === "true";
const readRows = (filename) => fs.readFileSync(path.join(directory, filename), "utf8")
  .split(/\r?\n/).filter(Boolean).map((line) => line.split("\t"));
const numberOrNull = (value, parse = Number) => {
  if (!value || value === "n/a") return null;
  const parsed = parse(value);
  return Number.isFinite(parsed) ? parsed : null;
};
const scenarioFields = [
  "image", "cpu", "docker_run_to_first_200_seconds", "spring_started_in_seconds",
  "first_movies_http", "first_movies_seconds", "first_random_http", "first_random_seconds",
  "memory_current_bytes", "memory_peak_bytes", "oom_killed", "java_version", "status", "error",
];
const scenarios = readRows("scenarios.tsv").map((row) => {
  const item = Object.fromEntries(scenarioFields.map((field, index) => [field, row[index] ?? ""]));
  for (const field of ["cpu", "docker_run_to_first_200_seconds", "spring_started_in_seconds",
    "first_movies_seconds", "first_random_seconds"]) item[field] = numberOrNull(item[field]);
  for (const field of ["first_movies_http", "first_random_http", "memory_current_bytes", "memory_peak_bytes"]) {
    item[field] = numberOrNull(item[field], (value) => Number.parseInt(value, 10));
  }
  item.oom_killed = item.oom_killed === "true" ? true : item.oom_killed === "false" ? false : null;
  item.error = item.error || null;
  return item;
});
const issues = readRows("issues.tsv").map(([severity, category, target, message, measured_value]) => ({
  severity, category, target, message, measured_value,
}));
const [shared, jars, cdsStatus] = readRows("cds.tsv")[0];
const result = {
  memory_limit_mib: memoryLimit,
  require_cds: requireCds,
  baseline: {
    dockerfile: "scripts/baseline/Dockerfile",
    runtime: "java -jar app.jar",
    jvm_memory_flags: false,
    non_root_user: false,
  },
  scenarios,
  appcds: {
    spring_classes_from_shared_archive: Number(shared),
    spring_classes_from_jars: Number(jars),
    status: cdsStatus,
    first_second_log: "cds-first-second.log",
  },
  issues,
};
fs.writeFileSync(path.join(directory, "results.json"), `${JSON.stringify(result, null, 2)}\n`);
NODE
then
  :
else
  add_issue ERROR results_json "artifact" "Could not serialize results.json." ""
  printf '{"error":"Could not serialize results.json"}\n' > "$output_dir/results.json"
fi

{
  printf '\n## Measurement issues\n\n'
  if [[ -s "$issues_file" ]]; then
    printf '| Severity | Category | Scenario | Message | Measured value |\n|---|---|---|---|---|\n'
    while IFS=$'\t' read -r severity category target message value; do
      printf '| %s | %s | %s | %s | %s |\n' "$severity" "$category" "$target" "$message" "$value"
    done < "$issues_file"
  else
    printf 'No OOM, memory-ceiling, scenario, or CDS issues were detected.\n'
  fi
  printf '\nBaseline uses the original Dockerfile with no non-root user or JVM memory flags. The first-second CDS log is cds-first-second.log; full class-load output is cds-class-load.log.\n'
} >> "$output_dir/results.md"
cat "$output_dir/results.md" >> "$summary_file"

if (( failures != 0 )); then
  echo "Measurement finished with one or more errors; inspect results.md, results.json, and the logs artifact." >&2
  exit 1
fi
echo "Measurements and diagnostic artifacts saved in $output_dir."
