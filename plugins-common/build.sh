#!/bin/sh

set -e

# Takes a --release parameter for optimization
# Takes a --dev parameter deploying file changes when running in development environment
# Takes a --watch parameter to enable watch mode (also launch dev mode)

RELEASE=false
WATCH=false
DEV=
if [ "$1" = "--release" ]; then
  RELEASE=true
fi
if [ "$1" = "--watch" ]; then
  WATCH=true
  DEV=--dev
fi
if [ "$1" = "--dev" ]; then
  DEV=--dev
fi

# Work locally
cd "$(dirname "$0")"

if [ "$RELEASE" = true ]; then
  # Ensure clean state for release
  rm -rf node_modules elm/elm-stuff
  echo "nodejs: $(node --version)"
  echo "npm: $(npm --version)"
fi

# We need the gulpfile in current working directory, and to remove the old one (.js) if it is present
if [ -f "gulpfile.js" ]; then
rm gulpfile.js
fi
cp ../../../plugins-common/gulpfile.mjs .

# Ensure correct versions
npm_config_loglevel=error npm ci --no-audit

# Elm git library : needs an `elm/elm-git.json` and npm script, if absent Elm project will just fail at compilation
if [ -f "elm/elm-git.json" ]; then
npm run elm-git-install
fi

if [ "$RELEASE" = true ]; then
  npx gulp --production
elif [ "$WATCH" = true ]; then
  npx gulp watch $DEV
else
  npx gulp $DEV
fi

# elm-format check
echo "> npm run elm-format-check"
fail="$(mktemp)"
if npm run elm-format-check > "$fail" 2>&1
then
  rm "$fail"
  echo "> All Elm files are formatted \o/"
else
  cat "$fail" >&2
  rm "$fail"
  exit 1
fi


echo "----------------------------------------"
plugin="${PWD#*rudder-plugins-private/}" # get the current plugin directory
plugin="${plugin%%/*}"
plugin=$(printf '%s' "$plugin" | tr -d '-' | tr '[:upper:]' '[:lower:]') # remove dashes and put to lower case

echo "> Copy generated elm and css files in build output 'resources/toserve/$plugin/'"

PS4='> '
set -x
cp elm/generated/* resources/toserve/$plugin/
ls -lh resources/toserve/$plugin/

{ set +x; } 2>/dev/null
echo "----------------------------------------"

