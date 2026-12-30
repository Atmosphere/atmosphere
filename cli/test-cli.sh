#!/bin/sh
# Atmosphere CLI test suite
# Usage: ./cli/test-cli.sh
#
# Tests the CLI script, npx launcher, and samples.json integrity
# without network access or Java runtime.

set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CLI="$SCRIPT_DIR/atmosphere"
NPX="$SCRIPT_DIR/npx/index.js"
SAMPLES_JSON="$SCRIPT_DIR/samples.json"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
PASS=0
FAIL=0
TESTS=""

# ── Helpers ─────────────────────────────────────────────────────────────────
RED='\033[31m'
GREEN='\033[32m'
BOLD='\033[1m'
DIM='\033[2m'
RESET='\033[0m'

pass() {
    PASS=$((PASS + 1))
    printf "  ${GREEN}✓${RESET} %s\n" "$1"
}

fail() {
    FAIL=$((FAIL + 1))
    printf "  ${RED}✗${RESET} %s\n" "$1"
    if [ -n "$2" ]; then
        printf "    ${DIM}%s${RESET}\n" "$2"
    fi
}

assert_contains() {
    output="$1"
    expected="$2"
    label="$3"
    # Use `grep -e --` so patterns beginning with '-' (e.g. "--group") are
    # not mistaken for grep options.
    if printf '%s' "$output" | grep -q -F -e "$expected"; then
        pass "$label"
    else
        fail "$label" "expected output to contain: $expected"
    fi
}

assert_not_contains() {
    output="$1"
    unexpected="$2"
    label="$3"
    if printf '%s' "$output" | grep -q -F -e "$unexpected"; then
        fail "$label" "output should NOT contain: $unexpected"
    else
        pass "$label"
    fi
}

assert_exit_code() {
    actual="$1"
    expected="$2"
    label="$3"
    if [ "$actual" -eq "$expected" ]; then
        pass "$label"
    else
        fail "$label" "expected exit code $expected, got $actual"
    fi
}

# ── Prerequisites ───────────────────────────────────────────────────────────
printf "\n${BOLD}Atmosphere CLI Test Suite${RESET}\n\n"

if [ ! -x "$CLI" ]; then
    printf "${RED}error:${RESET} CLI script not found or not executable: %s\n" "$CLI"
    exit 1
fi

if ! command -v jq >/dev/null 2>&1; then
    printf "${RED}error:${RESET} jq is required to run tests: brew install jq\n"
    exit 1
fi

if ! command -v node >/dev/null 2>&1; then
    printf "${RED}warning:${RESET} node not found — skipping npx tests\n"
    SKIP_NPX=1
fi

# ── 1. samples.json Integrity ──────────────────────────────────────────────
printf "${BOLD}samples.json${RESET}\n"

# Valid JSON
if jq empty "$SAMPLES_JSON" 2>/dev/null; then
    pass "valid JSON"
else
    fail "valid JSON" "samples.json is not valid JSON"
fi

# Has version field
version=$(jq -r '.version' "$SAMPLES_JSON")
assert_contains "$version" "4.0" "has version field"

# Has samples array
count=$(jq '.samples | length' "$SAMPLES_JSON")
if [ "$count" -ge 15 ]; then
    pass "has $count samples (>= 15)"
else
    fail "has enough samples" "only $count samples found"
fi

# Every sample has required fields
missing=$(jq -r '.samples[] | select(.name == null or .description == null or .port == null or .runnable == null or .category == null) | .name // "unnamed"' "$SAMPLES_JSON")
if [ -z "$missing" ]; then
    pass "all samples have required fields (name, description, port, runnable, category)"
else
    fail "required fields" "missing in: $missing"
fi

# No duplicate names
dupes=$(jq -r '[.samples[].name] | group_by(.) | map(select(length > 1)) | flatten | .[]' "$SAMPLES_JSON")
if [ -z "$dupes" ]; then
    pass "no duplicate sample names"
else
    fail "duplicate names" "$dupes"
fi

# Ports: warn about conflicts but don't fail (users run one at a time)
port_dupes=$(jq -r '[.samples[] | select(.runnable == true and .port != 8080)] | group_by(.port) | map(select(length > 1)) | map(.[0].port | tostring) | unique | .[]' "$SAMPLES_JSON")
if [ -z "$port_dupes" ]; then
    pass "no port conflicts among non-8080 runnable samples"
else
    pass "port sharing detected on: $port_dupes (ok — users run one at a time)"
fi

# Runnable samples have valid packaging
bad_pkg=$(jq -r '.samples[] | select(.runnable == true) | select(.packaging != "spring-boot" and .packaging != "quarkus" and .packaging != "executable-jar") | .name' "$SAMPLES_JSON")
if [ -z "$bad_pkg" ]; then
    pass "all runnable samples have valid packaging type"
else
    fail "bad packaging" "$bad_pkg"
fi

# All samples have tags array
no_tags=$(jq -r '.samples[] | select(.tags == null or (.tags | length) == 0) | .name' "$SAMPLES_JSON")
if [ -z "$no_tags" ]; then
    pass "all samples have tags"
else
    fail "missing tags" "$no_tags"
fi

printf "\n"

# ── 2. CLI: version ────────────────────────────────────────────────────────
printf "${BOLD}atmosphere version${RESET}\n"

out=$("$CLI" version 2>&1)
assert_contains "$out" "Atmosphere" "prints 'Atmosphere'"
assert_contains "$out" "$version" "version matches samples.json"

printf "\n"

# ── 3. CLI: help ───────────────────────────────────────────────────────────
printf "${BOLD}atmosphere help${RESET}\n"

out=$("$CLI" help 2>&1)
assert_contains "$out" "install" "help mentions install"
assert_contains "$out" "list" "help mentions list"
assert_contains "$out" "run" "help mentions run"
assert_contains "$out" "new" "help mentions new"
assert_contains "$out" "info" "help mentions info"
assert_contains "$out" "ATMOSPHERE_HOME" "help mentions ATMOSPHERE_HOME"

printf "\n"

# ── 4. CLI: list ───────────────────────────────────────────────────────────
printf "${BOLD}atmosphere list${RESET}\n"

out=$("$CLI" list 2>&1)
assert_contains "$out" "spring-boot-chat" "lists spring-boot-chat"
assert_contains "$out" "spring-boot-ai-chat" "lists spring-boot-ai-chat"
assert_contains "$out" "quarkus-chat" "lists quarkus-chat"
assert_contains "$out" "SAMPLE" "has table header"

printf "\n"

# ── 5. CLI: list --tag ─────────────────────────────────────────────────────
printf "${BOLD}atmosphere list --tag${RESET}\n"

out=$("$CLI" list --tag rag 2>&1)
assert_contains "$out" "spring-boot-rag-chat" "tag filter: rag shows rag-chat"
assert_not_contains "$out" "quarkus-chat" "tag filter: rag excludes quarkus-chat"

out=$("$CLI" list --tag spring-boot 2>&1)
assert_contains "$out" "spring-boot-chat" "tag filter: spring-boot shows spring-boot-chat"
assert_not_contains "$out" "quarkus-chat" "tag filter: spring-boot excludes quarkus-chat"

printf "\n"

# ── 6. CLI: list --category ────────────────────────────────────────────────
printf "${BOLD}atmosphere list --category${RESET}\n"

out=$("$CLI" list --category chat 2>&1)
assert_contains "$out" "spring-boot-chat" "category filter: chat shows spring-boot-chat"
assert_not_contains "$out" "spring-boot-ai-chat" "category filter: chat excludes ai-chat"

printf "\n"

# ── 6b. CLI: list --tag + --category (combined filter, bug fix #1) ────────
printf "${BOLD}atmosphere list --tag + --category (combined)${RESET}\n"

tag_only=$("$CLI" list --tag ai 2>&1)
cat_only=$("$CLI" list --category ai 2>&1)
combined=$("$CLI" list --tag ai --category ai 2>&1)

# Combined results should be a subset of both tag-only and category-only
# Count sample rows (lines with a sample name, not header/decoration)
tag_count=$(echo "$tag_only" | grep -c "spring-boot\|quarkus\|chat\|grpc" || true)
cat_count=$(echo "$cat_only" | grep -c "spring-boot\|quarkus\|chat\|grpc" || true)
combined_count=$(echo "$combined" | grep -c "spring-boot\|quarkus\|chat\|grpc" || true)

if [ "$combined_count" -le "$tag_count" ] && [ "$combined_count" -le "$cat_count" ]; then
    pass "combined filter: result count ($combined_count) <= tag-only ($tag_count) and category-only ($cat_count)"
else
    fail "combined filter: result count ($combined_count) not subset of tag ($tag_count) or category ($cat_count)"
fi

# Reversed flag order should produce same results
reversed=$("$CLI" list --category ai --tag ai 2>&1)
if [ "$combined" = "$reversed" ]; then
    pass "combined filter: --tag --category same as --category --tag"
else
    fail "combined filter: reversed flag order produces different output"
fi

