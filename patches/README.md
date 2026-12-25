# Upstream patch series

Each subdirectory maps to a vendored submodule. Patches are applied **during a build only**
and reverted when the build script exits (see `scripts/build-server-android.sh`).
`scripts/sync-upstream.sh --check-patches` does a read-only `git apply --check`.
Keep patches minimal, Android-only where possible, and document them in
`docs/upstream-patches.md`.
