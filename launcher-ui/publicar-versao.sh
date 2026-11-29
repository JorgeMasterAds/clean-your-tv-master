#!/usr/bin/env bash
# Prepares a new version for the TVs' self-update: bumps versionCode, builds the signed release APK, writes its SHA-256,
# version.json (what the app reads) and a draft of the release notes. It does NOT push, does NOT create the GitHub
# release and does NOT touch any TV: at the end it prints the commands for you to run when you decide to publish.
#
#   launcher-ui/publicar-versao.sh [X.Y.Z] [--notas "what changed, one or two short sentences"]
#
# No X.Y.Z = the next patch (2.6.7 -> 2.6.8). versionCode always goes up by one.
# Needs: a clean working tree (the commits you want in the release already made), JDK 17 and the Android SDK
# (default: D:\Claude\_tools\android-build, or JAVA_HOME / ANDROID_HOME), and the release key (see docs below).
#
# THE KEY: updates only install over the same signing key. It lives outside git, in D:\Claude\_chaves\cleanyourtv\
# (cleanyourtv-release.keystore + release.env with KEYSTORE, KEY_ALIAS and KEYSTORE_PASS). Another place: CYT_RELEASE_ENV=path/to/release.env.
# The script refuses to publish if the APK's certificate is not the one in release-cert.sha256 (the fingerprint is public).
set -euo pipefail
cd "$(dirname "$0")"
HERE="$(pwd)"
REPO="JorgeMasterAds/clean-your-tv-master"

NEW=""; NOTES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --notas) NOTES="${2:?--notas needs a text}"; shift 2 ;;
    -*) echo "Unknown option $1" >&2; exit 2 ;;
    *) NEW="$1"; shift ;;
  esac
done

die() { echo "ERRO: $*" >&2; exit 1; }

# --- Tools
TOOLS=/d/Claude/_tools/android-build
[ -n "${JAVA_HOME:-}" ] || { [ -x "$TOOLS/jdk17/bin/javac.exe" ] && JAVA_HOME="$TOOLS/jdk17"; } || true
[ -n "${ANDROID_HOME:-}" ] || { [ -d "$TOOLS/android-sdk/build-tools" ] && ANDROID_HOME="$TOOLS/android-sdk"; } || true
[ -n "${JAVA_HOME:-}" ] && [ -n "${ANDROID_HOME:-}" ] || die "JDK 17 / Android SDK nao encontrados. Defina JAVA_HOME e ANDROID_HOME (ou use $TOOLS)."
export JAVA_HOME ANDROID_HOME
BT="$ANDROID_HOME/build-tools/$(ls "$ANDROID_HOME/build-tools" | sort -V | tail -1)"
tool() { for c in "$BT/$1" "$BT/$1.exe" "$BT/$1.bat"; do [ -f "$c" ] && { printf '%s' "$c"; return; }; done; printf '%s' "$BT/$1"; }
APKSIGNER="$(tool apksigner)"; AAPT2="$(tool aapt2)"
PY=python3; command -v python3 >/dev/null 2>&1 && python3 -c "import json" >/dev/null 2>&1 || PY=python

# --- The key (outside git)
ENVFILE="${CYT_RELEASE_ENV:-/d/Claude/_chaves/cleanyourtv/release.env}"
[ -f "$ENVFILE" ] || die "Chave de assinatura nao encontrada: $ENVFILE. Sem a MESMA chave as TVs nao atualizam. Veja .claude/relatorio-atualizacao.md."
set -a; . "$ENVFILE"; set +a
[ -f "${KEYSTORE:-}" ] || die "KEYSTORE do release.env nao existe: ${KEYSTORE:-vazio}"
: "${KEYSTORE_PASS:?release.env sem KEYSTORE_PASS}"
export KEY_ALIAS="${KEY_ALIAS:-cleanyourtv-ui}"

# --- Clean tree: the release has to be what is committed
DIRTY="$(git status --porcelain --untracked-files=normal -- . | grep -v 'app/AndroidManifest.xml' || true)"
[ -z "$DIRTY" ] || die "Ha mudancas nao commitadas em launcher-ui (faca o commit antes):
$DIRTY"

# --- Versions
MANIFEST=app/AndroidManifest.xml
CUR_CODE="$(sed -n 's/.*android:versionCode="\([0-9]*\)".*/\1/p' $MANIFEST | head -1)"
CUR_NAME="$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' $MANIFEST | head -1)"
[ -n "$CUR_CODE" ] && [ -n "$CUR_NAME" ] || die "Nao achei versionCode/versionName em $MANIFEST"
if [ -z "$NEW" ]; then
  NEW="$(echo "$CUR_NAME" | awk -F. '{ $NF = $NF + 1; OFS="."; print }')"