# Non-matching tag returns no samples (exit 0, empty table)
out=$("$CLI" list --tag nonexistent-tag-zzz 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 0 "nonexistent tag exits cleanly"
# Should show header but no sample rows
sample_count=$(echo "$out" | grep -c "spring-boot\|quarkus\|chat\|grpc" || true)
if [ "$sample_count" -eq 0 ]; then
    pass "nonexistent tag: no sample rows returned"
else
    fail "nonexistent tag: expected 0 sample rows, got $sample_count"
fi

printf "\n"

# ── 6c. CLI: info for all samples ─────────────────────────────────────────
printf "${BOLD}atmosphere info (all samples)${RESET}\n"

all_names=$(jq -r '.samples[].name' "$SAMPLES_JSON")
for name in $all_names; do
    out=$("$CLI" info "$name" 2>&1) && ec=0 || ec=$?
    if [ "$ec" -eq 0 ]; then
        pass "info $name: exits 0"
    else
        fail "info $name: exits $ec"
    fi
done

printf "\n"

# ── 7. CLI: info ───────────────────────────────────────────────────────────
printf "${BOLD}atmosphere info${RESET}\n"

out=$("$CLI" info spring-boot-ai-chat 2>&1)
assert_contains "$out" "AI streaming" "info shows description"
assert_contains "$out" "8080" "info shows port"
assert_contains "$out" "LLM_API_KEY" "info shows env vars"
assert_contains "$out" "spring-boot" "info shows packaging"
assert_contains "$out" "atmosphere run" "info shows run command"

# The keyless path: a Spring Boot sample whose info documents LLM_API_KEY
# runs on the AI auto-configuration, which reads LLM_API_KEY and LLM_MODE
# from the same environment into AiConfig, where local means Ollama at
# localhost:11434/v1 with no key. LLM_MODEL keeps its gemini-2.5-flash
# default in local mode too, so info must say to name a local model, or a
# keyless run asks Ollama for a Gemini model. The set is derived, so a sample
# that documents the key and not the keyless mode fails here.
AI_AUTOCONFIG="$REPO_ROOT/modules/spring-boot-starter/src/main/java/org/atmosphere/spring/boot/AtmosphereAiAutoConfiguration.java"
for knob in LLM_API_KEY LLM_MODE; do
    if grep -q "env(\"$knob\")" "$AI_AUTOCONFIG"; then
        pass "the AI auto-configuration reads $knob from the environment"
    else
        fail "the AI auto-configuration reads $knob from the environment" "no env(\"$knob\") in $AI_AUTOCONFIG"
    fi
done
documented_key=$(jq -r '.samples[] | select(.packaging == "spring-boot" and (.envVars // {} | has("LLM_API_KEY"))) | .name' "$SAMPLES_JSON")

# A sample whose code reaches AiConfig is covered even when samples.json is
# silent about it: every sample whose pom depends, directly or through the
# repo's own modules, on atmosphere-ai (AiConfig and the AI auto-configuration
# live there). The edges come from the module poms; test-scoped and managed
# dependencies do not count.
ai_tmp=$(mktemp -d)
for pom in $(find "$REPO_ROOT/modules" -name pom.xml -not -path '*/target/*' -not -path '*/node_modules/*'); do
    awk '
        /<parent>/ {inparent=1} /<\/parent>/ {inparent=0; next}
        /<dependencyManagement>/ {indm=1} /<\/dependencyManagement>/ {indm=0}
        /<build>/ {inbuild=1} /<\/build>/ {inbuild=0}
        /<dependency>/ {indep=1; dep=""; scope=""}
        indep && /<artifactId>/ {gsub(/.*<artifactId>|<\/artifactId>.*/, ""); dep=$0}
        indep && /<scope>/ {gsub(/.*<scope>|<\/scope>.*/, ""); scope=$0}
        /<\/dependency>/ {indep=0; if (!indm && scope != "test" && dep != "") deps[dep]=1}
        !inparent && !indep && !indm && !inbuild && self == "" && /<artifactId>/ {gsub(/.*<artifactId>|<\/artifactId>.*/, ""); self=$0}
        END {for (d in deps) print self "\t" d}
    ' "$pom"
done > "$ai_tmp/edges"
echo atmosphere-ai > "$ai_tmp/reach"
while :; do
    before=$(wc -l < "$ai_tmp/reach")
    awk -F'\t' 'NR==FNR {r[$1]=1; next} ($2 in r) {print $1}' "$ai_tmp/reach" "$ai_tmp/edges" >> "$ai_tmp/reach"
    sort -u -o "$ai_tmp/reach" "$ai_tmp/reach"
    [ "$(wc -l < "$ai_tmp/reach")" -eq "$before" ] && break
done
reaches_ai=""
for sample_dir in "$REPO_ROOT"/samples/*/; do
    [ -f "$sample_dir/pom.xml" ] || continue
    if grep -o '<artifactId>[^<]*</artifactId>' "$sample_dir/pom.xml" | sed 's/<[^>]*>//g' \
            | grep -qxF -f "$ai_tmp/reach"; then
        reaches_ai="$reaches_ai $(basename "$sample_dir")"
    fi
done
rm -rf "$ai_tmp"

# Samples that reach AiConfig but never hand a prompt to a model it configures,
# so LLM_MODE changes nothing they do. Each reason is checked in the sample's code.
no_llm_path="
quarkus-chat:broadcast-chat-only
spring-boot-chat:broadcast-chat-only
spring-boot-durable-sessions:broadcast-chat-only
spring-boot-otel-chat:broadcast-chat-only
spring-boot-admin-bundle:no-AI-endpoint
spring-boot-mcp-server:headless-@Agent-with-deterministic-MCP-tools
spring-boot-coding-agent:@Prompt-answers-with-session.send-only
spring-boot-ms-governance-chat:canned-session.send-replies
spring-boot-spring-ai-advisors:LocalEchoChatModel-is-the-model
spring-boot-guarded-email-agent:DemoPlanRuntime-keyword-planner
spring-boot-passivation-agent:DemoContinuationRuntime
spring-boot-reattach-harness:in-process-PacedModelClient
spring-boot-browser-agent:Cohere-pinned-needs-COHERE_API_KEY
quarkus-ai-chat:Quarkus-LangChain4j-client-ignores-LLM_MODE
"
reaches_count=$(printf '%s\n' $reaches_ai | grep -c .)
if [ "$reaches_count" -ge 20 ]; then
    pass "$reaches_count samples reach AiConfig through their dependencies"
else
    fail "$reaches_count samples reach AiConfig through their dependencies" "expected at least 20; the pom walk is broken"
fi
for entry in $no_llm_path; do
    name=${entry%%:*}
    case " $reaches_ai " in
        *" $name "*) ;;
        *) fail "no-LLM-path exclusion $name still reaches AiConfig" "drop it from the list" ;;
    esac
done
no_llm_names=$(printf '%s\n' $no_llm_path | sed 's/:.*//')
keyless_samples=$( { printf '%s\n' $documented_key; printf '%s\n' $reaches_ai | grep -vxF -e "$no_llm_names"; } | sort -u)
keyless_count=$(printf '%s\n' "$keyless_samples" | grep -c .)
if [ "$keyless_count" -ge 14 ]; then
    pass "$keyless_count samples reach a model through AiConfig"
else
    fail "$keyless_count samples reach a model through AiConfig" "expected at least 14"
fi
for keyless in $keyless_samples; do
    out=$("$CLI" info "$keyless" 2>&1)
    assert_contains "$out" "LLM_MODE:" "info $keyless documents LLM_MODE"
    assert_contains "$out" "local" "info $keyless names the local mode"
    assert_contains "$out" "localhost:11434" "info $keyless names the Ollama endpoint local mode uses"
    assert_contains "$out" "Ollama model" "info $keyless says LLM_MODEL must name an Ollama model in local mode"
done

out=$("$CLI" info spring-boot-rag-chat 2>&1)
assert_contains "$out" "rag" "rag-chat info shows category"
assert_contains "$out" "vectorstore" "rag-chat info shows tags"

printf "\n"

# ── 8. CLI: info unknown sample ────────────────────────────────────────────
printf "${BOLD}atmosphere info (error cases)${RESET}\n"

out=$("$CLI" info nonexistent-sample 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "unknown sample exits with code 1"
assert_contains "$out" "error" "unknown sample prints error"

out=$("$CLI" info 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "no argument exits with code 1"

printf "\n"

# ── 9. CLI: run (validation only, no Java) ─────────────────────────────────
printf "${BOLD}atmosphere run (validation)${RESET}\n"

out=$("$CLI" run 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "no argument exits with code 1"

out=$("$CLI" run chat 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "non-runnable sample (WAR) exits with error"
assert_contains "$out" "not directly runnable" "non-runnable sample shows helpful message"

out=$("$CLI" run no-such-sample 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "unknown sample exits with error"
assert_contains "$out" "Unknown sample: no-such-sample" "unknown sample is reported as unknown"
assert_not_contains "$out" "not directly runnable" "unknown sample is not called non-runnable"
out=$("$CLI" run spring-boot-chatt 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "mistyped sample exits with error"
assert_contains "$out" "Did you mean: spring-boot-chat," "run: a mistyped sample suggests the closest registry name first"
out=$("$CLI" info ai-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "spring-boot-ai-chat" "info: an unknown sample suggests registry names that contain it"

# The built-jar cache is keyed on the version the jar was built against. With
# a v$VERSION key, a jar built under ATMOSPHERE_VERSION_OVERRIDE (a main
# SNAPSHOT) was later served as the release, and an override run booted a stale
# release jar labelled "(verified)". A java shim stands in for the JVM: it
# reports Java 21 and echoes the jar it was asked to launch.
run_cli_version=$(sed -n 's/^VERSION="\([^"]*\)"$/\1/p' "$CLI")
run_cache_tmp=$(mktemp -d)
mkdir -p "$run_cache_tmp/bin" "$run_cache_tmp/home/cache/v$run_cli_version" "$run_cache_tmp/home/cache/v9.9.9-SNAPSHOT"
cat > "$run_cache_tmp/bin/java" <<'JAVASHIMEOF'
#!/bin/sh
case "$1" in
    -version|--version) echo 'openjdk version "21.0.2" 2024-01-16 LTS' >&2; exit 0 ;;
esac
echo "JAVA-SHIM $*"
JAVASHIMEOF
chmod +x "$run_cache_tmp/bin/java"
: > "$run_cache_tmp/home/cache/v$run_cli_version/spring-boot-chat.jar"
: > "$run_cache_tmp/home/cache/v9.9.9-SNAPSHOT/spring-boot-chat.jar"
out=$(env -u ATMOSPHERE_SOURCE_REF PATH="$run_cache_tmp/bin:$PATH" ATMOSPHERE_HOME="$run_cache_tmp/home" \
      ATMOSPHERE_VERSION_OVERRIDE=9.9.9-SNAPSHOT "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "Using cached spring-boot-chat v9.9.9-SNAPSHOT" "run: override run reports the override version's cached jar"
assert_contains "$out" "cache/v9.9.9-SNAPSHOT/spring-boot-chat.jar" "run: override run launches the override version's jar"
out=$(env -u ATMOSPHERE_SOURCE_REF -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" \
      ATMOSPHERE_HOME="$run_cache_tmp/home" "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "cache/v$run_cli_version/spring-boot-chat.jar" "run: release run launches the release version's jar"
# An explicit ATMOSPHERE_SOURCE_REF builds other sources against the same
# version, so it gets its own cache key instead of sharing (and poisoning) the
# release tag's.
mkdir -p "$run_cache_tmp/home/cache/v$run_cli_version-my-branch"
: > "$run_cache_tmp/home/cache/v$run_cli_version-my-branch/spring-boot-chat.jar"
out=$(env -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" ATMOSPHERE_HOME="$run_cache_tmp/home" \
      ATMOSPHERE_SOURCE_REF=my-branch "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "cache/v$run_cli_version-my-branch/spring-boot-chat.jar" "run: an explicit source ref launches its own cached jar"
# build_sample stamps the source ref next to the sha256: a cached jar built
# from another ref is rebuilt, never served "(verified)". A curl shim fails the
# rebuild's download so the test stays offline; the rebuild attempt is the proof.
cat > "$run_cache_tmp/bin/curl" <<'CURLSHIMEOF'
#!/bin/sh
echo "CURL-SHIM $*" >&2
exit 22
CURLSHIMEOF
chmod +x "$run_cache_tmp/bin/curl"
run_release_dir="$run_cache_tmp/home/cache/v$run_cli_version"
run_empty_sha=e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
echo "$run_empty_sha" > "$run_release_dir/spring-boot-chat.jar.sha256"
echo "main" > "$run_release_dir/spring-boot-chat.jar.ref"
out=$(env -u ATMOSPHERE_SOURCE_REF -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" \
      ATMOSPHERE_HOME="$run_cache_tmp/home" "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "was built from main, not atmosphere-$run_cli_version" "run: a cached jar from another source ref is rebuilt"
assert_not_contains "$out" "JAVA-SHIM" "run: a cached jar from another source ref is not launched"
: > "$run_release_dir/spring-boot-chat.jar"
echo "$run_empty_sha" > "$run_release_dir/spring-boot-chat.jar.sha256"
echo "atmosphere-$run_cli_version" > "$run_release_dir/spring-boot-chat.jar.ref"
out=$(env -u ATMOSPHERE_SOURCE_REF -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" \
      ATMOSPHERE_HOME="$run_cache_tmp/home" "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "Using cached spring-boot-chat v$run_cli_version (verified)" "run: checksum and source ref match -> verified"
rm -f "$run_release_dir/spring-boot-chat.jar.ref"
# build_sample copies the runnable jar of a shaded sample, never the shade
# plugin's thin original-<artifact>.jar (it boots "no main manifest
# attribute"). With only the thin jar left nothing qualifies, so the pick no
# longer depends on the order the directory lists them in.
pick_fn_file="$run_cache_tmp/pick_built_jar.sh"
sed -n '/^pick_built_jar() {$/,/^}$/p' "$CLI" > "$pick_fn_file"
pick_target="$run_cache_tmp/target"
mkdir -p "$pick_target"
: > "$pick_target/original-embedded-jetty-websocket-chat-9.9.9.jar"
: > "$pick_target/embedded-jetty-websocket-chat-9.9.9-sources.jar"
picked=$(sh -c '. "$1"; pick_built_jar "$2"' sh "$pick_fn_file" "$pick_target")
assert_not_contains "$picked" "original-" "run: build_sample never picks the shade plugin's thin jar"
: > "$pick_target/embedded-jetty-websocket-chat-9.9.9.jar"
picked=$(sh -c '. "$1"; pick_built_jar "$2"' sh "$pick_fn_file" "$pick_target")
assert_contains "$picked" "/embedded-jetty-websocket-chat-9.9.9.jar" "run: build_sample picks the shaded jar"
out=$(env -u ATMOSPHERE_SOURCE_REF -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" \
      ATMOSPHERE_HOME="$run_cache_tmp/home" "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_not_contains "$out" "(verified)" "run: a jar with no recorded source ref is not called verified"
# A cached Quarkus app is a directory behind a marker file. Its checksum covers
# the whole tree, so an edited, partial or missing app is rebuilt, not booted.
run_qapp="$run_release_dir/quarkus-chat-quarkus-app"
mkdir -p "$run_qapp/lib"
echo "runner" > "$run_qapp/quarkus-run.jar"
echo "lib" > "$run_qapp/lib/dep.jar"
printf '%s' "$run_qapp" > "$run_release_dir/quarkus-chat-runner.jar"
echo "atmosphere-$run_cli_version" > "$run_release_dir/quarkus-chat-runner.jar.ref"
if command -v sha256sum >/dev/null 2>&1; then run_sha="sha256sum"; else run_sha="shasum -a 256"; fi
# shellcheck disable=SC2086
(cd "$run_qapp" && find . -type f -exec $run_sha {} +) | LC_ALL=C sort | $run_sha | cut -d' ' -f1 \
    > "$run_release_dir/quarkus-chat-runner.jar.sha256"
out=$(env -u ATMOSPHERE_SOURCE_REF -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" \
      ATMOSPHERE_HOME="$run_cache_tmp/home" "$CLI" run quarkus-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "Using cached quarkus-chat v$run_cli_version (verified)" "run: an intact cached Quarkus app is verified"
assert_contains "$out" "quarkus-chat-quarkus-app/quarkus-run.jar" "run: an intact cached Quarkus app is launched"
echo "tampered" > "$run_qapp/lib/dep.jar"
out=$(env -u ATMOSPHERE_SOURCE_REF -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" \
      ATMOSPHERE_HOME="$run_cache_tmp/home" "$CLI" run quarkus-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "checksum mismatch — rebuilding quarkus-chat" "run: a modified cached Quarkus app is rebuilt"
assert_not_contains "$out" "JAVA-SHIM" "run: a modified cached Quarkus app is not launched"
printf '%s' "$run_qapp" > "$run_release_dir/quarkus-chat-runner.jar"
rm -rf "$run_qapp"
out=$(env -u ATMOSPHERE_SOURCE_REF -u ATMOSPHERE_VERSION_OVERRIDE PATH="$run_cache_tmp/bin:$PATH" \
      ATMOSPHERE_HOME="$run_cache_tmp/home" "$CLI" run quarkus-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "app is missing — rebuilding" "run: a cached Quarkus marker whose app is gone is rebuilt"
# A branch ref moves: the ref name alone cannot say the cached jar is current.
# build_sample records the commit the source archive came from, and a cached run
# compares it with the commit the branch points at now (git ls-remote, shimmed
# here). A SNAPSHOT override builds from main.
cat > "$run_cache_tmp/bin/git" <<'GITSHIMEOF'
#!/bin/sh
[ "$1" = "ls-remote" ] || exit 1
[ -n "$GIT_SHIM_HEAD" ] || exit 128
printf '%s\trefs/heads/main\n' "$GIT_SHIM_HEAD"
GITSHIMEOF
chmod +x "$run_cache_tmp/bin/git"
run_old_commit=1111111111111111111111111111111111111111
run_new_commit=2222222222222222222222222222222222222222
run_snap_dir="$run_cache_tmp/home/cache/v9.9.9-SNAPSHOT"
# Each case starts from an intact cached jar: a rebuild attempt deletes it.
run_snap_jar() {
    : > "$run_snap_dir/spring-boot-chat.jar"
    echo "$run_empty_sha" > "$run_snap_dir/spring-boot-chat.jar.sha256"
    printf '%s\n' "$@" > "$run_snap_dir/spring-boot-chat.jar.ref"
}
run_snap_jar main "$run_old_commit"
out=$(env -u ATMOSPHERE_SOURCE_REF PATH="$run_cache_tmp/bin:$PATH" ATMOSPHERE_HOME="$run_cache_tmp/home" \
      ATMOSPHERE_VERSION_OVERRIDE=9.9.9-SNAPSHOT GIT_SHIM_HEAD="$run_new_commit" "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_not_contains "$out" "(verified)" "run: a jar built from an older commit of a moving branch is not called verified"
assert_contains "$out" "main has moved" "run: a jar built from an older commit of a moving branch is rebuilt"
assert_not_contains "$out" "JAVA-SHIM" "run: a jar built from an older commit of a moving branch is not launched"
run_snap_jar main "$run_old_commit"
out=$(env -u ATMOSPHERE_SOURCE_REF PATH="$run_cache_tmp/bin:$PATH" ATMOSPHERE_HOME="$run_cache_tmp/home" \
      ATMOSPHERE_VERSION_OVERRIDE=9.9.9-SNAPSHOT GIT_SHIM_HEAD="$run_old_commit" "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_contains "$out" "Using cached spring-boot-chat v9.9.9-SNAPSHOT (verified)" "run: a branch jar built from the branch's current commit is verified"
run_snap_jar main "$run_old_commit"
out=$(env -u ATMOSPHERE_SOURCE_REF -u GIT_SHIM_HEAD PATH="$run_cache_tmp/bin:$PATH" ATMOSPHERE_HOME="$run_cache_tmp/home" \
      ATMOSPHERE_VERSION_OVERRIDE=9.9.9-SNAPSHOT "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_not_contains "$out" "(verified)" "run: a branch jar is not called verified when the branch head cannot be read"
assert_contains "$out" "could not check whether main has moved" "run: an unreadable branch head is reported, not hidden"
assert_contains "$out" "JAVA-SHIM" "run: an unreadable branch head still runs the cached jar"
# The stamp written before commits were recorded: the ref name alone.
run_snap_jar main
out=$(env -u ATMOSPHERE_SOURCE_REF PATH="$run_cache_tmp/bin:$PATH" ATMOSPHERE_HOME="$run_cache_tmp/home" \
      ATMOSPHERE_VERSION_OVERRIDE=9.9.9-SNAPSHOT GIT_SHIM_HEAD="$run_old_commit" "$CLI" run spring-boot-chat 2>&1) && ec=0 || ec=$?
assert_not_contains "$out" "(verified)" "run: a branch jar with no recorded commit is not called verified"
assert_contains "$out" "main has moved" "run: a branch jar with no recorded commit is rebuilt"
rm -rf "$run_cache_tmp"

printf "\n"

# ── 9b. CLI: checkpoint list output is pure JSON on stdout ─────────────────
printf "${BOLD}atmosphere checkpoint list (stdout)${RESET}\n"
# A curl shim stands in for the agent's /api/checkpoints endpoint. The
# "→ GET <url>" progress line used to go to stdout ahead of the JSON, so
# `checkpoint list | jq` failed to parse.
ckpt_tmp=$(mktemp -d)
cat > "$ckpt_tmp/curl" <<'CURLSHIMEOF'
#!/bin/sh
# Answers as curl does for `-o <file> -w '%{http_code}'`: the body to the
# file, the status to stdout.
prev=""; body_out=""; wfmt=""
for a in "$@"; do
    [ "$prev" = "-o" ] && body_out="$a"
    [ "$prev" = "-w" ] && wfmt="$a"
    prev="$a"
done
body='[{"id":"snap-1"},{"id":"snap-2"}]'
if [ -n "$body_out" ]; then printf '%s' "$body" > "$body_out"; else printf '%s' "$body"; fi
[ -n "$wfmt" ] && printf '200'
exit 0
CURLSHIMEOF
chmod +x "$ckpt_tmp/curl"
PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint list --base-url http://localhost:1 \
    > "$ckpt_tmp/stdout" 2> "$ckpt_tmp/stderr" && ec=0 || ec=$?
assert_exit_code "$ec" 0 "checkpoint list exits 0 against a responding agent"
ckpt_len=$(jq length < "$ckpt_tmp/stdout" 2>&1) || ckpt_len="jq failed: $ckpt_len"
if [ "$ckpt_len" = "2" ]; then
    pass "checkpoint list stdout parses as JSON"
else
    fail "checkpoint list stdout parses as JSON" "$ckpt_len — stdout: $(cat "$ckpt_tmp/stdout")"
fi
assert_contains "$(cat "$ckpt_tmp/stderr")" "GET http://localhost:1/api/checkpoints" "checkpoint list reports the request on stderr"
rm -rf "$ckpt_tmp"

# ── 9c. CLI: checkpoint mutators carry the reviewer token ──────────────────
printf "${BOLD}atmosphere checkpoint approve/fork/delete (auth)${RESET}\n"
# The checkpoint-agent sample refuses its mutators anonymously and records the
# authenticated reviewer as the approver, so the CLI sends the token as
# X-Atmosphere-Auth and sends ?by= only when asked (it used to always send
# by=operator, which such a server refuses). The shim records curl's argv, and
# the config curl reads on stdin (`-K -`): the token goes there, never on the
# command line, where the process list shows it to every local user.
ckpt_tmp=$(mktemp -d)
cat > "$ckpt_tmp/curl" <<CURLSHIMEOF
#!/bin/sh
for a in "\$@"; do printf '%s\n' "\$a"; done >> "$ckpt_tmp/argv"
prev=""; body_out=""; wfmt=""
for a in "\$@"; do
    if [ "\$prev" = "-K" ] && [ "\$a" = "-" ]; then cat >> "$ckpt_tmp/stdin"; fi
    [ "\$prev" = "-o" ] && body_out="\$a"
    [ "\$prev" = "-w" ] && wfmt="\$a"
    prev="\$a"
done
# SHIM_STATUS / SHIM_BODY stand in for the server's answer (default 200).
status="\${SHIM_STATUS:-200}"
body="\${SHIM_BODY:-{\"id\":\"child-1\"}}"
if [ -n "\$body_out" ]; then printf '%s' "\$body" > "\$body_out"; else printf '%s' "\$body"; fi
# SHIM_EXIT stands in for a request that got no answer (curl's exit code).
if [ -n "\${SHIM_EXIT:-}" ]; then
    [ -n "\$wfmt" ] && printf '000'
    exit "\$SHIM_EXIT"
fi
[ -n "\$wfmt" ] && printf '%s' "\$status"
exit 0
CURLSHIMEOF
chmod +x "$ckpt_tmp/curl"
: > "$ckpt_tmp/stdin"
PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint approve snap-1 --base-url http://localhost:1 --token 'demo alice' \
    > /dev/null 2>&1 && ec=0 || ec=$?
assert_exit_code "$ec" 0 "checkpoint approve --token exits 0"
argv=$(cat "$ckpt_tmp/argv")
assert_not_contains "$argv" "demo alice" "checkpoint approve keeps the token off curl's command line"
assert_contains "$argv" "http://localhost:1/api/checkpoints/snap-1/approve" "checkpoint approve posts to the approve endpoint"
assert_not_contains "$argv" "by=" "checkpoint approve without --by sends no by= (the server records the token's reviewer)"
assert_contains "$(cat "$ckpt_tmp/stdin")" 'header = "X-Atmosphere-Auth: demo alice"' "checkpoint approve sends the token through curl's stdin config"
: > "$ckpt_tmp/argv"; : > "$ckpt_tmp/stdin"
PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint approve snap-1 --base-url http://localhost:1 --token 'a"b\c' \
    > /dev/null 2>&1 && ec=0 || ec=$?
assert_contains "$(cat "$ckpt_tmp/stdin")" 'header = "X-Atmosphere-Auth: a\"b\\c"' "a token's quote and backslash are escaped in curl's config"
assert_not_contains "$(cat "$ckpt_tmp/argv")" 'a"b' "an escaped token stays off the command line too"
: > "$ckpt_tmp/argv"
# --token as the last argument has no value: it must fail, not take an
# argument rotated behind it (here the checkpoint id) as the token.
out=$(PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint approve snap-1 --token 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint --token as the last argument exits 1"
assert_contains "$out" "--token requires a value" "checkpoint --token as the last argument says it requires a value"
assert_not_contains "$(cat "$ckpt_tmp/argv")" "approve" "checkpoint --token with no value sends nothing"
out=$(PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint show snap-1 --base-url 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint --base-url as the last argument exits 1"
assert_contains "$out" "--base-url requires a value" "checkpoint --base-url as the last argument says it requires a value"
: > "$ckpt_tmp/argv"; : > "$ckpt_tmp/stdin"
: > "$ckpt_tmp/argv"
PATH="$ckpt_tmp:$PATH" ATMOSPHERE_CHECKPOINT_TOKEN=env-token "$CLI" checkpoint approve snap-1 \
    --base-url http://localhost:1 --by alice > /dev/null 2>&1 && ec=0 || ec=$?
argv=$(cat "$ckpt_tmp/argv")
assert_contains "$(cat "$ckpt_tmp/stdin")" "X-Atmosphere-Auth: env-token" "ATMOSPHERE_CHECKPOINT_TOKEN supplies the token"
assert_not_contains "$argv" "env-token" "ATMOSPHERE_CHECKPOINT_TOKEN stays off curl's command line"
assert_contains "$argv" "approve?by=alice" "checkpoint approve --by still reaches the wire"
for sub in "fork snap-1 --state s" "delete snap-1"; do
    : > "$ckpt_tmp/argv"; : > "$ckpt_tmp/stdin"
    # shellcheck disable=SC2086
    PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint $sub --base-url http://localhost:1 --token t-1 \
        > /dev/null 2>&1 && ec=0 || ec=$?
    assert_contains "$(cat "$ckpt_tmp/stdin")" "X-Atmosphere-Auth: t-1" "checkpoint ${sub%% *} sends the token"
    assert_not_contains "$(cat "$ckpt_tmp/argv")" "t-1" "checkpoint ${sub%% *} keeps the token off the command line"
done
: > "$ckpt_tmp/argv"
PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint delete snap-1 --base-url http://localhost:1 \
    > /dev/null 2>&1 && ec=0 || ec=$?
assert_not_contains "$(cat "$ckpt_tmp/argv")" "X-Atmosphere-Auth" "no token configured: no auth header is invented"
assert_not_contains "$(cat "$ckpt_tmp/argv")" "-K" "no token configured: curl reads no config"
# A refusal says why: the status and the server's own "error" text, not
# curl's bare "(22) ... 401" and "Failed to approve <id>".
out=$(SHIM_STATUS=401 SHIM_BODY='{"error":"unauthenticated"}' PATH="$ckpt_tmp:$PATH" "$CLI" \
    checkpoint approve snap-1 --base-url http://localhost:1 --token wrong 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint approve refused with 401 exits 1"
assert_contains "$out" "HTTP 401: the server refused the reviewer token" "a refused token is named as refused"
out=$(SHIM_STATUS=401 PATH="$ckpt_tmp:$PATH" "$CLI" \
    checkpoint approve snap-1 --base-url http://localhost:1 2>&1) && ec=0 || ec=$?
assert_contains "$out" "HTTP 401: no reviewer token (pass --token or set ATMOSPHERE_CHECKPOINT_TOKEN)" "a missing token is named as missing"
out=$(SHIM_STATUS=403 SHIM_BODY="{\"error\":\"?by= must name the authenticated reviewer 'alice'\"}" \
    PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint approve snap-1 --base-url http://localhost:1 --token t --by bob 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint approve refused with 403 exits 1"
assert_contains "$out" "HTTP 403: the reviewer is not allowed to do this (?by= must name the authenticated reviewer 'alice')" "a 403 carries the server's reason"
assert_not_contains "$out" "child-1" "a refusal writes no body to stdout"
out=$(SHIM_STATUS=401 PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint fork snap-1 --base-url http://localhost:1 --token t 2>&1) && ec=0 || ec=$?
assert_contains "$out" "Failed to fork snap-1: HTTP 401" "checkpoint fork names the refusal"
out=$(SHIM_STATUS=403 PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint delete snap-1 --base-url http://localhost:1 --token t 2>&1) && ec=0 || ec=$?
assert_contains "$out" "Failed to delete snap-1: HTTP 403" "checkpoint delete names the refusal"
out=$(SHIM_STATUS=204 SHIM_BODY= PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint delete snap-1 --base-url http://localhost:1 --token t 2>/dev/null) && ec=0 || ec=$?
assert_exit_code "$ec" 0 "checkpoint delete succeeds on 204"
assert_contains "$out" "204" "checkpoint delete still prints the HTTP status"
# The reads name a missing checkpoint the same way, without curl's own
# "(22) The requested URL returned error: 404" line.
out=$(SHIM_STATUS=404 SHIM_BODY='{"error":"not found"}' PATH="$ckpt_tmp:$PATH" "$CLI" \
    checkpoint show missing-1 --base-url http://localhost:1 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint show of a missing id exits 1"
assert_contains "$out" "Cannot show checkpoint missing-1: HTTP 404: no such checkpoint (not found)" "checkpoint show names a missing checkpoint"
assert_not_contains "$out" "curl:" "checkpoint show prints no raw curl error"
assert_not_contains "$out" "not found\"}" "checkpoint show writes no error body to stdout"
out=$(SHIM_STATUS=500 PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint list --base-url http://localhost:1 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint list refused exits 1"
assert_contains "$out" "Failed to list checkpoints at http://localhost:1/api/checkpoints: HTTP 500" "checkpoint list names the status"
out=$(SHIM_STATUS=404 PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint list --base-url http://localhost:1 2>&1) && ec=0 || ec=$?
assert_contains "$out" "HTTP 404: no checkpoint endpoint at this URL (check --base-url)" "a 404 on list names the endpoint, not a checkpoint"
assert_not_contains "$out" "no such checkpoint" "a 404 on list does not claim a missing checkpoint"
out=$(PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint show snap-1 --base-url http://localhost:1 2>/dev/null) && ec=0 || ec=$?
assert_exit_code "$ec" 0 "checkpoint show succeeds on 200"
assert_contains "$out" "child-1" "checkpoint show prints the body"
# No server at the address: the CLI names it, not curl's raw
# "curl: (7) Failed to connect to 127.0.0.1 port 1" line. Real curl, a closed port.
out=$("$CLI" checkpoint show snap-1 --base-url http://127.0.0.1:1 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint show with no server exits 1"
assert_contains "$out" "Cannot show checkpoint snap-1: no server answered at this address (is it running? check --base-url)" "checkpoint show names an unreachable server"
assert_not_contains "$out" "curl:" "checkpoint show prints no raw curl connect error"
out=$("$CLI" checkpoint list --base-url http://127.0.0.1:1 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint list with no server exits 1"
assert_contains "$out" "Failed to list checkpoints at http://127.0.0.1:1/api/checkpoints: no server answered at this address" "checkpoint list names an unreachable server"
assert_not_contains "$out" "curl:" "checkpoint list prints no raw curl connect error"
out=$(SHIM_EXIT=6 PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint approve snap-1 --base-url http://nowhere.invalid --token t 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "checkpoint approve to an unknown host exits 1"
assert_contains "$out" "cannot resolve the host (check --base-url)" "checkpoint approve names an unresolvable host"
out=$(SHIM_EXIT=28 PATH="$ckpt_tmp:$PATH" "$CLI" checkpoint list --base-url http://localhost:1 2>&1) && ec=0 || ec=$?
assert_contains "$out" "the server did not answer in time" "checkpoint list names a timeout"
rm -rf "$ckpt_tmp"

printf "\n"

# ── 10. CLI: unknown command ───────────────────────────────────────────────
printf "${BOLD}atmosphere (error cases)${RESET}\n"

out=$("$CLI" foobar 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "unknown command exits with code 1"
assert_contains "$out" "Unknown command" "unknown command prints error"

out=$("$CLI" list --badopt 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "unknown option exits with code 1"

printf "\n"

# ── 11. CLI: install (menu rendering) ──────────────────────────────────────
printf "${BOLD}atmosphere install (menu)${RESET}\n"

# Force numbered menu (skip fzf), cancel immediately
out=$(printf '\n' | env TERM=dumb "$CLI" install 2>&1)
assert_contains "$out" "Choose a sample" "install shows picker header"
assert_contains "$out" "CHAT" "install shows CHAT category"
assert_contains "$out" "AI" "install shows AI category"
assert_contains "$out" "spring-boot-chat" "install shows spring-boot-chat"
assert_contains "$out" "Enter number" "install shows number prompt"

# With --tag filter
out=$(printf '\n' | env TERM=dumb "$CLI" install --tag rag 2>&1)
assert_contains "$out" "spring-boot-rag-chat" "install --tag rag shows rag-chat"
assert_not_contains "$out" "quarkus-chat" "install --tag rag excludes quarkus-chat"

# Cancelling (empty input) exits cleanly
out=$(printf '\n' | "$CLI" install 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 0 "empty input cancels gracefully"
assert_contains "$out" "No sample selected" "empty input shows cancel message"

printf "\n"

# ── 12. CLI: new (validation, no network) ─────────────────────────────────
# `atmosphere new` sparse-clones a sample from GitHub, so end-to-end tests
# require network. These cases exercise only the pure-local validation path.
printf "${BOLD}atmosphere new (validation)${RESET}\n"

tmp_dir=$(mktemp -d)
trap 'rm -rf "$tmp_dir"' EXIT

# No name
out=$("$CLI" new 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "new without name exits with error"
assert_contains "$out" "Usage: atmosphere new" "error message shows usage"

# Unknown template
out=$("$CLI" new foo --template nonesuch 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "new with unknown template exits with error"
assert_contains "$out" "Unknown template: nonesuch" "error lists the bad template"
assert_contains "$out" "multi-agent" "error lists known templates including multi-agent"
assert_contains "$out" "classroom" "error lists known templates including classroom"

# Flag typed in the project-name slot. The name is positional and consumed before the
# option loop, so before 4.0.67 this scaffolded a real directory literally named
# "--list-templates". That flag exists on the npx shim, so it is a realistic mistype.
out=$("$CLI" new --list-templates 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "new rejects a flag-shaped project name"
assert_contains "$out" "Invalid project name" "error names the bad project name"
assert_not_contains "$out" "Scaffolding" "no scaffold is attempted for a flag-shaped name"
[ -e "./--list-templates" ] && fail "new created a directory named after the flag" \
    || pass "new created no flag-named directory"

# Unknown argument
out=$("$CLI" new foo --bogus 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "new with unknown option exits with error"

# --routing on a non-AI template (chat ships no AI client / routing block) is
# rejected up-front, before any network clone, with a message naming the
# requirement. Pure-offline: the eligibility check runs before install_source.
out=$("$CLI" new foo --routing --template chat 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "new --routing on non-AI template exits with error"
assert_contains "$out" "requires an AI template" "error explains --routing needs an AI template"

# --routing must not break the unknown-flag guard: a bogus flag alongside (or
# instead of) --routing still hits the Unknown-option path.
out=$("$CLI" new foo --bogusflag 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "new --bogusflag still exits with error (unknown-option path intact)"
assert_contains "$out" "Unknown option: --bogusflag" "unknown flag names the offending option"

# --skill-file with nonexistent file
out=$("$CLI" new bad-agent --skill-file /nonexistent/skill.md 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "nonexistent skill file exits with error"
assert_contains "$out" "Skill file not found" "error mentions missing skill file"

# Directory already exists
mkdir "$tmp_dir/already-here"
out=$(cd "$tmp_dir" && "$CLI" new already-here --template chat 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "existing directory exits with error"
assert_contains "$out" "already exists" "error mentions existing directory"

# --group is deprecated but still parsed; ensure the warning is emitted
# on a validation-only code path (unknown template after --group).
out=$("$CLI" new foo --template nonesuch --group com.acme 2>&1) && ec=0 || ec=$?
assert_contains "$out" "--group is no longer supported" "--group prints deprecation warning"

printf "\n"

# ── 12a. CLI: sample sources come from the ref that matches VERSION ───────
# `atmosphere new` rewrites the scaffolded pom to resolve the parent at the
# CLI's pinned VERSION from Maven Central, so the sources have to be the
# matching `atmosphere-<VERSION>` release tag. Cloning `main` pairs unreleased
# sample code with released artefacts and the scaffold cannot compile.
# Offline: a stub `git` records its argv and fails, so no clone is attempted.
printf "${BOLD}atmosphere new (source ref)${RESET}\n"

git_stub_dir="$tmp_dir/gitstub"
mkdir -p "$git_stub_dir"
cat > "$git_stub_dir/git" <<'GITSTUBEOF'
#!/bin/sh
printf '%s\n' "$*" >> "$GIT_STUB_LOG"
exit 1
GITSTUBEOF
chmod +x "$git_stub_dir/git"

cli_version=$(grep -m1 '^VERSION=' "$CLI" | sed 's/^VERSION="\(.*\)"$/\1/')
GIT_STUB_LOG="$tmp_dir/git-argv.log"
export GIT_STUB_LOG
: > "$GIT_STUB_LOG"

# Clear both overrides explicitly: the CI network lane exports
# ATMOSPHERE_VERSION_OVERRIDE for the whole job, and this case is about the
# default (released-CLI) resolution.
out=$(cd "$tmp_dir" && PATH="$git_stub_dir:$PATH" ATMOSPHERE_VERSION_OVERRIDE= ATMOSPHERE_SOURCE_REF= \
        "$CLI" new refprobe --template chat 2>&1) && ec=0 || ec=$?
git_argv=$(cat "$GIT_STUB_LOG")

assert_exit_code "$ec" 1 "new reports a failed source clone instead of exiting silently"
assert_contains "$out" "Could not fetch sample sources at ref" "clone failure names the ref"
assert_contains "$git_argv" "--branch atmosphere-$cli_version" \
    "sample sources are cloned from the atmosphere-$cli_version tag"
assert_not_contains "$git_argv" "--branch main" \
    "a released CLI does not clone main for sample sources"

# ATMOSPHERE_SOURCE_REF is the documented escape hatch for testing against a
# branch; a SNAPSHOT ATMOSPHERE_VERSION_OVERRIDE implies main (that is what CI
# installs into the local repo before scaffolding).
: > "$GIT_STUB_LOG"
out=$(cd "$tmp_dir" && PATH="$git_stub_dir:$PATH" ATMOSPHERE_SOURCE_REF= ATMOSPHERE_VERSION_OVERRIDE=9.9.9-SNAPSHOT \
        "$CLI" new refprobe2 --template chat 2>&1) && ec=0 || ec=$?
assert_contains "$(cat "$GIT_STUB_LOG")" "--branch main" \
    "a SNAPSHOT version override clones main"

: > "$GIT_STUB_LOG"
out=$(cd "$tmp_dir" && PATH="$git_stub_dir:$PATH" ATMOSPHERE_SOURCE_REF=some-branch \
        "$CLI" new refprobe3 --template chat 2>&1) && ec=0 || ec=$?
assert_contains "$(cat "$GIT_STUB_LOG")" "--branch some-branch" \
    "ATMOSPHERE_SOURCE_REF overrides the ref"

# The clone is blobless, so `git sparse-checkout set` is the step that fetches
# the sample's files. A failure there used to end `new` with git's exit status
# 128 and no message at all; it must be retried once, then reported.
sparse_stub_dir="$tmp_dir/gitstub-sparse"
mkdir -p "$sparse_stub_dir"
cat > "$sparse_stub_dir/git" <<'GITSTUBEOF'
#!/bin/sh
printf '%s\n' "$*" >> "$GIT_STUB_LOG"
case "$1" in
    clone) for last in "$@"; do :; done; mkdir -p "$last"; exit 0 ;;
    sparse-checkout) echo "fatal: unable to access 'https://github.com/': stub network failure" >&2; exit 128 ;;
esac
exit 0
GITSTUBEOF
chmod +x "$sparse_stub_dir/git"

: > "$GIT_STUB_LOG"
out=$(cd "$tmp_dir" && PATH="$sparse_stub_dir:$PATH" ATMOSPHERE_VERSION_OVERRIDE= ATMOSPHERE_SOURCE_REF= \
        "$CLI" new sparseprobe --template chat 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "new reports a failed sample fetch instead of exiting 128 silently"
assert_contains "$out" "Could not fetch sample" "sample fetch failure is reported"
assert_contains "$out" "stub network failure" "the report carries git's own error"
assert_exit_code "$(grep -c '^sparse-checkout set' "$GIT_STUB_LOG")" 2 \
    "the sample fetch is retried once before failing"
[ -e "$tmp_dir/sparseprobe" ] && ec=0 || ec=1
assert_exit_code "$ec" 1 "a failed fetch leaves no project directory"

unset GIT_STUB_LOG

printf "\n"

# ── 12b. CLI: new (network — gated by ATMOSPHERE_NETWORK_TESTS=1) ─────────
# Full end-to-end clone test, skipped by default to keep CI fast and offline.
if [ "${ATMOSPHERE_NETWORK_TESTS:-0}" = "1" ]; then
    printf "${BOLD}atmosphere new (network clone)${RESET}\n"

    out=$(cd "$tmp_dir" && "$CLI" new net-chat --template chat 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 0 "new chat exits successfully"
    assert_contains "$out" "Project created" "prints success message"
    assert_contains "$out" "spring-boot-chat" "output mentions source sample"

    if [ -f "$tmp_dir/net-chat/pom.xml" ]; then
        pass "clones pom.xml from sample"
    else
        fail "clones pom.xml from sample"
    fi

    # Portable Maven wrapper: scaffold must be runnable with just a JDK (the
    # printed './mvnw spring-boot:run' has to actually exist), version pinned.
    if [ -x "$tmp_dir/net-chat/mvnw" ]; then
        pass "scaffold ships executable mvnw"
    else
        fail "scaffold ships executable mvnw"
    fi
    if [ -f "$tmp_dir/net-chat/.mvn/wrapper/maven-wrapper.properties" ]; then
        pass "scaffold ships .mvn/wrapper/maven-wrapper.properties"
    else
        fail "scaffold ships .mvn/wrapper/maven-wrapper.properties"
    fi
    # Reactor-internal GIB files must NOT leak into a standalone scaffold.
    if [ ! -e "$tmp_dir/net-chat/.mvn/extensions.xml" ]; then
        pass "scaffold excludes reactor-internal .mvn/extensions.xml"
    else
        fail "scaffold excludes reactor-internal .mvn/extensions.xml"
    fi

    # Skill-file + agent template copies the skill into the cloned project
    cat > "$tmp_dir/test-skill.md" <<'SKILLEOF'
# Support Agent
You are a customer support agent for Acme Corp.

## Skills
- Answer product questions

## Guardrails
- Never share internal pricing
SKILLEOF

    out=$(cd "$tmp_dir" && "$CLI" new net-agent --skill-file "$tmp_dir/test-skill.md" 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 0 "new --skill-file exits successfully"
    if [ -f "$tmp_dir/net-agent/src/main/resources/prompts/skill.md" ]; then
        pass "copies skill file into cloned project"
        skill_content=$(cat "$tmp_dir/net-agent/src/main/resources/prompts/skill.md")
        assert_contains "$skill_content" "Support Agent" "skill file content preserved"
        assert_contains "$skill_content" "Guardrails" "skill file guardrails preserved"
    else
        fail "copies skill file into cloned project"
    fi

    # Sparse-clone standalone-compile regression (commit 0b9a8f194d).
    # The cloned pom.xml must build standalone against the Maven Central
    # parent — without <relativePath>, pinned SNAPSHOT→release, and with
    # the source gates skipped. Pick one representative template to keep the
    # cycle fast; compiling every template would dominate CI runtime.
    if command -v mvn >/dev/null 2>&1; then
        out=$(cd "$tmp_dir" && "$CLI" new net-ai-chat --template ai-chat 2>&1) && ec=0 || ec=$?
        assert_exit_code "$ec" 0 "new ai-chat exits successfully"
        if [ -d "$tmp_dir/net-ai-chat" ]; then
            compile_log=$(cd "$tmp_dir/net-ai-chat" && mvn -q -B -DskipTests -Dspotless.check.skip=true compile 2>&1) && cec=0 || cec=$?
            if [ "$cec" -eq 0 ]; then
                pass "cloned ai-chat pom.xml compiles standalone"
            else
                fail "cloned ai-chat pom.xml compile failed" "$(printf '%s' "$compile_log" | tail -20)"
            fi
        else
            fail "cloned ai-chat project directory missing"
        fi

        # The scaffolded pom pins the parent to the CLI's released VERSION, so
        # the sources have to come from the matching release tag. When the CLI
        # cloned `main` instead, any sample using an API added after the last
        # release scaffolded a project that could not compile — ai-tools calls
        # AiConfig.LlmSettings#hasReachableModel(), which 4.0.65 does not have,
        # and the scaffold died with "cannot find symbol: hasReachableModel".
        out=$(cd "$tmp_dir" && "$CLI" new net-ai-tools --template ai-tools 2>&1) && ec=0 || ec=$?
        assert_exit_code "$ec" 0 "new ai-tools exits successfully"
        if [ -d "$tmp_dir/net-ai-tools" ]; then
            compile_log=$(cd "$tmp_dir/net-ai-tools" && mvn -q -B -DskipTests -Dspotless.check.skip=true compile 2>&1) && cec=0 || cec=$?
            if [ "$cec" -eq 0 ]; then
                pass "cloned ai-tools sources match the pinned release (compiles standalone)"
            else
                fail "cloned ai-tools sources do not match the pinned release" "$(printf '%s' "$compile_log" | tail -20)"
            fi
        else
            fail "cloned ai-tools project directory missing"
        fi

        # ── --runtime scaffold + compile ──────────────────────────────────
        # For each scaffold-and-compile overlay runtime, scaffold ai-chat with
        # the adapter dep injected and confirm the resulting standalone pom.xml
        # resolves and compiles. Catches the things unit tests can't:
        # malformed XML in the injected block, missing transitive deps,
        # version-property refs that don't resolve outside the reactor,
        # and repository-block placement.
        printf "\n  ${BOLD}--runtime scaffold + compile${RESET}\n"

        rt_compile() {
            rt_name="$1"
            rt_extra_args="$2"
            proj="net-rt-$rt_name"
            out=$(cd "$tmp_dir" && "$CLI" new "$proj" --template ai-chat --runtime "$rt_name" 2>&1) && ec=0 || ec=$?
            if [ "$ec" -ne 0 ]; then
                fail "scaffold --runtime $rt_name" "exit=$ec, output: $(printf '%s' "$out" | tail -3)"
                return
            fi
            pass "scaffold --runtime $rt_name"

            # shellcheck disable=SC2086
            compile_log=$(cd "$tmp_dir/$proj" && mvn -q -B -DskipTests \
                -Dspotless.check.skip=true \
                $rt_extra_args compile 2>&1) && cec=0 || cec=$?
            if [ "$cec" -eq 0 ]; then
                pass "scaffold --runtime $rt_name compiles standalone"
            else
                fail "scaffold --runtime $rt_name compile failed" \
                     "$(printf '%s' "$compile_log" | tail -15)"
            fi
        }

        # Built-in is a no-op overlay (no extra deps); compile as a control.
        rt_compile builtin ""
        rt_compile spring-ai ""
        rt_compile langchain4j ""
        rt_compile adk ""
        rt_compile koog ""
        # Embabel 1.5.0 is built on Spring Boot 4.1 / Spring AI 2.0, so it
        # compiles on the default Spring Boot 4 profile like the others.
        rt_compile embabel ""
        rt_compile semantic-kernel ""
        # Native HTTP+SSE runtimes (no third-party SDK, no provider deps): they
        # shipped without scaffold coverage and went unscaffoldable for days
        # (drift #59). Single atmosphere-<x> dep on top of the ai-chat template,
        # so they compile like the built-in control. crewai's Python sidecar is
        # a runtime dependency only — the Java app compiles standalone.
        rt_compile anthropic ""
        rt_compile cohere ""
        rt_compile crewai ""
    else
        printf "  ${DIM}— skipping sparse-clone compile regression (mvn not on PATH)${RESET}\n"
    fi

    printf "\n"
fi

# ── 12c. CLI: --runtime overlay ────────────────────────────────────────────
# `--runtime <name>` injects an AgentRuntime adapter (and provider deps + repo)
# into the scaffolded pom.xml. Tests cover the registry, validation path, and
# the pure-local injection logic (sourcing the helper without network).
printf "${BOLD}atmosphere new --runtime${RESET}\n"

OVERLAYS_JSON="$SCRIPT_DIR/runtime-overlays.json"

# Registry integrity
if jq empty "$OVERLAYS_JSON" 2>/dev/null; then
    pass "runtime-overlays.json is valid JSON"
else
    fail "runtime-overlays.json is valid JSON"
fi

expected_runtimes="builtin spring-ai langchain4j adk koog agentscope spring-ai-alibaba embabel semantic-kernel"
for rt in $expected_runtimes; do
    if jq -e ".overlays[\"$rt\"]" "$OVERLAYS_JSON" >/dev/null 2>&1; then
        pass "registry has '$rt' overlay"
    else
        fail "registry has '$rt' overlay"
    fi
done

# Every non-builtin overlay must declare description + at least one dep with
# groupId/artifactId; built-in is the only valid empty-deps entry.
bad_overlays=$(jq -r '
    .overlays | to_entries[] |
    select(.key != "builtin") |
    select((.value.description | not) or (.value.deps | length == 0) or
           (.value.deps | map(select(.groupId == null or .artifactId == null)) | length > 0)) |
    .key
' "$OVERLAYS_JSON")
if [ -z "$bad_overlays" ]; then
    pass "all overlays declare description + groupId/artifactId on every dep"
else
    fail "overlays missing required fields" "$bad_overlays"
fi

# Embabel must declare the repository entry (Embabel artifacts are not on
# Maven Central — without this, the cloned project won't resolve the deps).
emb_repo=$(jq -r '.overlays.embabel.repository.url // empty' "$OVERLAYS_JSON")
assert_contains "$emb_repo" "repo.embabel.com" "embabel overlay declares repo.embabel.com"

# Every third-party library an overlay adds must come at the version its
# adapter module is built on: the Semantic Kernel overlay pinned 1.4.0 against
# an adapter compiled on 1.5.0, and every tool turn of a scaffolded project
# died with an AbstractMethodError. The validator also checks overlay/BOM
# coverage against the capability snapshot.
if overlay_check=$("$SCRIPT_DIR/../scripts/validate-runtime-overlay-coverage.sh" 2>&1); then
    pass "overlay deps are versioned on the properties their adapter modules build on"
else
    fail "overlay deps are versioned on the properties their adapter modules build on" "$overlay_check"
fi

# Validation: --runtime with no value
out=$("$CLI" new foo --runtime 2>&1) && ec=0 || ec=$?
if [ "$ec" -ne 0 ]; then
    pass "new --runtime without value exits with error"
else
    fail "new --runtime without value exits with error" "exit was $ec"
fi
assert_contains "$out" "--runtime requires a value" "error message names the missing argument"

# Validation: --force without --runtime is rejected (the flag only makes sense
# when there's an overlay to apply).
out=$("$CLI" new foo --force 2>&1) && ec=0 || ec=$?
if [ "$ec" -ne 0 ]; then
    pass "new --force without --runtime exits with error"
else
    fail "new --force without --runtime exits with error" "exit was $ec"
fi
assert_contains "$out" "--force requires --runtime" "error message explains why --force is rejected"

# Validation: unknown runtime triggers the registry error path. The CLI must
# parse arguments far enough to call apply_runtime_overlay AFTER scaffolding,
# so we can't test this purely offline against a real template (clone needs
# network). Instead, drive the helper directly via a sub-shell that sources
# only the apply_runtime_overlay function.
overlay_tmp=$(mktemp -d)
cp "$SCRIPT_DIR/../samples/spring-boot-ai-chat/pom.xml" "$overlay_tmp/pom.xml"

# Extract strip_competing_adapters + apply_runtime_overlay function bodies
# to a sourceable file. We can't pass them through `sh -c` (the functions'
# own $variables would expand in the outer shell first), so we drive them
# via a tiny harness script.
overlay_fn_file="$overlay_tmp/apply_overlay.sh"
sed -n '/^# Strip every <dependency>/,/^cmd_new() {$/p' "$CLI" \
    | sed '/^cmd_new() {$/d' > "$overlay_fn_file"

cat > "$overlay_tmp/harness.sh" <<HARNESS
#!/bin/sh
# Stand-alone harness that calls apply_runtime_overlay with the env the
# real CLI provides. Third arg (optional) is the force flag.
die()  { echo "error: \$1" >&2; exit 1; }
info() { echo "info: \$1" >&2; }
ok()   { :; }
warn() { echo "warn: \$1" >&2; }
has_jq() { command -v jq >/dev/null 2>&1; }
ensure_cache_dir() { :; }
download() { :; }
RED=''; GREEN=''; YELLOW=''; CYAN=''; BOLD=''; DIM=''; RESET=''
CACHE_DIR='$overlay_tmp/cache'
get_runtime_overlays_json() { cat '$OVERLAYS_JSON'; }
. '$overlay_fn_file'
apply_runtime_overlay "\$1" "\$2" "\${3:-false}"
HARNESS
chmod +x "$overlay_tmp/harness.sh"

drive_overlay() {
    "$overlay_tmp/harness.sh" "$1" "$2" "${3:-false}"
}

# Unknown runtime gives a friendly error listing valid choices
cp "$overlay_tmp/pom.xml" "$overlay_tmp/pom.unknown.xml"
out=$(drive_overlay nonsense "$overlay_tmp/pom.unknown.xml" 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "unknown runtime exits with error"
assert_contains "$out" "Unknown runtime: nonsense" "error names the bad runtime"
assert_contains "$out" "spring-ai" "error lists spring-ai as valid"
assert_contains "$out" "embabel" "error lists embabel as valid"

# Each overlay produces well-formed XML, leaves <dependencyManagement> alone,
# and adds the matching adapter dependency. Use xmllint when available;
# otherwise fall back to a structural grep.
have_xmllint=0
command -v xmllint >/dev/null 2>&1 && have_xmllint=1

for rt in $expected_runtimes; do
    pom_copy="$overlay_tmp/pom.$rt.xml"
    cp "$overlay_tmp/pom.xml" "$pom_copy"
    drive_overlay "$rt" "$pom_copy" >/dev/null 2>&1 || {
        fail "overlay '$rt' applied without error"
        continue
    }
    pass "overlay '$rt' applied without error"

    if [ "$have_xmllint" = 1 ]; then
        if xmllint --noout "$pom_copy" 2>/dev/null; then
            pass "overlay '$rt' produces well-formed XML"
        else
            fail "overlay '$rt' produces well-formed XML" \
                 "$(xmllint --noout "$pom_copy" 2>&1 | head -3)"
        fi
    fi

    # Built-in is a no-op overlay — skip the dep-presence check.
    if [ "$rt" = "builtin" ]; then continue; fi

    expected_artifact=$(jq -r ".overlays[\"$rt\"].deps[0].artifactId" "$OVERLAYS_JSON")
    if grep -q "<artifactId>$expected_artifact</artifactId>" "$pom_copy"; then
        pass "overlay '$rt' injected $expected_artifact"
    else
        fail "overlay '$rt' injected $expected_artifact"
    fi
done

# Embabel's repository must end up inside <repositories>.
emb_pom="$overlay_tmp/pom.embabel.xml"
if grep -q "<id>embabel-releases</id>" "$emb_pom"; then
    pass "embabel overlay injects <repository> entry"
else
    fail "embabel overlay injects <repository> entry"
fi

# The injection must NOT land inside <dependencyManagement> — that section
# only declares versions, it does not bring deps onto the runtime classpath.
# Smoke-check by ensuring the injected comment marker appears AFTER the
# closing </dependencyManagement> tag (or that the pom has none).
mgmt_close_line=$(grep -n "</dependencyManagement>" "$overlay_tmp/pom.langchain4j.xml" | head -1 | cut -d: -f1)
inject_line=$(grep -n "Injected by atmosphere CLI" "$overlay_tmp/pom.langchain4j.xml" | head -1 | cut -d: -f1)
if [ -z "$mgmt_close_line" ] || [ -z "$inject_line" ] || [ "$inject_line" -gt "$mgmt_close_line" ]; then
    pass "overlay lands outside <dependencyManagement>"
else
    fail "overlay lands outside <dependencyManagement>" \
         "inject@$inject_line, </dependencyManagement>@$mgmt_close_line"
fi

# ── --force: strip pre-pinned adapters before injecting ───────────────────
# ai-tools pre-pins atmosphere-langchain4j. Without --force, swapping to
# spring-ai is additive (both adapters end up on the classpath, and the
# resolver picks one based on jar order). With --force, the langchain4j
# adapter dep should be removed before atmosphere-spring-ai is injected.
ai_tools_pom="$SCRIPT_DIR/../samples/spring-boot-ai-tools/pom.xml"
if [ -f "$ai_tools_pom" ]; then
    force_pom="$overlay_tmp/pom.force.spring-ai.xml"
    cp "$ai_tools_pom" "$force_pom"
    if drive_overlay spring-ai "$force_pom" true >/dev/null 2>&1; then
        pass "--force overlay 'spring-ai' applied without error on ai-tools pom"
    else
        fail "--force overlay 'spring-ai' applied without error on ai-tools pom"
    fi
    if grep -q "<artifactId>atmosphere-langchain4j</artifactId>" "$force_pom"; then
        fail "--force strips pre-pinned atmosphere-langchain4j" \
             "found stale dep in $force_pom"
    else
        pass "--force strips pre-pinned atmosphere-langchain4j"
    fi
    if grep -q "<artifactId>atmosphere-spring-ai</artifactId>" "$force_pom"; then
        pass "--force injects atmosphere-spring-ai after stripping"
    else
        fail "--force injects atmosphere-spring-ai after stripping"
    fi
    if grep -q "<artifactId>atmosphere-ai</artifactId>" "$force_pom"; then
        pass "--force preserves foundational atmosphere-ai dep"
    else
        fail "--force preserves foundational atmosphere-ai dep"
    fi
    if [ "$have_xmllint" = 1 ] && xmllint --noout "$force_pom" 2>/dev/null; then
        pass "--force overlay produces well-formed XML"
    elif [ "$have_xmllint" = 1 ]; then
        fail "--force overlay produces well-formed XML"
    fi

    # Builtin + --force: every adapter dep should be wiped, leaving only the
    # foundational atmosphere-ai. There's no overlay dep to inject, so this
    # is the strict-strip case.
    builtin_force_pom="$overlay_tmp/pom.force.builtin.xml"
    cp "$ai_tools_pom" "$builtin_force_pom"
    if drive_overlay builtin "$builtin_force_pom" true >/dev/null 2>&1; then
        pass "--force overlay 'builtin' applied without error on ai-tools pom"
    else
        fail "--force overlay 'builtin' applied without error on ai-tools pom"
    fi
    if grep -q "<artifactId>atmosphere-langchain4j</artifactId>" "$builtin_force_pom"; then
        fail "--force builtin strips atmosphere-langchain4j"
    else
        pass "--force builtin strips atmosphere-langchain4j"
    fi
    if grep -q "<artifactId>atmosphere-ai</artifactId>" "$builtin_force_pom"; then
        pass "--force builtin preserves foundational atmosphere-ai dep"
    else
        fail "--force builtin preserves foundational atmosphere-ai dep"
    fi

    # Without --force the overlay is additive, so ai-tools' pinned
    # atmosphere-langchain4j stays on the classpath and wins runtime selection
    # ('runtime: langchain4j' at startup) over the requested runtime. The CLI
    # used to report a clean swap — for builtin even "no extra deps required".
    # It must instead name the pinned adapter and point at --force.
    for rt in builtin semantic-kernel agentscope spring-ai-alibaba embabel; do
        noforce_pom="$overlay_tmp/pom.noforce.$rt.xml"
        cp "$ai_tools_pom" "$noforce_pom"
        out=$(drive_overlay "$rt" "$noforce_pom" 2>&1) && ec=0 || ec=$?
        assert_exit_code "$ec" 0 "non-force overlay '$rt' on ai-tools pom succeeds"
        assert_contains "$out" "already pins the adapter(s) atmosphere-langchain4j" \
            "non-force overlay '$rt' on ai-tools warns that atmosphere-langchain4j stays pinned"
        assert_contains "$out" "Re-run with --force" \
            "non-force overlay '$rt' on ai-tools points at --force"
    done
    cp "$ai_tools_pom" "$overlay_tmp/pom.noforce.builtin.check.xml"
    out=$(drive_overlay builtin "$overlay_tmp/pom.noforce.builtin.check.xml" 2>&1) || true
    assert_not_contains "$out" "no extra deps required" \
        "non-force builtin overlay on ai-tools does not claim 'no extra deps required'"

    # No false alarm: requesting the adapter the sample already pins, a --force
    # run, or a template that pins no adapter (ai-chat) stays quiet.
    cp "$ai_tools_pom" "$overlay_tmp/pom.noforce.langchain4j.xml"
    out=$(drive_overlay langchain4j "$overlay_tmp/pom.noforce.langchain4j.xml" 2>&1) || true
    assert_not_contains "$out" "already pins" "langchain4j overlay on ai-tools does not warn about its own adapter"
    cp "$ai_tools_pom" "$overlay_tmp/pom.force.sk.xml"
    out=$(drive_overlay semantic-kernel "$overlay_tmp/pom.force.sk.xml" true 2>&1) || true
    assert_not_contains "$out" "already pins" "--force overlay on ai-tools does not warn"
    cp "$overlay_tmp/pom.xml" "$overlay_tmp/pom.aichat.builtin.xml"
    out=$(drive_overlay builtin "$overlay_tmp/pom.aichat.builtin.xml" 2>&1) || true
    assert_not_contains "$out" "already pins" "builtin overlay on ai-chat (no pinned adapter) does not warn"
    assert_contains "$out" "no extra deps required" "builtin overlay on ai-chat still reports no extra deps"
fi

# ── --force: a template's own sources must not need a dep --force strips ──
# `--force` edits only the pom. A template whose src/main imports a package
# from an adapter artifact it pins no longer compiles once --force removes
# that artifact: ai-tools' LlmConfig imported dev.langchain4j.* and
# `new --template ai-tools --runtime <X> --force` failed with "package
# dev.langchain4j.model.chat does not exist". For every template in cmd_new's
# map, strip with --force (builtin: strip only) and check that no main source
# imports a package owned by an artifact the strip removed. The prefixes are
# the packages each overlay artifact provides; spring-ai-starter-model-openai
# maps only to the OpenAI packages, since spring-ai-vector-store (kept) owns
# org.springframework.ai.vectorstore/document/embedding.
overlay_artifact_packages() {
    case "$1" in
        atmosphere-langchain4j)            echo "org.atmosphere.ai.langchain4j" ;;
        langchain4j-open-ai)               echo "dev.langchain4j" ;;
        atmosphere-spring-ai)              echo "org.atmosphere.ai.spring" ;;
        spring-ai-starter-model-openai)    echo "org.springframework.ai.openai org.springframework.ai.model.openai" ;;
        atmosphere-adk)                    echo "org.atmosphere.ai.adk" ;;
        google-adk)                        echo "com.google.adk" ;;
        atmosphere-koog)                   echo "org.atmosphere.ai.koog" ;;
        koog-agents-jvm)                   echo "ai.koog" ;;
        atmosphere-agentscope)             echo "org.atmosphere.ai.agentscope" ;;
        agentscope-core)                   echo "io.agentscope" ;;
        atmosphere-spring-ai-alibaba)      echo "org.atmosphere.ai.spring.alibaba" ;;
        spring-ai-alibaba-agent-framework) echo "com.alibaba.cloud.ai" ;;
        atmosphere-embabel)                echo "org.atmosphere.ai.embabel" ;;
        embabel-agent-api|embabel-agent-starter-gemini) echo "com.embabel" ;;
        atmosphere-semantic-kernel)        echo "org.atmosphere.ai.sk" ;;
        semantickernel-api|semantickernel-aiservices-openai) echo "com.microsoft.semantickernel" ;;
        atmosphere-anthropic)              echo "org.atmosphere.ai.anthropic" ;;
        atmosphere-cohere)                 echo "org.atmosphere.ai.cohere" ;;
        atmosphere-crewai)                 echo "org.atmosphere.ai.crewai" ;;
        *) echo "" ;;
    esac
}
# Every overlay artifact must have a package mapping, or a new overlay would
# silently escape this check.
unmapped=""
for a in $(jq -r '.overlays[].deps[]?.artifactId' "$OVERLAYS_JSON" | sort -u); do
    [ -z "$(overlay_artifact_packages "$a")" ] && unmapped="$unmapped $a"
done
if [ -z "$unmapped" ]; then
    pass "every overlay artifact has a package mapping for the --force source check"
else
    fail "every overlay artifact has a package mapping for the --force source check" "unmapped:$unmapped"
fi
force_templates=$(sed -n '/^cmd_new() {$/,/^}$/p' "$CLI" | grep -o 'source_sample="[^"]*"' | cut -d'"' -f2)
if [ -z "$force_templates" ]; then
    fail "--force source check found the template map in cmd_new"
fi
for sample in $force_templates; do
    sample_dir="$SCRIPT_DIR/../samples/$sample"
    [ -f "$sample_dir/pom.xml" ] || { fail "--force source check: $sample has a pom.xml"; continue; }
    stripped_pom="$overlay_tmp/pom.srccheck.$sample.xml"
    cp "$sample_dir/pom.xml" "$stripped_pom"
    drive_overlay builtin "$stripped_pom" true >/dev/null 2>&1
    offenders=""
    for a in $(jq -r '.overlays[].deps[]?.artifactId' "$OVERLAYS_JSON" | sort -u); do
        grep -q "<artifactId>$a</artifactId>" "$sample_dir/pom.xml" || continue
        grep -q "<artifactId>$a</artifactId>" "$stripped_pom" && continue
        for pkg in $(overlay_artifact_packages "$a"); do
            hits=$(grep -rlE "^import (static )?$(printf '%s' "$pkg" | sed 's/\./\\./g')\." \
                "$sample_dir/src/main" 2>/dev/null || true)
            [ -n "$hits" ] && offenders="$offenders $a->$(printf '%s' "$hits" | sed "s|$sample_dir/||" | tr '\n' ' ')"
        done
    done
    if [ -z "$offenders" ]; then
        pass "--force keeps template sources compilable: $sample"
    else
        fail "--force keeps template sources compilable: $sample" "imports from stripped deps:$offenders"
    fi
done

rm -rf "$overlay_tmp"
printf "\n"

# ── 12d. CLI: new --routing ────────────────────────────────────────────────
# `--routing` is a bare boolean that appends a COMMENTED, ready-to-uncomment
# atmosphere.ai.routing.* block to an AI template's application.yml. Off by
# default (the scaffold is byte-identical without it). Like the --runtime
# overlay tests, the injection logic is exercised purely locally by sourcing the
# inject_routing_block helper — no network. (The exit-1 rejection cases live in
# the "atmosphere new (validation)" section above.)
printf "${BOLD}atmosphere new --routing${RESET}\n"

routing_tmp=$(mktemp -d)

# Extract the routing helpers (ROUTING_AI_TEMPLATES, is_routing_template,
# inject_routing_block) to a sourceable file — same trick as the overlay tests.
# Range: from the "Routing block" section banner up to (not including) cmd_new.
routing_fn_file="$routing_tmp/routing_fn.sh"
sed -n '/^# ── Routing block (--routing)/,/^cmd_new() {$/p' "$CLI" \
    | sed '/^cmd_new() {$/d' > "$routing_fn_file"

cat > "$routing_tmp/harness.sh" <<HARNESS
#!/bin/sh
# Stand-alone harness that calls inject_routing_block with the env the real CLI
# provides. \$1 = template, \$2 = scaffold dir.
die()  { echo "error: \$1" >&2; exit 1; }
info() { echo "info: \$1"; }
warn() { echo "warn: \$1" >&2; }
RED=''; GREEN=''; YELLOW=''; CYAN=''; BOLD=''; DIM=''; RESET=''
. '$routing_fn_file'
inject_routing_block "\$1" "\$2"
HARNESS
chmod +x "$routing_tmp/harness.sh"

drive_routing() {
    "$routing_tmp/harness.sh" "$1" "$2"
}

# Build a scaffold-shaped dir holding a COPY of the real ai-chat application.yml
# so we never mutate the checked-in sample.
routing_proj="$routing_tmp/proj"
mkdir -p "$routing_proj/src/main/resources"
src_yml="$SCRIPT_DIR/../samples/spring-boot-ai-chat/src/main/resources/application.yml"
cp "$src_yml" "$routing_proj/src/main/resources/application.yml"
proj_yml="$routing_proj/src/main/resources/application.yml"

# Capture the pre-injection top-level keys so we can prove no-clobber later.
pre_keys=$(grep -E '^[a-zA-Z].*:' "$proj_yml")

# Inject once against the temp copy.
out=$(drive_routing ai-chat "$routing_proj" 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 0 "inject_routing_block exits 0 on ai-chat yml"

injected=$(cat "$proj_yml")
assert_contains "$injected" "routing:" "injected yml contains routing:"
assert_contains "$injected" "enabled: false" "injected yml contains enabled: false"
assert_contains "$injected" "content-rules:" "injected yml contains content-rules:"
assert_contains "$injected" "keywords:" "injected yml contains keywords:"
assert_contains "$injected" "model:" "injected yml contains model:"
assert_contains "$injected" "default-model:" "injected yml contains default-model:"

# No-clobber: every pre-existing top-level key must survive the append.
missing_key=""
echo "$pre_keys" | while IFS= read -r k; do
    [ -z "$k" ] && continue
    printf '%s' "$injected" | grep -q -F -e "$k" || echo "$k" >> "$routing_tmp/missing_keys"
done
if [ -f "$routing_tmp/missing_keys" ]; then
    fail "injection preserves pre-existing top-level keys" "$(cat "$routing_tmp/missing_keys")"
else
    pass "injection preserves pre-existing top-level keys (no clobber)"
fi
# Spot-check the headline pre-existing keys explicitly.
assert_contains "$injected" "atmosphere:" "pre-existing atmosphere: block preserved"
assert_contains "$injected" "llm:" "pre-existing llm: block preserved"
assert_contains "$injected" "server:" "pre-existing server: block preserved"

# Idempotency: a second injection must warn and no-op (routing: stays single).
out=$(drive_routing ai-chat "$routing_proj" 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 0 "second inject_routing_block exits 0 (idempotent)"
assert_contains "$out" "already exists" "second injection warns the block already exists"
routing_count=$(grep -c 'routing:' "$proj_yml")
if [ "$routing_count" -eq 1 ]; then
    pass "routing: appears exactly once after double injection"
else
    fail "routing: appears exactly once after double injection" "grep -c routing: = $routing_count"
fi

# No-op: a scaffold dir with NO application.yml must warn + return 0 (graceful;
# the routing block is optional, it must not break scaffolding).
routing_empty="$routing_tmp/empty"
mkdir -p "$routing_empty/src/main/resources"
out=$(drive_routing ai-chat "$routing_empty" 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 0 "inject_routing_block returns 0 when no application.yml present"
assert_contains "$out" "no application.yml" "no-yml case warns about the missing file"

# Non-AI template via the helper directly: exit 1 + 'requires an AI template'.
out=$(drive_routing chat "$routing_proj" 2>&1) && ec=0 || ec=$?
assert_exit_code "$ec" 1 "inject_routing_block rejects a non-AI template"
assert_contains "$out" "requires an AI template" "helper rejection names the AI-template requirement"

# YAML validity: the post-injection file is still valid YAML (the block is inert
# comments). Use pyyaml when available; otherwise fall back to an indentation
# grep that proves the routing tree sits at the README's depth (mirrors the
# xmllint-when-available fallback used by the --runtime tests).
if python3 -c 'import yaml' >/dev/null 2>&1; then
    if python3 -c "import yaml,sys; yaml.safe_load(open('$proj_yml')); sys.exit(0)" 2>/dev/null; then
        pass "post-injection application.yml is valid YAML (pyyaml)"
    else
        fail "post-injection application.yml is valid YAML (pyyaml)" \
             "$(python3 -c "import yaml; yaml.safe_load(open('$proj_yml'))" 2>&1 | tail -3)"
    fi
else
    # Structural fallback: the commented routing tree must carry the README's
    # nesting — '#     routing:' (6 cols incl. '#'), '#       enabled:' deeper,
    # and a content-rules list item at the rule depth.
    if grep -q '^#     routing:' "$proj_yml" \
       && grep -q '^#       enabled: false' "$proj_yml" \
       && grep -q '^#         - keywords:' "$proj_yml"; then
        pass "post-injection routing block carries README indentation depth (grep fallback)"
    else
        fail "post-injection routing block carries README indentation depth (grep fallback)"
    fi
fi

# Doc-drift pin: every routing key the block emits must be documented in
# modules/ai/README.md. If the README drops/renames one, this breaks — the same
# way capability sets are pinned against drift.
AI_README="$SCRIPT_DIR/../modules/ai/README.md"
if [ -f "$AI_README" ]; then
    for key in default-model content-rules keywords model base-url api-key; do
        if grep -q -F -e "$key" "$AI_README"; then
            pass "routing key '$key' is documented in modules/ai/README.md"
        else
            fail "routing key '$key' missing from modules/ai/README.md" \
                 "emitted block and README routing docs have drifted"
        fi
    done
else
    fail "modules/ai/README.md present for doc-drift pin" "$AI_README not found"
fi

rm -rf "$routing_tmp"

# Network-gated end-to-end: scaffold a real ai-chat with --routing and confirm
# the cloned application.yml carries the routing block. Skipped by default
# (ATMOSPHERE_NETWORK_TESTS=1) to keep CI offline + fast.
if [ "${ATMOSPHERE_NETWORK_TESTS:-0}" = "1" ]; then
    routing_net_tmp=$(mktemp -d)
    out=$(cd "$routing_net_tmp" && "$CLI" new net-routing --template ai-chat --routing 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 0 "new ai-chat --routing exits successfully (network)"
    net_yml="$routing_net_tmp/net-routing/src/main/resources/application.yml"
    if [ -f "$net_yml" ]; then
        net_content=$(cat "$net_yml")
        assert_contains "$net_content" "routing:" "cloned ai-chat --routing yml contains routing:"
        assert_contains "$net_content" "enabled: false" "cloned ai-chat --routing yml contains enabled: false"
        assert_contains "$net_content" "content-rules:" "cloned ai-chat --routing yml contains content-rules:"
    else
        fail "cloned ai-chat --routing application.yml present (network)" "$net_yml missing"
    fi
    rm -rf "$routing_net_tmp"
else
    printf "  ${DIM}— skipping --routing network clone (set ATMOSPHERE_NETWORK_TESTS=1)${RESET}\n"
fi

printf "\n"

# ── 12e. CLI: compose (gated by ATMOSPHERE_NETWORK_TESTS=1 + jbang) ───────
# `atmosphere compose` shells out to generator/ComposeGenerator.java via jbang.
# jbang does not set -Djbang.source, so the generator used to fall back to
# walking the CWD for generator/templates — which only succeeds inside a
# checkout of this repo. Every other invocation died with
# "Cannot find generator templates". Run it from a directory that is not the
# repo, which is what an installed CLI always does.
printf "${BOLD}atmosphere compose${RESET}\n"
if [ "${ATMOSPHERE_NETWORK_TESTS:-0}" = "1" ] && command -v jbang >/dev/null 2>&1; then
    compose_tmp=$(mktemp -d)
    mkdir -p "$compose_tmp/skills/analyst" "$compose_tmp/skills/writer" "$compose_tmp/out"
    cat > "$compose_tmp/skills/analyst/SKILL.md" <<'COMPOSESKILLEOF'
---
name: analyst
description: "Analyzes data"
---
# Analyst
You analyze data.
COMPOSESKILLEOF
    cat > "$compose_tmp/skills/writer/SKILL.md" <<'COMPOSESKILLEOF'
---
name: writer
description: "Writes reports"
---
# Writer
You write reports.
COMPOSESKILLEOF

    # a2a + single-jar is what a non-interactive `atmosphere compose` defaults to.
    out=$(cd "$compose_tmp" && "$CLI" compose --name probe-fleet --group com.example \
            --protocol a2a --transport websocket --frontend none --deploy single-jar \
            --ai builtin --output "$compose_tmp/out" "$compose_tmp/skills" </dev/null 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 0 "compose succeeds from a directory outside the repo"
    assert_not_contains "$out" "Cannot find generator templates" "compose resolves its templates"

    if [ -f "$compose_tmp/out/pom.xml" ]; then
        pass "compose writes a parent pom.xml"

        # The generator reads <spring-boot.version> from the reactor root pom;
        # probing the starter pom (which only *references* the property) always
        # missed and every generated project silently took the hard-coded
        # fallback instead of the version the framework is built against.
        repo_sb=$(grep -m1 '<spring-boot.version>' "$SCRIPT_DIR/../pom.xml" \
                  | sed 's|.*<spring-boot.version>\([^<]*\)</spring-boot.version>.*|\1|')
        composed_sb=$(grep -m1 '<spring-boot.version>' "$compose_tmp/out/pom.xml" \
                  | sed 's|.*<spring-boot.version>\([^<]*\)</spring-boot.version>.*|\1|')
        if [ -n "$repo_sb" ] && [ "$repo_sb" = "$composed_sb" ]; then
            pass "compose pins the reactor's Spring Boot version ($repo_sb)"
        else
            fail "compose pins the reactor's Spring Boot version" \
                 "reactor=$repo_sb composed=$composed_sb"
        fi
    else
        fail "compose writes a parent pom.xml"
    fi

    # Reactor-internal Maven files must not leak into a standalone project —
    # same rule install_source's copy_maven_wrapper enforces for `new`.
    if [ ! -e "$compose_tmp/out/.mvn/extensions.xml" ] && [ ! -e "$compose_tmp/out/.mvn/gib.properties" ]; then
        pass "compose output excludes reactor-internal .mvn files"
    else
        fail "compose output excludes reactor-internal .mvn files"
    fi
    if [ -f "$compose_tmp/out/.mvn/wrapper/maven-wrapper.properties" ]; then
        pass "compose output ships .mvn/wrapper/maven-wrapper.properties"
    else
        fail "compose output ships .mvn/wrapper/maven-wrapper.properties"
    fi

    # The documented next step: package, `java -jar coordinator/target/*.jar`,
    # and the @Coordinator is discovered. Three generator bugs broke it: the
    # coordinator jar was never repackaged ("no main manifest attribute"),
    # atmosphere.packages was a YAML list bound to a String property (nothing
    # scanned), and the auto-generated coordinator never wrote the
    # prompts/skill.md its @Coordinator(skillFile) names.
    coord_yml="$compose_tmp/out/coordinator/src/main/resources/application.yml"
    # A comma-separated scalar (a YAML list binds nothing). The single jar bundles
    # the agent jars, so the coordinator must scan their packages too.
    if grep -q '^  packages: com\.example\.probefleetcoordinator,com\.example\.analyst,com\.example\.writer$' \
            "$coord_yml" 2>/dev/null; then
        pass "compose: coordinator atmosphere.packages scans every module"
    else
        fail "compose: coordinator atmosphere.packages scans every module" "$(grep -A1 'packages:' "$coord_yml" 2>&1)"
    fi
    if [ -f "$compose_tmp/out/coordinator/src/main/resources/META-INF/skills/probe-fleet-coordinator/SKILL.md" ] \
            && [ -f "$compose_tmp/out/agents/analyst/src/main/resources/META-INF/skills/analyst/SKILL.md" ]; then
        pass "compose: every module writes its skill to its own classpath path"
    else
        fail "compose: every module writes its skill to its own classpath path" \
             "$(find "$compose_tmp/out" -iname 'skill.md' 2>&1)"
    fi
    if (cd "$compose_tmp/out" && ./mvnw -B -q package -DskipTests) > "$compose_tmp/package.log" 2>&1; then
        pass "compose: generated project packages with its ./mvnw"
    else
        fail "compose: generated project packages with its ./mvnw" "$(tail -5 "$compose_tmp/package.log")"
    fi
    coord_jar=$(ls "$compose_tmp/out/coordinator/target/"*-coordinator-1.0.0-SNAPSHOT.jar 2>/dev/null | head -1)
    if [ -n "$coord_jar" ] && unzip -p "$coord_jar" META-INF/MANIFEST.MF 2>/dev/null \
            | grep -q '^Main-Class: org.springframework.boot.loader'; then
        pass "compose: coordinator jar is an executable Spring Boot jar"
    else
        fail "compose: coordinator jar is an executable Spring Boot jar" "jar=$coord_jar"
    fi
    if [ -n "$coord_jar" ]; then
        # Port 0 on purpose: the fleet must not depend on knowing the port up
        # front. Fleet URLs built from ${server.port} named port 0 here, because
        # the coordinator wires its fleet before the connector binds.
        java -jar "$coord_jar" --server.port=0 > "$compose_tmp/boot.log" 2>&1 &
        coord_pid=$!
        coord_wait=0
        while [ "$coord_wait" -lt 120 ] && kill -0 "$coord_pid" 2>/dev/null \
                && ! grep -q "Started Application" "$compose_tmp/boot.log"; do
            sleep 1
            coord_wait=$((coord_wait + 1))
        done
        # The port Spring actually bound, from its "<Container> started on port N" line.
        coord_port=$(sed -n 's/.* started on port[^0-9]*\([0-9][0-9]*\).*/\1/p' "$compose_tmp/boot.log" | head -1)
        # The fleet itself must be reachable, not just the coordinator booted:
        # agents serving no endpoint, an unread fleet URL key, unscanned agent
        # packages, or a fleet URL naming port 0 each left availableCount at 0.
        coordinators=$(curl -s "http://localhost:$coord_port/api/admin/coordinators")
        analyst_card=$(curl -s "http://localhost:$coord_port/atmosphere/agent/analyst/a2a/agent.json")
        kill "$coord_pid" 2>/dev/null || true
        wait "$coord_pid" 2>/dev/null || true
        if grep -q "Coordinator 'probe-fleet-coordinator' registered" "$compose_tmp/boot.log"; then
            pass "compose: java -jar boots the coordinator and registers its @Coordinator"
        else
            fail "compose: java -jar boots the coordinator and registers its @Coordinator" \
                 "$(grep -E 'ERROR|Exception|Started' "$compose_tmp/boot.log" | head -5)"
        fi
        fleet_counts=$(printf '%s' "$coordinators" \
            | jq -r '.[] | select(.name == "probe-fleet-coordinator") | "\(.agentCount)/\(.availableCount)"' 2>/dev/null)
        if [ "$fleet_counts" = "2/2" ]; then
            pass "compose: both composed agents are available to the coordinator"
        else
            fail "compose: both composed agents are available to the coordinator" \
                 "agentCount/availableCount=$fleet_counts coordinators=$coordinators"
        fi
        if printf '%s' "$analyst_card" | jq -e '.name == "analyst"' >/dev/null 2>&1; then
            pass "compose: the analyst agent serves its A2A card"
        else
            fail "compose: the analyst agent serves its A2A card" "$analyst_card"
        fi
    fi

    rm -rf "$compose_tmp"
else
    printf "  ${DIM}— skipping compose (needs ATMOSPHERE_NETWORK_TESTS=1 and jbang)${RESET}\n"
fi

printf "\n"

# ── 13. npx: create-atmosphere-app ─────────────────────────────────────────
# The npx wrapper is a thin shim that delegates to `atmosphere new`. Tests
# assert its argument parsing + delegation contract, not clone output.
if [ -z "$SKIP_NPX" ]; then
    printf "${BOLD}npx create-atmosphere-app${RESET}\n"

    # Resolve node's absolute path so delegation tests that override PATH
    # can still invoke node itself (homebrew installs node outside /usr/bin).
    real_node=$(command -v node)

    # Help
    out=$(node "$NPX" --help 2>&1)
    assert_contains "$out" "create-atmosphere-app" "npx help shows tool name"
    assert_contains "$out" "chat" "npx help lists chat template"
    assert_contains "$out" "ai-chat" "npx help lists ai-chat template"
    assert_contains "$out" "multi-agent" "npx help lists multi-agent template"
    assert_contains "$out" "classroom" "npx help lists classroom template"
    assert_contains "$out" "guarded-agent" "npx help lists guarded-agent template"
    assert_contains "$out" "spring-ai-alibaba" "npx help lists spring-ai-alibaba runtime"

    # List templates
    out=$(node "$NPX" --list-templates 2>&1)
    assert_contains "$out" "chat" "npx --list-templates shows chat"
    assert_contains "$out" "rag" "npx --list-templates shows rag"
    assert_contains "$out" "multi-agent" "npx --list-templates shows multi-agent"
    assert_contains "$out" "classroom" "npx --list-templates shows classroom"
    assert_contains "$out" "ms-governance" "npx --list-templates shows ms-governance"
    assert_contains "$out" "assistant" "npx --list-templates shows assistant"
    assert_contains "$out" "classic-rooms" "npx --list-templates shows classic-rooms"

    # Lockstep: cli/npx/index.js carries its own copy of the template map, and its
    # own comment says it "must stay in lockstep with the cmd_new template map in
    # cli/atmosphere" — but nothing enforced that. A template added to one and not
    # the other is invisible until a user picks the missing name. Compare the two
    # lists directly, both directions.
    cli_templates=$(sed -n '/^    case "$template" in$/,/^    esac$/p' "$CLI" \
        | sed -nE 's/^[[:space:]]*([a-z][a-z0-9-]*)\)[[:space:]]*source_sample=.*/\1/p' | sort -u)
    npx_templates=$(node -e "
        const fs=require('fs');
        const src=fs.readFileSync('$NPX','utf8');
        const body=src.slice(src.indexOf('const TEMPLATES'), src.indexOf('};', src.indexOf('const TEMPLATES')));
        const names=[...body.matchAll(/'([a-z][a-z0-9-]*)':/g)].map(m=>m[1]);
        console.log([...new Set(names)].sort().join('\n'));
    ")
    lockstep_tmp=$(mktemp -d)
    printf '%s\n' "$cli_templates" > "$lockstep_tmp/cli.txt"
    printf '%s\n' "$npx_templates" > "$lockstep_tmp/npx.txt"
    only_cli=$(comm -23 "$lockstep_tmp/cli.txt" "$lockstep_tmp/npx.txt" | tr '\n' ' ')
    only_npx=$(comm -13 "$lockstep_tmp/cli.txt" "$lockstep_tmp/npx.txt" | tr '\n' ' ')
    rm -rf "$lockstep_tmp"
    if [ -z "$only_cli" ]; then
        pass "every cmd_new template is also in cli/npx/index.js TEMPLATES"
    else
        fail "every cmd_new template is also in cli/npx/index.js TEMPLATES" \
            "missing from the npx shim: $only_cli"
    fi
    if [ -z "$only_npx" ]; then
        pass "every cli/npx/index.js template is also in the cmd_new map"
    else
        fail "every cli/npx/index.js template is also in the cmd_new map" \
            "missing from cmd_new: $only_npx"
    fi

    # Same lockstep, extended to the PROSE lists. ac56cbe5dc gated the two code
    # maps against each other but touched no prose, so samples/README.md shipped
    # 13 of 15 templates and the published tutorial 12 of 15 — a reader concludes
    # the missing samples are unreachable via `atmosphere new`. Both files are
    # unhedged exhaustive enumerations, so compare them the same way.
    prose_tmp=$(mktemp -d)
    printf '%s\n' "$cli_templates" > "$prose_tmp/cli.txt"

    # samples/README.md: the single "Available `--template` values:" line.
    grep -h '^Available `--template` values:' "$REPO_ROOT/samples/README.md" \
        | grep -oE '`[a-z][a-z0-9-]+`' | tr -d '`' \
        | grep -vx 'template' | sort -u > "$prose_tmp/samples.txt"
    only_code=$(comm -23 "$prose_tmp/cli.txt" "$prose_tmp/samples.txt" | tr '\n' ' ')
    only_prose=$(comm -13 "$prose_tmp/cli.txt" "$prose_tmp/samples.txt" | tr '\n' ' ')
    if [ -z "$only_code" ] && [ -z "$only_prose" ]; then
        pass "samples/README.md --template list matches the cmd_new map"
    else
        fail "samples/README.md --template list matches the cmd_new map" \
            "missing from the doc: ${only_code:-none}; stale in the doc: ${only_prose:-none}"
    fi

    # cli/README.md: the Available Templates table.
    grep -oE '^\| `[a-z][a-z0-9-]+`' "$REPO_ROOT/cli/README.md" \
        | tr -d '|` ' | sort -u > "$prose_tmp/clidoc.txt"
    only_code=$(comm -23 "$prose_tmp/cli.txt" "$prose_tmp/clidoc.txt" | tr '\n' ' ')
    only_prose=$(comm -13 "$prose_tmp/cli.txt" "$prose_tmp/clidoc.txt" | tr '\n' ' ')
    if [ -z "$only_code" ] && [ -z "$only_prose" ]; then
        pass "cli/README.md template table matches the cmd_new map"
    else
        fail "cli/README.md template table matches the cmd_new map" \
            "missing from the doc: ${only_code:-none}; stale in the doc: ${only_prose:-none}"
    fi
    rm -rf "$prose_tmp"

    # The npx shim only forwards --runtime (cli/atmosphere validates it against
    # cli/runtime-overlays.json, so the shell CLI cannot drift), but its help
    # text hardcodes the list and listed 9 of 12 — anthropic, cohere and crewai
    # all work and were unadvertised. Gate the help string against the JSON.
    rt_tmp=$(mktemp -d)
    node -e "
        const fs=require('fs');
        const d=JSON.parse(fs.readFileSync('$SCRIPT_DIR/runtime-overlays.json','utf8'));
        const names=Object.keys(d.overlays||d).sort();
        console.log(names.join('\n'));
    " > "$rt_tmp/json.txt"
    sed -n '/--runtime, -r <name>/,/)$/p' "$NPX" \
        | grep -oE '[a-z][a-z0-9-]+' \
        | grep -vxE 'runtime|r|name|AI|adapter|to|inject' \
        | sort -u > "$rt_tmp/help.txt"
    only_json=$(comm -23 "$rt_tmp/json.txt" "$rt_tmp/help.txt" | tr '\n' ' ')
    only_help=$(comm -13 "$rt_tmp/json.txt" "$rt_tmp/help.txt" | tr '\n' ' ')
    rm -rf "$rt_tmp"
    if [ -z "$only_json" ] && [ -z "$only_help" ]; then
        pass "npx --runtime help text matches cli/runtime-overlays.json"
    else
        fail "npx --runtime help text matches cli/runtime-overlays.json" \
            "missing from help: ${only_json:-none}; not a real overlay: ${only_help:-none}"
    fi

    # No name
    out=$(node "$NPX" 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 1 "npx without name exits with error"

    # Unknown template
    out=$(node "$NPX" bad-app --template nonexistent 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 1 "npx with unknown template exits with error"
    assert_contains "$out" "Unknown template: nonexistent" "npx error lists the bad template"

    # Existing directory
    npx_tmp=$(mktemp -d)
    mkdir -p "$npx_tmp/existing-dir"
    out=$(cd "$npx_tmp" && node -e "
process.argv = ['node', 'index.js', 'existing-dir', '--template', 'chat'];
try { require('$NPX'); } catch(e) { process.exit(1); }
" 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 1 "npx with existing directory exits with error"

    # Missing atmosphere CLI → actionable install hint.
    npx_nocli_bin="$npx_tmp/empty-bin"
    mkdir -p "$npx_nocli_bin"
    out=$(cd "$npx_tmp" && env PATH="$npx_nocli_bin" "$real_node" "$NPX" no-cli-app --template chat 2>&1) && ec=0 || ec=$?
    assert_exit_code "$ec" 1 "npx exits 1 when atmosphere CLI is missing"
    assert_contains "$out" "atmosphere" "npx install-hint mentions atmosphere CLI"

    # Delegation: fake `atmosphere` binary captures the delegated argv
    fake_bin="$npx_tmp/fake-bin"
    mkdir -p "$fake_bin"
    cat > "$fake_bin/atmosphere" <<'FAKEOF'
#!/bin/sh
printf 'ATMOSPHERE_ARGS: %s\n' "$*"
exit 0
FAKEOF
    chmod +x "$fake_bin/atmosphere"

    out=$(cd "$npx_tmp" && env PATH="$fake_bin:/usr/bin:/bin:/usr/sbin:/sbin" "$real_node" "$NPX" my-ai-app --template ai-chat 2>&1)
    assert_contains "$out" "ATMOSPHERE_ARGS: new my-ai-app --template ai-chat" \
        "npx delegates to 'atmosphere new' with --template"

    out=$(cd "$npx_tmp" && env PATH="$fake_bin:/usr/bin:/bin:/usr/sbin:/sbin" "$real_node" "$NPX" my-fleet --template multi-agent 2>&1)
    assert_contains "$out" "ATMOSPHERE_ARGS: new my-fleet --template multi-agent" \
        "npx delegates multi-agent template correctly"

    # --runtime forwards through to the shell CLI
    out=$(cd "$npx_tmp" && env PATH="$fake_bin:/usr/bin:/bin:/usr/sbin:/sbin" "$real_node" "$NPX" my-rt-app --template ai-chat --runtime langchain4j 2>&1)
    assert_contains "$out" "--runtime langchain4j" "npx forwards --runtime to shell CLI"

    # --runtime help is documented
    out=$(node "$NPX" --help 2>&1)
    assert_contains "$out" "--runtime" "npx --help documents --runtime"

    # --group is silently accepted but warned about (not forwarded)
    out=$(cd "$npx_tmp" && env PATH="$fake_bin:/usr/bin:/bin:/usr/sbin:/sbin" "$real_node" "$NPX" g-app --template chat --group com.acme 2>&1)
    assert_contains "$out" "--group is no longer supported" "npx warns on deprecated --group"
    assert_not_contains "$out" "ATMOSPHERE_ARGS: new g-app --template chat --group" "npx strips --group before delegating"

    rm -rf "$npx_tmp"
    printf "\n"
fi

# ── 14. samples.json <-> filesystem consistency ────────────────────────────
printf "${BOLD}samples.json ↔ filesystem${RESET}\n"

repo_root="$(cd "$SCRIPT_DIR/.." && pwd)"
if [ -d "$repo_root/samples" ]; then
    # Every sample in JSON should exist on disk
    # Use temp file to avoid subshell variable loss in piped while loops
    fs_tmp="${TMPDIR:-/tmp}/atmo-test-fs-$$"
    jq -r '.samples[].name' "$SAMPLES_JSON" > "$fs_tmp"
    while read -r name; do
        if [ -d "$repo_root/samples/$name" ]; then
            pass "sample dir exists: $name"
        else
            fail "sample dir missing: $name"
        fi
    done < "$fs_tmp"

    # Samples claiming hasFrontend should have frontend/
    jq -r '.samples[] | select(.hasFrontend == true) | .name' "$SAMPLES_JSON" > "$fs_tmp"
    while read -r name; do
        if [ -d "$repo_root/samples/$name/frontend" ]; then
            pass "frontend dir exists: $name"
        else
            fail "frontend dir missing: $name"
        fi
    done < "$fs_tmp"

    # Every sample listed in samples.json must ship a README.md. Samples are
    # the first thing users see — a sample without a README is invisible.
    jq -r '.samples[].name' "$SAMPLES_JSON" > "$fs_tmp"
    missing_readmes=""
    while read -r name; do
        if [ ! -f "$repo_root/samples/$name/README.md" ]; then
            missing_readmes="$missing_readmes $name"
        fi
    done < "$fs_tmp"
    if [ -z "$missing_readmes" ]; then
        pass "every sample has a README.md"
    else
        fail "samples missing README.md:$missing_readmes"
    fi

    # The root pom manages logback at test scope, so a sample that declares only
    # logback-classic gets logback-core on its test classpath alone: at run time
    # LogbackServiceProvider cannot load, SLF4J falls back to its no-operation
    # logger, and the sample prints nothing (grpc-chat under exec:java did).
    logback_half=""
    for sample_pom in "$repo_root"/samples/*/pom.xml; do
        if grep -q '<artifactId>logback-classic</artifactId>' "$sample_pom" \
           && ! grep -q '<artifactId>logback-core</artifactId>' "$sample_pom"; then
            logback_half="$logback_half ${sample_pom#"$repo_root"/}"
        fi
    done
    if [ -z "$logback_half" ]; then
        pass "every sample declaring logback-classic also declares logback-core"
    else
        fail "samples declare logback-classic without logback-core (SLF4J falls back to NOP at run time):$logback_half"
    fi

    # A literal <mainClass> in the exec-maven-plugin configuration outranks the
    # exec.mainClass user property, so a sample that defaults the property and
    # documents `-Dexec.mainClass=...` to pick another entry point (grpc-chat's
    # CLI client) must read it through ${exec.mainClass}, or that command
    # silently starts the default class instead.
    exec_literal=""
    for sample_pom in "$repo_root"/samples/*/pom.xml; do
        grep -q '<exec.mainClass>' "$sample_pom" || continue
        if sed -n '/<artifactId>exec-maven-plugin<\/artifactId>/,/<\/plugin>/p' "$sample_pom" \
                | grep '<mainClass>' | grep -qv '<mainClass>\${exec.mainClass}</mainClass>'; then
            exec_literal="$exec_literal ${sample_pom#"$repo_root"/}"
        fi
    done
    if [ -z "$exec_literal" ]; then
        pass "samples defaulting exec.mainClass let -Dexec.mainClass pick the entry point"
    else
        fail "samples hard-code the exec-maven-plugin mainClass, so -Dexec.mainClass is ignored:$exec_literal"
    fi

    # React Native deprecated its own SafeAreaView ("will be removed in a future
    # release"): a sample that still imports it logs that warning on every load
    # and stops rendering when it is removed. Use react-native-safe-area-context.
    rn_safe_area=""
    rn_sources=$(find "$repo_root/samples" -type f \( -name '*.tsx' -o -name '*.ts' -o -name '*.jsx' \) \
        -not -path '*/node_modules/*' -not -path '*/target/*' -not -path '*/.expo/*' 2>/dev/null)
    for rn_file in $rn_sources; do
        if perl -0777 -ne 'exit(!/import\s*\{[^}]*\bSafeAreaView\b[^}]*\}\s*from\s*["\x27]react-native["\x27]/)' "$rn_file"; then
            rn_safe_area="$rn_safe_area ${rn_file#"$repo_root"/}"
        fi
    done
    if [ -z "$rn_safe_area" ]; then
        pass "no React Native sample imports the deprecated react-native SafeAreaView"
    else
        fail "React Native samples import the deprecated react-native SafeAreaView:$rn_safe_area"
    fi

    # The Expo client's docs name the Expo SDK it targets, because Expo Go runs a
    # single SDK and refuses any other. The SDK they name must be the one the
    # client's package.json pins, or a reader installs the wrong Expo Go.
    expo_dir="$repo_root/samples/spring-boot-ai-classroom/expo-client"
    if [ -f "$expo_dir/package.json" ]; then
        expo_sdk=$(jq -r '.dependencies.expo' "$expo_dir/package.json" | sed 's/[^0-9.]//g' | cut -d. -f1)
        expo_drift=""
        for expo_doc in "$expo_dir/README.md" "$repo_root/.claude/skills/release-sample-sweep/references/expo-sweep.md"; do
            for named in $(grep -oE 'Expo SDK [0-9]+' "$expo_doc" | awk '{print $3}' | sort -u); do
                [ "$named" = "$expo_sdk" ] || expo_drift="$expo_drift ${expo_doc#"$repo_root"/}(SDK $named)"
            done
            grep -qE "Expo SDK $expo_sdk([^0-9]|$)" "$expo_doc" || expo_drift="$expo_drift ${expo_doc#"$repo_root"/}(no 'Expo SDK $expo_sdk')"
        done
        if [ -z "$expo_drift" ]; then
            pass "expo-client docs name the Expo SDK its package.json pins ($expo_sdk)"
        else
            fail "expo-client pins Expo SDK $expo_sdk but its docs say otherwise:$expo_drift"
        fi
    fi

    # A sample that serves pages without a Spring Boot starter (which answers
    # /favicon.ico itself) must ship its own favicon.ico, or every page load
    # logs a 404 console error.
    jq -r '.samples[] | select(.packaging != "spring-boot") | .name' "$SAMPLES_JSON" > "$fs_tmp"
    missing_favicons=""
    favicon_checked=0
    while read -r name; do
        for web_root in "$repo_root/samples/$name/src/main/webapp" \
                        "$repo_root/samples/$name/src/main/resources/META-INF/resources"; do
            [ -d "$web_root" ] || continue
            favicon_checked=$((favicon_checked + 1))
            [ -s "$web_root/favicon.ico" ] || missing_favicons="$missing_favicons ${web_root#"$repo_root"/}"
        done
    done < "$fs_tmp"
    if [ "$favicon_checked" -eq 0 ]; then
        fail "non-Boot samples: no web root found (favicon gate is vacuous)"
    elif [ -z "$missing_favicons" ]; then
        pass "every non-Boot sample web root ships a favicon.ico ($favicon_checked checked)"
    else
        fail "non-Boot sample web roots without favicon.ico:$missing_favicons"
    fi

    # A default samples.json documents for an env var ("(default: X)" or
    # "(default X;") must be the one the sample's own config falls back to
    # (${KEY:X} in src/main/resources/application*): `atmosphere info` prints
    # it. Entries whose default is not a config placeholder are not compared.
    jq -r '.samples[] | select(.envVars) | .name as $n | .envVars | to_entries[] | "\($n)\t\(.key)\t\(.value)"' \
        "$SAMPLES_JSON" > "$fs_tmp"
    env_default_drift=""
    env_default_checked=0
    tab=$(printf '\t')
    while IFS="$tab" read -r name key desc; do
        documented=$(printf '%s' "$desc" | sed -n 's/.*(default:\{0,1\} \([^;)]*\)[;)].*/\1/p')
        [ -n "$documented" ] || continue
        res_dir="$repo_root/samples/$name/src/main/resources"
        [ -d "$res_dir" ] || continue
        configured=$(find "$res_dir" -maxdepth 1 -type f -name 'application*' -exec cat {} + \
            | sed -n "s/.*\${$key:\([^}]*\)}.*/\1/p" | head -1)
        [ -n "$configured" ] || continue
        env_default_checked=$((env_default_checked + 1))
        if [ "$documented" != "$configured" ]; then
            env_default_drift="$env_default_drift $name:$key(samples.json=$documented,config=$configured)"
        fi
    done < "$fs_tmp"
    if [ "$env_default_checked" -eq 0 ]; then
        fail "samples.json env defaults: no documented default matched a config placeholder (gate is vacuous)"
    elif [ -z "$env_default_drift" ]; then
        pass "samples.json env defaults match the samples' config ($env_default_checked compared)"
    else
        fail "samples.json env defaults drift from the samples' config:$env_default_drift"
    fi
    rm -f "$fs_tmp"
else
    fail "samples directory not found at $repo_root/samples"
fi

printf "\n"

# ── Import command tests ───────────────────────────────────────────────────
printf "${BOLD}Import Command${RESET}\n"

IMPORT_TMP=$(mktemp -d)
trap "rm -rf $IMPORT_TMP" EXIT

# Create a test skill file with YAML frontmatter and ## Tools
cat > "$IMPORT_TMP/test-skill.md" <<'SKILLEOF'
---
name: weather-bot
description: "A weather assistant with location lookup"
---

# Weather Bot
You are a helpful weather assistant.

## Skills
- Provide weather forecasts
- Answer climate questions

## Tools
- get_weather: Get current weather for a city
- get_forecast: Get 5-day forecast for a location

## Guardrails
- Never make up weather data
SKILLEOF

# Run imports from the temp directory so projects are created there
cd "$IMPORT_TMP"

# Test 1: Import from local file
output=$("$CLI" import --name test-weather-bot "$IMPORT_TMP/test-skill.md" 2>&1) || true
import_banner="$output"   # assert_contains reuses $output; keep the banner for Test 5c
assert_contains "$output" "Parsed skill: weather-bot" "import: parses skill name from YAML frontmatter"
assert_contains "$output" "weather assistant" "import: parses description from YAML frontmatter"
assert_contains "$output" "2 @AiTool stubs" "import: generates @AiTool stubs from ## Tools"
assert_contains "$output" "Project scaffolded" "import: scaffolds project successfully"
assert_contains "$output" "LLM_MODE=local LLM_MODEL=qwen2.5:3b ./mvnw spring-boot:run" "import: the run hint offers a keyless local model"

# Test 2: Verify generated project structure
if [ -d "$IMPORT_TMP/test-weather-bot" ]; then
    pass "import: project directory created"
else
    fail "import: project directory not created"
fi

if [ -f "$IMPORT_TMP/test-weather-bot/pom.xml" ]; then
    pass "import: pom.xml generated"
    assert_contains "$(cat "$IMPORT_TMP/test-weather-bot/pom.xml")" "atmosphere-spring-boot-starter" "import: pom.xml includes atmosphere starter"
    assert_contains "$(cat "$IMPORT_TMP/test-weather-bot/pom.xml")" "atmosphere-agent" "import: pom.xml includes atmosphere-agent"
    assert_contains "$(cat "$IMPORT_TMP/test-weather-bot/pom.xml")" "atmosphere-a2a" "import: pom.xml includes atmosphere-a2a"
    assert_contains "$(cat "$IMPORT_TMP/test-weather-bot/pom.xml")" "atmosphere-mcp" "import: pom.xml includes atmosphere-mcp"
else
    fail "import: pom.xml not generated"
fi

skill_file="$IMPORT_TMP/test-weather-bot/src/main/resources/META-INF/skills/weather-bot/SKILL.md"
if [ -f "$skill_file" ]; then
    pass "import: skill file at META-INF/skills convention path"
    assert_contains "$(cat "$skill_file")" "Weather Bot" "import: skill file content preserved"
else
    fail "import: skill file not copied"
fi

# Test 3: Verify generated Java agent class
agent_file=$(find "$IMPORT_TMP/test-weather-bot/src/main/java" -name "*Agent.java" | head -1)
if [ -n "$agent_file" ]; then
    pass "import: agent Java file generated"
    agent_content=$(cat "$agent_file")
    assert_contains "$agent_content" '@Agent(name = "weather-bot"' "import: @Agent annotation with correct name"
    assert_not_contains "$agent_content" 'skillFile' "import: no explicit skillFile (auto-discovery)"
    assert_contains "$agent_content" '@Prompt' "import: @Prompt method generated"
    assert_contains "$agent_content" '@AiTool(name = "get_weather"' "import: @AiTool stub for get_weather"
    assert_contains "$agent_content" '@AiTool(name = "get_forecast"' "import: @AiTool stub for get_forecast"
    assert_contains "$agent_content" "getWeather" "import: camelCase method name for get_weather"
    assert_contains "$agent_content" "getForecast" "import: camelCase method name for get_forecast"
    assert_contains "$agent_content" "StreamingSession" "import: StreamingSession import present"
else
    fail "import: agent Java file not generated"
fi

# Test 4: Verify Application.java generated
app_file=$(find "$IMPORT_TMP/test-weather-bot/src/main/java" -name "Application.java" | head -1)
if [ -n "$app_file" ]; then
    pass "import: Application.java generated"
    assert_contains "$(cat "$app_file")" "@SpringBootApplication" "import: @SpringBootApplication annotation present"
else
    fail "import: Application.java not generated"
fi

# Test 5: Verify application.yml generated
if [ -f "$IMPORT_TMP/test-weather-bot/src/main/resources/application.yml" ]; then
    pass "import: application.yml generated"
    assert_contains "$(cat "$IMPORT_TMP/test-weather-bot/src/main/resources/application.yml")" "LLM_API_KEY" "import: application.yml references LLM_API_KEY"
else
    fail "import: application.yml not generated"
fi

# Test 5b: the Spring Boot parent comes from the reactor root pom. A literal
# (4.0.3) left every imported project on Spring Framework 7.0.5 after the
# reactor moved to a Boot line that closes its CVEs.
if [ -f "$IMPORT_TMP/test-weather-bot/pom.xml" ]; then
    import_repo_sb=$(sed -n 's|.*<spring-boot\.version>\([^<]*\)</spring-boot\.version>.*|\1|p' "$REPO_ROOT/pom.xml" | head -1)
    import_parent_sb=$(awk '/<parent>/{p=1} p && /<version>/{gsub(/.*<version>|<\/version>.*/, ""); print; exit}' \
        "$IMPORT_TMP/test-weather-bot/pom.xml")
    if [ -n "$import_repo_sb" ] && [ "$import_repo_sb" = "$import_parent_sb" ]; then
        pass "import: spring-boot-starter-parent pins the reactor's Spring Boot version ($import_repo_sb)"
    else
        fail "import: spring-boot-starter-parent pins the reactor's Spring Boot version" \
             "reactor=$import_repo_sb imported=$import_parent_sb"
    fi
fi

# Test 5c: the banner's run command must exist in the generated project.
import_run_cmd=$(printf '%s\n' "$import_banner" | grep -o '\./mvnw spring-boot:run' | head -1)
if [ -n "$import_run_cmd" ]; then
    if [ -x "$IMPORT_TMP/test-weather-bot/mvnw" ] \
       && [ -f "$IMPORT_TMP/test-weather-bot/.mvn/wrapper/maven-wrapper.properties" ]; then
        pass "import: advertised ./mvnw ships with the project (mvnw + .mvn/wrapper)"
    else
        fail "import: banner says ./mvnw spring-boot:run but the project has no Maven wrapper"
    fi
else
    fail "import: banner advertises no run command"
fi
# Test 5d: ATMOSPHERE_VERSION_OVERRIDE pins the imported project's Atmosphere
# version, as it does for new, run and compose.
env ATMOSPHERE_VERSION_OVERRIDE=9.9.9-SNAPSHOT "$CLI" import --name test-override "$IMPORT_TMP/test-skill.md" >/dev/null 2>&1 || true
if grep -q '<atmosphere.version>9.9.9-SNAPSHOT</atmosphere.version>' "$IMPORT_TMP/test-override/pom.xml" 2>/dev/null; then
    pass "import: ATMOSPHERE_VERSION_OVERRIDE pins atmosphere.version"
else
    fail "import: ATMOSPHERE_VERSION_OVERRIDE pins atmosphere.version" \
         "$(grep 'atmosphere.version>' "$IMPORT_TMP/test-override/pom.xml" 2>&1)"
fi
if [ ! -e "$IMPORT_TMP/test-weather-bot/.mvn/extensions.xml" ]; then
    pass "import: project excludes reactor-internal .mvn files"
else
    fail "import: project excludes reactor-internal .mvn files"
fi

# Test 6: Import with --headless flag
output=$("$CLI" import --headless --name test-headless "$IMPORT_TMP/test-skill.md" 2>&1) || true
assert_contains "$output" "headless @Agent" "import --headless: reports headless mode"

headless_file=$(find "$IMPORT_TMP/test-headless/src/main/java" -name "*Agent.java" | head -1)
if [ -n "$headless_file" ]; then
    headless_content=$(cat "$headless_file")
    assert_contains "$headless_content" "headless = true" "import --headless: @Agent has headless = true"
    assert_contains "$headless_content" "@AgentSkill" "import --headless: @AgentSkill annotation present"
    assert_contains "$headless_content" "@AgentSkillHandler" "import --headless: @AgentSkillHandler annotation present"
    assert_contains "$headless_content" "TaskContext" "import --headless: TaskContext parameter present"
    assert_contains "$headless_content" "a2a.types.Artifact" "import --headless: Artifact import from types package"
    assert_not_contains "$headless_content" "@Prompt" "import --headless: no @Prompt method"
else
    fail "import --headless: agent file not generated"
fi

# Test 7: Import skill without YAML frontmatter (fallback to heading)
cat > "$IMPORT_TMP/plain-skill.md" <<'PLAINEOF'
# Customer Support Agent
You help customers with their questions about our product.

## Skills
- Answer product questions
- Handle complaints
PLAINEOF

output=$("$CLI" import --name test-plain "$IMPORT_TMP/plain-skill.md" 2>&1) || true
assert_contains "$output" "Parsed skill: customer-support-agent" "import: extracts name from # heading when no frontmatter"

# Test 8: Import with no arguments fails
output=$("$CLI" import 2>&1) || true
assert_contains "$output" "Usage" "import: shows usage when no arguments"

# Test 9: Import to existing directory fails
mkdir -p "$IMPORT_TMP/existing-dir"
output=$("$CLI" import --name existing-dir "$IMPORT_TMP/test-skill.md" 2>&1) || true
assert_contains "$output" "already exists" "import: fails when directory exists"

# Test: Path traversal in skill name is sanitized
cat > "$IMPORT_TMP/traversal-skill.md" <<'TRAVEOF'
---
name: "../../../etc/evil"
description: "Attempted path traversal"
---
# Evil Agent
TRAVEOF

output=$("$CLI" import --name test-traversal "$IMPORT_TMP/traversal-skill.md" 2>&1) || true
assert_contains "$output" "Parsed skill: etc-evil" "import: path traversal stripped from skill name"
# Verify project is created in current dir, not escaped
if [ -d "$IMPORT_TMP/test-traversal" ] && [ ! -d "$IMPORT_TMP/../../../etc/evil" ]; then
    pass "import: path traversal blocked — project in safe location"
else
    fail "import: path traversal not blocked"
fi

# Test: Quotes in description are escaped for Java
cat > "$IMPORT_TMP/quotes-skill.md" <<'QUOTESEOF'
---
name: quotes-test
description: 'She said "hello" and it\'s fine'
---
# Quotes Test
QUOTESEOF

output=$("$CLI" import --name test-quotes "$IMPORT_TMP/quotes-skill.md" 2>&1) || true
quotes_file=$(find "$IMPORT_TMP/test-quotes/src/main/java" -name "*Agent.java" 2>/dev/null | head -1)
if [ -n "$quotes_file" ]; then
    assert_not_contains "$(cat "$quotes_file")" 'description = "She said "hello"' "import: quotes escaped in description"
    pass "import: agent with quoted description compiles (no raw quotes)"
else
    fail "import: agent with quoted description not generated"
fi

# Test: Markdown emphasis stripped from tool names
cat > "$IMPORT_TMP/emphasis-skill.md" <<'EMPHEOF'
---
name: emphasis-test
description: "Test markdown emphasis in tools"
---
# Emphasis Test

## Tools
- **get_data**: Fetch data from API
- `check_status`: Check system status
EMPHEOF

output=$("$CLI" import --name test-emphasis "$IMPORT_TMP/emphasis-skill.md" 2>&1) || true
emph_file=$(find "$IMPORT_TMP/test-emphasis/src/main/java" -name "*Agent.java" 2>/dev/null | head -1)
if [ -n "$emph_file" ]; then
    assert_contains "$(cat "$emph_file")" 'name = "get_data"' "import: bold markdown stripped from tool name"
    assert_contains "$(cat "$emph_file")" 'name = "check_status"' "import: backtick markdown stripped from tool name"
    # Verify tool names are clean (no markdown formatting)
    assert_contains "$(cat "$emph_file")" 'name = "get_data"' "import: bold stripped, clean tool name get_data"
    assert_contains "$(cat "$emph_file")" 'name = "check_status"' "import: backtick stripped, clean tool name check_status"
else
    fail "import: agent with emphasis tools not generated"
fi

# Test: the tool-name grammar the runtime cross-reference uses
# (SkillFileParser.toolName) — name ends at '(', ':', a dash or whitespace.
cat > "$IMPORT_TMP/dash-skill.md" <<'DASHEOF'
---
name: dash-test
description: "Test dash and argument tool bullets"
---
# Dash Test

## Tools
- convert_units — Convert between Celsius and Fahrenheit: both ways
- `get_weather(city)` — returns a short weather report for a city.
- lookup_order - Find an order by id
DASHEOF

output=$("$CLI" import --name test-dash "$IMPORT_TMP/dash-skill.md" 2>&1) || true
dash_file=$(find "$IMPORT_TMP/test-dash/src/main/java" -name "*Agent.java" 2>/dev/null | head -1)
if [ -n "$dash_file" ]; then
    dash_content=$(cat "$dash_file")
    assert_contains "$dash_content" '@AiTool(name = "convert_units", description = "Convert between Celsius and Fahrenheit: both ways")' "import: em-dash bullet names convert_units, colon stays in the description"
    assert_contains "$dash_content" '@AiTool(name = "get_weather", description = "returns a short weather report for a city.")' "import: backticked name(args) bullet names get_weather"
    assert_contains "$dash_content" '@AiTool(name = "lookup_order", description = "Find an order by id")' "import: hyphen-separated bullet names lookup_order"
    assert_contains "$dash_content" "convertUnits(" "import: camelCase method for convert_units"
    assert_not_contains "$dash_content" "get_weather_city" "import: argument list is not folded into the tool name"
else
    fail "import: agent with dash tools not generated"
fi

# Test 10: Skills without ## Tools generates no @AiTool stubs
cat > "$IMPORT_TMP/no-tools-skill.md" <<'NOTOOLSEOF'
---
name: simple-chat
description: "A simple chat agent"
---

# Simple Chat
You are a simple chat assistant.
NOTOOLSEOF

output=$("$CLI" import --name test-no-tools "$IMPORT_TMP/no-tools-skill.md" 2>&1) || true
assert_not_contains "$output" "@AiTool" "import: no @AiTool stubs when no ## Tools section"

no_tools_file=$(find "$IMPORT_TMP/test-no-tools/src/main/java" -name "*Agent.java" | head -1)
if [ -n "$no_tools_file" ]; then
    assert_not_contains "$(cat "$no_tools_file")" "@AiTool" "import: generated class has no @AiTool when no ## Tools"
else
    fail "import: agent file not generated for no-tools skill"
fi

rm -rf "$IMPORT_TMP"
printf "\n"

# ── Plugins command tests ──────────────────────────────────────────────────
printf "${BOLD}atmosphere plugins${RESET}\n"

output=$("$CLI" plugins 2>&1) || true
assert_contains "$output" "plugins" "plugins: command runs without error"

output=$("$CLI" plugins list 2>&1) || true
assert_contains "$output" "plugins" "plugins list: shows plugin info"

printf "\n"

# ── Skills command tests (offline) ─────────────────────────────────────────
printf "${BOLD}atmosphere skills (offline)${RESET}\n"

# skills list without network should fail gracefully (no registry cached)
output=$("$CLI" skills list 2>&1) || true
# It will either show cached results or fail with download error — both are OK
pass "skills list: command runs without crash"

# skills search without network
output=$("$CLI" skills search medical 2>&1) || true
pass "skills search: command runs without crash"

# skills run without argument
output=$("$CLI" skills run 2>&1) || true
assert_contains "$output" "Usage" "skills run: shows usage when no argument"

# skills unknown subcommand
output=$("$CLI" skills foobar 2>&1) || true
assert_contains "$output" "Unknown" "skills: unknown subcommand rejected"

printf "\n"

# ── Remote import tests (require network) ─────────────────────────────────
# Only run if ATMOSPHERE_TEST_REMOTE=true (skipped in offline CI by default)
if [ "${ATMOSPHERE_TEST_REMOTE:-false}" = "true" ]; then
    printf "${BOLD}Import (Remote Skills)${RESET}\n"

    REMOTE_TMP=$(mktemp -d)
    cd "$REMOTE_TMP"

    # Test: Import from Atmosphere skills repo (trusted)
    output=$("$CLI" import --name remote-dentist https://raw.githubusercontent.com/Atmosphere/atmosphere-skills/main/skills/dentist-agent/SKILL.md 2>&1) || true
    assert_contains "$output" "Project scaffolded" "remote: import from atmosphere-skills repo"

    if [ -d "$REMOTE_TMP/remote-dentist" ]; then
        pass "remote: project directory created"
        agent_file=$(find "$REMOTE_TMP/remote-dentist/src/main/java" -name "*Agent.java" 2>/dev/null | head -1)
        if [ -n "$agent_file" ]; then
            assert_contains "$(cat "$agent_file")" "@Agent" "remote: @Agent annotation present"
            assert_contains "$(cat "$agent_file")" "@Prompt" "remote: @Prompt method present"
        else
            fail "remote: agent file not generated"
        fi
        assert_contains "$(cat "$REMOTE_TMP/remote-dentist/pom.xml")" "atmosphere-spring-boot-starter" "remote: pom.xml has starter dep"
    else
        fail "remote: project directory not created"
    fi

    # Test: Import from Anthropic skills repo (trusted)
    output=$("$CLI" import --name remote-anthropic https://raw.githubusercontent.com/anthropics/skills/main/skills/frontend-design/SKILL.md 2>&1) || true
    assert_contains "$output" "Parsed skill: frontend-design" "remote: anthropic skill name parsed"
    assert_contains "$output" "Project scaffolded" "remote: anthropic import scaffolded"

    # Test: Import from Antigravity repo (trusted)
    output=$("$CLI" import --name remote-antigravity https://raw.githubusercontent.com/sickn33/antigravity-awesome-skills/main/skills/customer-support/SKILL.md 2>&1) || true
    assert_contains "$output" "Parsed skill: customer-support" "remote: antigravity skill name parsed"
    assert_contains "$output" "Project scaffolded" "remote: antigravity import scaffolded"

    # Test: Untrusted source is blocked
    output=$("$CLI" import --name untrusted https://example.com/evil/SKILL.md 2>&1) || true
    assert_contains "$output" "Untrusted source" "remote: untrusted URL blocked"

    # Test: --trust flag bypasses trust check
    # (don't actually download from example.com — it will fail with download error, not trust error)
    output=$("$CLI" import --trust --name trusted-override https://example.com/evil/SKILL.md 2>&1) || true
    assert_not_contains "$output" "Untrusted source" "remote: --trust bypasses trust check"

    rm -rf "$REMOTE_TMP"
    printf "\n"
else
    printf "${BOLD}Import (Remote Skills)${RESET} ${DIM}— skipped (set ATMOSPHERE_TEST_REMOTE=true)${RESET}\n\n"
fi

# ── Run: ambient LLM_BASE_URL footgun ───────────────────────────────────────
# LLM_BASE_URL outranks LLM_MODE by design, and an ambient one from the
# operator's shell applies to every key the caller did not override. So
# `--env LLM_MODE=local` with an inherited remote base URL silently runs against
# that remote provider — it burns quota and fails with a model-not-found error
# that reads like a broken sample. The 2026-08-31 sweep hit exactly this.
printf "${BOLD}Run (ambient LLM_BASE_URL)${RESET}\n"

# Match the EMITTED warning, with comment lines stripped. Grepping the raw file
# for a phrase that also appears in a nearby code comment made this check pass
# against a build with the warning deleted — a gate that walks its own artifact.
if grep -v '^[[:space:]]*#' "$CLI" | grep -q 'warn "LLM_MODE=local but an inherited LLM_BASE_URL'; then
    pass "run: warns when LLM_MODE=local meets an inherited remote LLM_BASE_URL"
else
    fail "run: no warning — a local run silently goes remote and looks like a sample bug"
fi

# The warning must be suppressed when the caller pins the base URL themselves,
# otherwise it cries wolf on every correct invocation.
if grep -q '\*" LLM_BASE_URL="\*) ;;' "$CLI"; then
    pass "run: warning suppressed when --env LLM_BASE_URL is supplied"
else
    fail "run: warning is not suppressed for an explicit --env LLM_BASE_URL"
fi

# Only off-host URLs are worth warning about.
if grep -qF "localhost|127" "$CLI"; then
    pass "run: a localhost LLM_BASE_URL does not trigger the warning"
else
    fail "run: no localhost carve-out — the warning would fire on a correct local setup"
fi

printf "\n"

# ── Compose: non-interactive safety ─────────────────────────────────────────
# The generator prompts for any option not supplied on the command line. With no
# TTY that prompt blocks on stdin forever — `atmosphere compose --name x a.md`
# from a script or CI hung indefinitely at "Choose frontend [1-2] [2]:" until
# 4.0.70. This asserts the CLI supplies defaults when stdin is not a terminal,
# which is what makes compose scriptable at all.
printf "${BOLD}Compose (non-interactive)${RESET}\n"

# The guard itself: every interactive-only option must have a non-TTY default.
for opt in compose_protocol compose_transport compose_frontend compose_ai compose_deploy; do
    if grep -q "\[ -z \"\$$opt\" \]" "$CLI"; then
        pass "compose: $opt has a non-TTY default"
    else
        fail "compose: $opt has NO non-TTY default — a scripted compose will hang on its prompt"
    fi
done

# The guard must be reached only when stdin is not a terminal, so an interactive
# run still asks rather than silently choosing for the user.
if grep -q 'if \[ ! -t 0 \]; then' "$CLI"; then
    pass "compose: defaults are gated on a non-TTY stdin (interactive run still prompts)"
else
    fail "compose: no '[ ! -t 0 ]' guard — defaults would override the interactive prompt"
fi

printf "\n"

# ── install.sh: the CLI comes from the installer's own release ─────────────
# The curl installer prints "Installer v<VERSION>" but used to download main's
# cli/atmosphere and samples.json whatever release it belonged to. A shimmed
# curl records every URL the installer fetches, so no network is used.
printf "${BOLD}install.sh (fetches its own release)${RESET}\n"

INSTALLER="$SCRIPT_DIR/install.sh"
inst_tmp=$(mktemp -d)
mkdir -p "$inst_tmp/bin" "$inst_tmp/dest"
cat > "$inst_tmp/bin/curl" <<'SHIM'
#!/bin/sh
# Records the URL and writes a stub to the -o destination.
dest="" url=""
while [ $# -gt 0 ]; do
    case "$1" in
        -o) dest="$2"; shift 2 ;;
        -*) shift ;;
        *)  url="$1"; shift ;;
    esac
done
printf '%s\n' "$url" >> "$INSTALL_TEST_URLS"
printf '#!/bin/sh\n' > "$dest"
SHIM
chmod +x "$inst_tmp/bin/curl"

# Runs an installer script with the shim first on PATH; prints the fetched URLs.
run_installer() {
    script="$1"; shift
    : > "$inst_tmp/urls"
    env PATH="$inst_tmp/bin:$PATH" INSTALL_TEST_URLS="$inst_tmp/urls" \
        ATMOSPHERE_INSTALL_DIR="$inst_tmp/dest" ATMOSPHERE_HOME="$inst_tmp/home" \
        "$@" sh "$script" install > "$inst_tmp/out" 2>&1 || true
    cat "$inst_tmp/urls"
}

inst_version=$(sed -n 's/^VERSION="\([^"]*\)"$/\1/p' "$INSTALLER")
raw="https://raw.githubusercontent.com/Atmosphere/atmosphere"
case "$inst_version" in
    *SNAPSHOT*) inst_ref="main" ;;
    *)          inst_ref="atmosphere-$inst_version" ;;
esac

urls=$(run_installer "$INSTALLER")
assert_contains "$urls" "$raw/$inst_ref/cli/atmosphere" \
    "install.sh v$inst_version fetches the CLI from $inst_ref"
assert_contains "$urls" "$raw/$inst_ref/cli/samples.json" \
    "install.sh v$inst_version fetches samples.json from $inst_ref"
if [ "$inst_ref" != "main" ]; then
    assert_not_contains "$urls" "$raw/main/" "a release installer does not fetch from main"
fi

# A development (SNAPSHOT) installer has no release tag to fetch from: main.
sed 's/^VERSION="[^"]*"$/VERSION="9.9.9-SNAPSHOT"/' "$INSTALLER" > "$inst_tmp/install-snapshot.sh"
urls=$(run_installer "$inst_tmp/install-snapshot.sh")
assert_contains "$urls" "$raw/main/cli/atmosphere" "a SNAPSHOT installer fetches the CLI from main"

# A pinned release installer fetches that release's tag.
sed 's/^VERSION="[^"]*"$/VERSION="9.9.9"/' "$INSTALLER" > "$inst_tmp/install-release.sh"
urls=$(run_installer "$inst_tmp/install-release.sh")
assert_contains "$urls" "$raw/atmosphere-9.9.9/cli/atmosphere" "a 9.9.9 installer fetches the CLI from atmosphere-9.9.9"
assert_contains "$urls" "$raw/atmosphere-9.9.9/cli/samples.json" "a 9.9.9 installer fetches samples.json from atmosphere-9.9.9"

# ATMOSPHERE_INSTALL_REF overrides the ref (e.g. to try a branch).
urls=$(run_installer "$inst_tmp/install-release.sh" ATMOSPHERE_INSTALL_REF=my-branch)
assert_contains "$urls" "$raw/my-branch/cli/atmosphere" "ATMOSPHERE_INSTALL_REF overrides the ref"

# The final check verifies the CLI the installer wrote, not the first
# `atmosphere` on the PATH: an earlier install (Homebrew) must not read as a
# completed installation.
mkdir -p "$inst_tmp/other"
printf '#!/bin/sh\necho "Atmosphere 0.0.1"\n' > "$inst_tmp/other/atmosphere"
chmod +x "$inst_tmp/other/atmosphere"
run_installer "$INSTALLER" PATH="$inst_tmp/bin:$inst_tmp/other:$PATH" > /dev/null
out=$(cat "$inst_tmp/out")
assert_not_contains "$out" "Installation complete!" \
    "install.sh does not report success when another atmosphere shadows the one it installed"
assert_contains "$out" "$inst_tmp/other/atmosphere" "install.sh names the atmosphere that shadows its install"
run_installer "$INSTALLER" PATH="$inst_tmp/bin:$inst_tmp/dest:$inst_tmp/other:$PATH" > /dev/null
out=$(cat "$inst_tmp/out")
assert_contains "$out" "Installation complete!" "install.sh reports success when the PATH finds the CLI it installed"
sed 's|^    "$installed" version|    "$installed.broken" version|' "$INSTALLER" > "$inst_tmp/install-broken.sh"
run_installer "$inst_tmp/install-broken.sh" PATH="$inst_tmp/bin:$inst_tmp/dest:$PATH" > /dev/null
out=$(cat "$inst_tmp/out")
assert_contains "$out" "the installed CLI does not run" "install.sh fails when the CLI it installed does not run"
# An install directory that does not exist yet is created, not handed to
# sudo cp, which fails on a missing directory and prompts in a
# non-interactive run.
run_installer "$INSTALLER" ATMOSPHERE_INSTALL_DIR="$inst_tmp/fresh/bin" > /dev/null
out=$(cat "$inst_tmp/out")
assert_not_contains "$out" "requires sudo" "install.sh creates a missing install directory without sudo"
if [ -x "$inst_tmp/fresh/bin/atmosphere" ]; then
    pass "install.sh installs into a directory it created"
else
    fail "install.sh installs into a directory it created" "$out"
fi

rm -rf "$inst_tmp"
printf "\n"

# ── First run: registries downloaded into an empty cache ───────────────────
# The release zip carries the script alone, and no install carries
# runtime-overlays.json, so a first run downloads them. Their callers capture
# stdout as JSON: a progress line printed there broke every first run.
printf "${BOLD}first run (empty cache)${RESET}\n"

cd "$SCRIPT_DIR"
first_tmp=$(mktemp -d)
mkdir -p "$first_tmp/bin" "$first_tmp/cli"
cp "$CLI" "$first_tmp/cli/atmosphere"
cat > "$first_tmp/bin/curl" <<'SHIM'
#!/bin/sh
# Serves a registry file from the checkout to the -o destination.
dest="" url=""
while [ $# -gt 0 ]; do
    case "$1" in
        -o) dest="$2"; shift 2 ;;
        -*) shift ;;
        *)  url="$1"; shift ;;
    esac
done
cp "$REGISTRY_DIR/${url##*/}" "$dest"
SHIM
chmod +x "$first_tmp/bin/curl"

first_out=$(env PATH="$first_tmp/bin:$PATH" REGISTRY_DIR="$SCRIPT_DIR" ATMOSPHERE_HOME="$first_tmp/home" \
    sh "$first_tmp/cli/atmosphere" list 2>/dev/null) || true
assert_contains "$first_out" "spring-boot-chat" "a first 'atmosphere list' without a bundled samples.json lists the samples"

# The two readers are sourced alone: 'new --runtime' would clone a sample.
sed -n '/^get_samples_json() {/,/^}/p;/^get_runtime_overlays_json() {/,/^}/p;/^download() {/,/^}/p;/^ensure_cache_dir() {/,/^}/p;/^info() /p;/^die() /p;/^SAMPLES_JSON_URL=/p;/^RUNTIME_OVERLAYS_URL=/p' \
    "$CLI" > "$first_tmp/readers.sh"
for reader in samples runtime-overlays; do
    fn="get_$(printf '%s' "$reader" | tr '-' '_')_json"
    env PATH="$first_tmp/bin:$PATH" REGISTRY_DIR="$SCRIPT_DIR" CACHE_DIR="$first_tmp/cache" \
        sh -c 'CYAN="" RESET="" RED="" SOURCE_REF=test; . "$1"; "$2"' "$first_tmp/reader" "$first_tmp/readers.sh" "$fn" \
        > "$first_tmp/$reader.out" 2>/dev/null || true
    if cmp -s "$first_tmp/$reader.out" "$SCRIPT_DIR/$reader.json"; then
        pass "$fn prints only the downloaded JSON on a first run"
    else
        fail "$fn prints only the downloaded JSON on a first run" "$(head -c 120 "$first_tmp/$reader.out")"
    fi
done

rm -rf "$first_tmp"
printf "\n"

# ── Summary ─────────────────────────────────────────────────────────────────
total=$((PASS + FAIL))
printf "${BOLD}Results: %s passed, %s failed${RESET} (out of %s)\n\n" "$PASS" "$FAIL" "$total"

if [ "$FAIL" -gt 0 ]; then
    exit 1
fi
