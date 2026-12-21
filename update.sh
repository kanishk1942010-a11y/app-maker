#!/usr/bin/env bash
# update.sh - latest ZIP2APK builder zip ko repo me replace karke GitHub par push karta hai.
# Use: zip ko Codespace me upload karo, phir ./update.sh chalao.

cd "$(git rev-parse --show-toplevel 2>/dev/null)" || { echo "Error: ye git repo nahi hai."; exit 1; }

# 1) Sabse naya builder zip dhundo (jisme gradlew ho). Doosre zips (sample, test apps) ignore hote hain.
ZIP=""
while IFS= read -r z; do
  if unzip -Z1 "$z" 2>/dev/null | grep -qx "gradlew"; then ZIP="$z"; break; fi
done < <(find . -maxdepth 3 -type f -name "*.zip" -not -path "./.git/*" -not -name "checkpoint_step*.zip" -not -name "ZIP2APK-Builder-updated.zip" -printf "%T@ %p\n" | sort -rn | cut -d" " -f2-)

if [ -z "$ZIP" ]; then
  echo "Error: builder zip nahi mila. Zip ko repo me upload karo (usme gradlew top-level par hona chahiye)."
  exit 1
fi

# 2) Purana builder kahan hai: root me, ya kisi folder ke andar.
if [ -f gradlew ]; then
  T="."
else
  T="$(find . -maxdepth 3 -type f -name gradlew -not -path "./.git/*" -printf "%d %h\n" | sort -n | sed -n 1p | cut -d" " -f2-)"
fi
T="${T:-.}"
echo "Zip    : $ZIP"
echo "Folder : $T"

# 3) Purani builder files hatao: naye zip ke names + pichle update ke names (manifest se).
#    .github ko nahi chhedte, aur aapki doosri files bhi safe rehti hain.
MANIFEST="$T/.zip2apk-manifest"
NEWNAMES="$(unzip -Z1 "$ZIP" | cut -d/ -f1 | sort -u | grep -vx ".github" | grep -v "^checkpoint_step.*\.zip$" | grep -vx "ZIP2APK-Builder-updated.zip")"
{ printf '%s\n' "$NEWNAMES"; [ -f "$MANIFEST" ] && cat "$MANIFEST"; } | sort -u | while IFS= read -r n; do
  case "$n" in ""|"."|".."|".zip2apk-manifest") continue ;; esac
  rm -rf "./$T/$n"
done

# 4) Naya zip kholo (zip ka .github skip: aapka workflow safe rehta hai).
unzip -o -q "$ZIP" -x ".github/*" "checkpoint_step*.zip" "ZIP2APK-Builder-updated.zip" -d "$T" || { echo "Error: unzip fail hua."; exit 1; }
# Pehle se repo me pade junk zips bhi saaf karo.
rm -f "$T"/checkpoint_step*.zip "$T/ZIP2APK-Builder-updated.zip"

# Agar repo me koi workflow hai hi nahi, to zip wala workflow le lo.
if [ -z "$(ls -A .github/workflows 2>/dev/null)" ]; then
  unzip -o -q "$ZIP" ".github/*" -d . 2>/dev/null && echo "Workflow zip se liya (repo me nahi tha)."
fi

printf '%s\n' "$NEWNAMES" > "$MANIFEST"
chmod +x "$T/gradlew" 2>/dev/null
rm -f "$ZIP"

# 5) GitHub par bhejo.
git add -A
if git diff --cached --quiet; then
  echo "Koi change nahi mila (same version)."
else
  git commit -q -m "Update builder: $(basename "$ZIP") ($(date '+%Y-%m-%d %H:%M'))" && echo "Commit ho gaya."
fi
git push || { echo "Push reject hua, pull --rebase karke dobara try..."; git pull --rebase && git push; }

echo
echo "Done. GitHub > Actions tab me build dekho, aur Artifacts se app-debug.apk download karo."
