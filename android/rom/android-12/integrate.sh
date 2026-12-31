#!/usr/bin/env bash
# Run from the AOSP root. Keep changes reversible without resetting the checkout.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
cd frameworks/base
service=services/core/java/com/android/server/AgentManagerService.java
patch="$here/power.patch"
source_file="$here/AgentManagerService.java"

case ${1:-apply} in
    apply)
        if [[ -e "$service" || -L "$service" ]]; then
            if cmp -s "$source_file" "$service" && git apply --reverse --check "$patch"; then
                echo "Power gesture integration already applied."
                exit 0
            fi
            echo "Refusing to overwrite $service" >&2
            exit 1
        fi
        git apply --check "$patch"
        cp "$source_file" "$service"
        if ! git apply "$patch"; then
            rm "$service"
            exit 1
        fi
        ;;
    revert)
        if ! cmp -s "$source_file" "$service"; then
            echo "Service missing or edited. Refusing to remove it." >&2
            exit 1
        fi
        git apply --reverse "$patch"
        rm "$service"
        ;;
    *) echo "Usage: $0 [apply|revert]" >&2; exit 2 ;;
esac
