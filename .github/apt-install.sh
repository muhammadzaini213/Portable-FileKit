#!/usr/bin/env bash
# apt-get for the CI runners, whose Azure mirror sometimes stalls or crawls for 20 minutes. The
# packages are downloaded with a time limit first; when that is not enough, the runner's Azure
# mirror is dropped and the download goes on from the main Ubuntu servers.
# Usage: .github/apt-install.sh [--no-install-recommends] package…
set -euo pipefail
echo 'Acquire::http::Timeout "30"; Acquire::https::Timeout "30"; Acquire::Retries "5";' |
    sudo tee /etc/apt/apt.conf.d/99timeouts >/dev/null
download() { # seconds for each step, packages
    local limit=$1; shift
    sudo timeout "$limit" apt-get update && sudo timeout "$limit" apt-get install -y --download-only "$@"
}
if ! download 150 "$@"; then
    echo "::warning::The Azure mirror of Ubuntu is too slow; using the main servers."
    for list in /etc/apt/apt-mirrors.txt /etc/apt/sources.list /etc/apt/sources.list.d/*; do
        [[ -f $list ]] || continue
        if [[ $list == *mirrors.txt ]]; then sudo sed -i '/azure\./d' "$list"; else sudo sed -i 's/azure\.archive\.ubuntu/archive.ubuntu/' "$list"; fi
    done
    download 400 "$@"
fi
sudo apt-get install -y "$@"
