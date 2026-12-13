#!/usr/bin/env bash
set -euo pipefail

uploader=scripts/ci/send-coverage-info.sh
stub_dir=$(mktemp -d "${PWD}/.coverage-upload-test.XXXXXX")
trap 'rm -rf "$stub_dir"' EXIT
ln -s "$PWD/scripts" "$stub_dir/scripts"
cd "$stub_dir"
mkdir -p app/src/main/kotlin/example app/build/reports/coverage/test/debug
cat > app/src/main/kotlin/example/Example.kt <<'SOURCE'
fun example() {
    println(
        "example"
    )
}
SOURCE
cat > app/build/reports/coverage/test/debug/report.xml <<'REPORT'
<report name="fixture">
  <package name="example">
    <sourcefile name="Example.kt">
      <line nr="3" mi="0" ci="1" mb="0" cb="0"/>
      <line nr="4" mi="0" ci="1" mb="0" cb="0"/>
      <line nr="5" mi="0" ci="1" mb="0" cb="0"/>
      <line nr="6" mi="0" ci="1" mb="0" cb="0"/>
    </sourcefile>
  </package>
</report>
REPORT

cat > "$stub_dir/curl" <<'STUB'
#!/usr/bin/env bash
set -eu
[[ "$#" == 4 && "$3" == -o ]]
echo 'Downloading mock uploader' >&2
cat > "$4" <<'UPLOADER'
#!/usr/bin/env bash
[[ "$CODECOV_TOKEN" == 'mock-coverage-secret' && "$#" == 6 &&
    "$1" == upload-coverage && "$2" == --fail-on-error &&
    "$3" == --disable-search && "$4" == --disable-file-fixes &&
    "$5" == --file ]] || exit 1
python3 - "$6" <<'PY' || exit 1
import sys
from xml.etree import ElementTree

def line_numbers(path):
    return [line.get("nr") for line in ElementTree.parse(path).findall(".//line")]

assert line_numbers(sys.argv[1]) == ["3", "4"]
assert line_numbers("app/build/reports/coverage/test/debug/report.xml") == ["3", "4", "5", "6"]
PY
[[ "${MOCK_UPLOAD_FAIL:-}" != 1 ]] || exit 1
echo 'Mock upload succeeded'
UPLOADER
STUB
cat > "$stub_dir/sha256sum" <<'STUB'
#!/usr/bin/env bash
[[ "$#" == 1 && "$1" == --check ]] || exit 1
read -r checksum uploader
[[ "$checksum" =~ ^[0-9a-f]{64}$ && -s "$uploader" && "${MOCK_CHECKSUM_FAIL:-}" != 1 ]]
STUB
chmod +x "$stub_dir/curl" "$stub_dir/sha256sum"
export PATH="$stub_dir:$PATH"

unset CODECOV_TOKEN
for token_state in unset empty; do
    if [[ "$token_state" == empty ]]; then
        export CODECOV_TOKEN=
    fi
    if output=$(bash "$uploader" 2>&1); then
        echo "Expected an $token_state CODECOV_TOKEN to fail the upload." >&2
        exit 1
    fi
    [[ "$output" == *'Coverage upload requires CODECOV_TOKEN'* && "$output" != *'Downloading mock uploader'* ]]
done

export CODECOV_TOKEN=mock-coverage-secret
output=$(bash -x "$uploader" 2>&1)
[[ "$output" == *'Mock upload succeeded'* && "$output" != *'mock-coverage-secret'* ]]

if MOCK_UPLOAD_FAIL=1 bash "$uploader" >/dev/null 2>&1; then
    echo 'Expected a failed upload to return a nonzero status.' >&2
    exit 1
fi

if output=$(MOCK_CHECKSUM_FAIL=1 bash "$uploader" 2>&1); then
    echo 'Expected an invalid checksum to return a nonzero status.' >&2
    exit 1
fi
[[ "$output" != *'Mock upload succeeded'* ]]
