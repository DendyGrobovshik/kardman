#!/usr/bin/env bash
set -euo pipefail
exec bash "$(dirname "${BASH_SOURCE[0]}")/prepare-suspend-replacement.sh" "${1:?expected platform}" "${2:?expected work directory}" composable
