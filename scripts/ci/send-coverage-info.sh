#!/bin/bash
set +x
set -eu

if [[ -z "${CODECOV_TOKEN:-}" ]]; then
    echo 'Coverage upload requires CODECOV_TOKEN. Set it in CircleCI project environment variables.' >&2
    exit 1
fi

uploader_dir=$(mktemp -d)
trap 'rm -rf "$uploader_dir"' EXIT
uploader="$uploader_dir/codecov"
report="$uploader_dir/report.xml"

python3 scripts/ci/prepare-codecov-report.py app/build/reports/coverage/test/debug/report.xml "$report"

curl -fsSL https://github.com/codecov/codecov-cli/releases/download/v11.3.2/codecovcli_linux -o "$uploader"
printf '%s  %s\n' 8e1bfb71661378530f6ea21e82b414095899e565cbb4cf555c613064be17b973 "$uploader" |
    sha256sum --check
chmod +x "$uploader"

"$uploader" upload-coverage --fail-on-error --disable-search --disable-file-fixes --file "$report"
