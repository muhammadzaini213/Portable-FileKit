#!/usr/bin/env bash
# apt-get with timeouts and retries, for the CI runners: a mirror that stalls in the middle of a
# download makes apt give up and try again, instead of hanging the job until it is cancelled.
# Usage: .github/apt-install.sh [--no-install-recommends] package…
set -euo pipefail
echo 'Acquire::http::Timeout "30"; Acquire::https::Timeout "30"; Acquire::Retries "5";' |
    sudo tee /etc/apt/apt.conf.d/99timeouts >/dev/null
sudo apt-get update
sudo apt-get install -y "$@"