fi
[[ "$NEW" =~ ^[0-9]+(\.[0-9]+){1,2}$ ]] || die "Versao invalida: $NEW (use X.Y.Z)"
NEW_CODE=$((CUR_CODE + 1))
[ "$(printf '%s\n%s\n' "$CUR_NAME" "$NEW" | sort -V | tail -1)" = "$NEW" ] && [ "$NEW" != "$CUR_NAME" ] || die "A versao nova ($NEW) precisa ser maior que a atual ($CUR_NAME)."
[ -n "$NOTES" ] || NOTES="Melhorias e correcoes."
[ ${#NOTES} -le 400 ] || die "As notas passam de 400 caracteres: o aviso na TV mostra isso. Encurte."
echo "Versao: $CUR_NAME ($CUR_CODE) -> $NEW ($NEW_CODE)"

# --- Unit tests of the update logic
./test-update.sh

# --- Bump (the manifest is the source of truth), then build
sed -i "s/android:versionCode=\"$CUR_CODE\"/android:versionCode=\"$NEW_CODE\"/; s/android:versionName=\"$CUR_NAME\"/android:versionName=\"$NEW\"/" $MANIFEST
RELEASE=1 VERSION_NAME="$NEW" VERSION_CODE="$NEW_CODE" KEYSTORE="$KEYSTORE" KEYSTORE_PASS="$KEYSTORE_PASS" KEY_ALIAS="$KEY_ALIAS" ./build.sh

# --- Check what came out
BUILT="$HERE/CleanYourTV-UI.apk"
CERT="$("$APKSIGNER" verify --print-certs "$BUILT" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p' | head -1 | tr 'A-F' 'a-f')"
WANT="$(tr -d ' \r\n' < release-cert.sha256 | tr 'A-F' 'a-f')"
[ "$CERT" = "$WANT" ] || die "O certificado do APK ($CERT) NAO e o da chave de release ($WANT). As TVs nao aceitariam. Nada foi publicado."
BADGE="$("$AAPT2" dump badging "$BUILT" 2>/dev/null | head -1)"
echo "$BADGE" | grep -q "name='io.cleanyourtv.ui'" && echo "$BADGE" | grep -q "versionCode='$NEW_CODE'" && echo "$BADGE" | grep -q "versionName='$NEW'" \
  || die "O APK nao tem o pacote/versao esperados: $BADGE"
"$AAPT2" dump permissions "$BUILT" 2>/dev/null | grep -q REQUEST_INSTALL_PACKAGES || die "APK sem a permissao REQUEST_INSTALL_PACKAGES"

# --- Release files
OUT="$HERE/out/release/v$NEW"
rm -rf "$OUT"; mkdir -p "$OUT"
APK="CleanYourTV-Master-$NEW.apk"
cp "$BUILT" "$OUT/$APK"
SHA="$(sha256sum "$OUT/$APK" | cut -d' ' -f1)"
SIZE="$(wc -c < "$OUT/$APK" | tr -d ' ')"
printf '%s *%s\n' "$SHA" "$APK" > "$OUT/$APK.sha256"
VNAME="$NEW" VCODE="$NEW_CODE" VAPK="$APK" VSHA="$SHA" VSIZE="$SIZE" VNOTES="$NOTES" "$PY" - "$OUT/version.json" <<'PYEOF'
import json, os, sys
d = {"versionName": os.environ["VNAME"], "versionCode": int(os.environ["VCODE"]), "apk": os.environ["VAPK"],
     "sha256": os.environ["VSHA"], "size": int(os.environ["VSIZE"]), "notes": os.environ["VNOTES"]}
open(sys.argv[1], "w", encoding="utf-8", newline="\n").write(json.dumps(d, ensure_ascii=True, indent=2) + "\n")
PYEOF
printf '%s\n\nSHA-256: %s\n\nPara atualizar uma TV que ja tem o app: ele avisa sozinho. Instalacao nova: baixe o %s.\n' "$NOTES" "$SHA" "$APK" > "$OUT/notas-da-release.md"

cat <<DONE

PRONTO (nada foi publicado). Arquivos em: $OUT
  $APK   ($SIZE bytes)   SHA-256 $SHA
  $APK.sha256, version.json, notas-da-release.md

Para publicar, quando voce decidir (o script NAO faz isso):
  1. git add launcher-ui/app/AndroidManifest.xml && git commit -m "Launcher $NEW: <o que mudou>"
  2. git tag v$NEW && git push && git push origin v$NEW
  3. gh release create v$NEW --repo $REPO --draft --title "Versao $NEW" --notes-file "$OUT/notas-da-release.md" \
       "$OUT/$APK" "$OUT/$APK.sha256" "$OUT/version.json"
  4. Confira o rascunho no GitHub e clique em Publish. So depois disso as TVs enxergam a versao nova.
     (version.json TEM de estar nos arquivos da release: e ele que o app le.)
DONE
