#!/bin/sh
# Checks how infra/deploy.sh (ENABLE_EC2_AI=true) resolves the Spring rerank flag from RERANK_ENABLED, the way
# compose does: shell value (even empty) > infra/.env.prod > false. No Docker: a stub `docker` prints what compose
# would receive and stops the script at the first `compose config`.
#   sh infra/tests/deploy-ec2-rerank.test.sh
set -u
root=$(cd "$(dirname "$0")/../.." && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/infra" "$work/bin"
cp "$root/infra/deploy.sh" "$work/infra/deploy.sh"
cat > "$work/bin/docker" <<'STUB'
#!/bin/sh
echo "spring=${TUTIPAL_RAG_RERANK_ENABLED-<unset>} fastapi=${RERANK_ENABLED-<from-file>}"
exit 1
STUB
chmod +x "$work/bin/docker"
failures=0

# check NAME FILE_LINE EXPECTED [VAR=VALUE ...]  (FILE_LINE "none" = no RERANK_ENABLED line in .env.prod)
check() {
  name=$1 file_line=$2 expected=$3
  shift 3
  : > "$work/infra/.env.prod"
  [ "$file_line" = none ] || printf '%s\r\n' "$file_line" > "$work/infra/.env.prod"
  printf 'TUTIPAL_RAG_RERANK_ENABLED=true\n' >> "$work/infra/.env.prod"
  chmod 600 "$work/infra/.env.prod"
  out=$(cd "$work" && env -u RERANK_ENABLED -u TUTIPAL_RAG_RERANK_ENABLED PATH="$work/bin:$PATH" \
    ENABLE_EC2_AI=true "$@" sh infra/deploy.sh 2>/dev/null | head -n 1)
  spring=$(printf '%s' "$out" | sed -n 's/^spring=\([^ ]*\).*/\1/p')
  if [ "$spring" = "$expected" ]; then
    echo "ok   $name -> spring=$spring"
  else
    echo "FAIL $name -> got '$out', expected spring=$expected"
    failures=$((failures + 1))
  fi
}

check "shell unset, file true"        'RERANK_ENABLED="true"' true
check "shell unset, file false"       'RERANK_ENABLED=false'  false
check "shell unset, no file line"     none                    false
check "shell true, file false"        'RERANK_ENABLED=false'  true  RERANK_ENABLED=true
check "shell false, file true"        'RERANK_ENABLED=true'   false RERANK_ENABLED=false
check "shell empty, file true"        'RERANK_ENABLED=true'   false RERANK_ENABLED=
check "explicit Spring override kept" 'RERANK_ENABLED=false'  true  TUTIPAL_RAG_RERANK_ENABLED=true
# env-file parsing as compose does it, and the FastAPI rule (only "true", any letter case, counts as on)
check "inline comment after true"     'RERANK_ENABLED=true # GPU node'    true
check "inline comment after false"    'RERANK_ENABLED=false  # off here'  false
check "tab before # is not a comment" "$(printf 'RERANK_ENABLED=true\t# note')" false
check "quoted value keeps its #"      'RERANK_ENABLED="true # x"'         false
check "single-quoted true"            "RERANK_ENABLED='true'"             true
check "quoted with comment after"     'RERANK_ENABLED="true" # note'      true
check "hash without space is value"   'RERANK_ENABLED=true#x'             false
check "trailing spaces"               'RERANK_ENABLED=true   '            true
check "upper case TRUE"               'RERANK_ENABLED=TRUE'               true
check "1 is not true for FastAPI"     'RERANK_ENABLED=1'                  false
check "yes is not true for FastAPI"   'RERANK_ENABLED=yes'                false
check "shell value with spaces"       'RERANK_ENABLED=false'              true  'RERANK_ENABLED= True '

[ "$failures" -eq 0 ] && echo "all passed" || { echo "$failures failed"; exit 1; }
