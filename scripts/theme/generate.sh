#!/usr/bin/env bash
# Regenerates the hfps colour tokens of :core:designsystem for the five palettes, from the copies of hfps-kit's
# theme.css and palettes.css next to this script. The app is violet; the overlays let the user pick any palette.
# `scripts/theme/generate.sh --check` writes nothing and fails when a file is stale or a WCAG pair fails.
set -euo pipefail
cd "$(dirname "$0")/../.."
pkg=dev.hfps.lyrebird.designsystem.theme
dir=android/core/designsystem/src/main/kotlin/dev/hfps/lyrebird/designsystem/theme/tokens
mkdir -p "$dir"
for palette in blue olive violet rose graphite; do
  object="HfpsTokens$(tr '[:lower:]' '[:upper:]' <<<"${palette:0:1}")${palette:1}"
  extra=()
  # The window / splash colours (values/ + values-night/hfps_colors.xml) follow the app's palette.
  if [[ $palette == violet ]]; then extra=(--res android/app/src/main/res); fi
  python3 scripts/theme/convert_theme.py scripts/theme/theme.css --palettes scripts/theme/palettes.css \
    --palette "$palette" --package "$pkg.tokens" --object "$object" --out "$dir/$object.kt" "${extra[@]}" "$@" \
    >/dev/null
done
python3 scripts/theme/palettes_kt.py "$@"
echo "tokens ok: $dir"
