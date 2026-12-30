#!/usr/bin/env bash
# Secours : publie une version depuis cet ordinateur, avec la clé gardée ici, si GitHub ne peut pas le faire.
# D'habitude, pousser une étiquette suffit (voir .github/workflows/publier.yml).
#
#   ./publier.sh cle                       une seule fois : crée la clé qui signe l'application
#   ./publier.sh 0.7 "Ce qui a changé"     construit, signe et publie la version 0.7
set -euo pipefail
cd "$(dirname "$0")"

secret="$HOME/.config/relief-hiver"
depot=$(sed -n 's/^depot=//p' appli-android/gradle.properties)
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
arret() { echo "$*" >&2; exit 1; }

if [ "${1:-}" = cle ]; then
    [ ! -e "$secret/cle.jks" ] || arret "La clé existe déjà : $secret/cle.jks"
    [ -z "$(git tag -l 'v*' 2> /dev/null)" ] || arret "Des versions sont déjà publiées : remettez votre copie de $secret. Les téléphones refuseraient une nouvelle clé."
    umask 077
    mkdir -p "$secret"
    MOT_DE_PASSE=$(head -c 24 /dev/urandom | base64 | tr -d '/+=')
    export MOT_DE_PASSE
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$secret/cle.jks" -storepass:env MOT_DE_PASSE -alias relief-hiver \
        -keyalg RSA -keysize 4096 -validity 18250 -dname "CN=Relief hiver"
    printf 'fichier=%s\nmotDePasse=%s\nnom=relief-hiver\n' "$secret/cle.jks" "$MOT_DE_PASSE" > "$secret/signature.properties"
    echo "Clé créée dans $secret. Gardez une copie de ce dossier ailleurs : sans elle, plus aucune mise à jour possible."
    exit
fi

version="${1:-}"
notes="${2:-}"
[[ "$version" =~ ^[0-9]+\.[0-9]{1,2}(\.[0-9]{1,2})?$ ]] && [ -n "$notes" ] || arret "Usage : ./publier.sh 0.7 \"Ce qui a changé\""
[ -f "$secret/signature.properties" ] || arret "Pas de clé de signature. Remettez votre copie de $secret ou, pour la toute première version : ./publier.sh cle"
command -v gh > /dev/null || arret "Il manque l'outil de GitHub : sudo apt install gh, puis gh auth login"
gh auth status > /dev/null 2>&1 || arret "Pas connecté à GitHub : gh auth login"
[ -z "$(git status --porcelain)" ] || arret "Des changements ne sont pas enregistrés dans git."
[ "$(git branch --show-current)" = main ] || arret "On publie seulement depuis la branche main."
git fetch --quiet --tags origin
git rev-parse --verify --quiet origin/main > /dev/null || arret "Le dépôt GitHub est vide. Envoyez d'abord le code : git push -u origin main"
git merge-base --is-ancestor origin/main HEAD || arret "GitHub a des changements que vous n'avez pas ici : git pull"
git push --dry-run --quiet origin main || arret "Ce compte n'a pas le droit d'écrire sur GitHub."
etiquette=$(git rev-parse --verify --quiet "refs/tags/v$version^{commit}" || true)
[ -z "$etiquette" ] || [ "$etiquette" = "$(git rev-parse HEAD)" ] || arret "L'étiquette v$version désigne un autre commit."

# Même calcul que dans build.gradle.kts : c'est ce code qu'Android compare
IFS=. read -r majeure mineure correctif <<< "$version"
code=$((10#$majeure * 10000 + 10#$mineure * 100 + 10#${correctif:-0}))
publie=$(curl -fsSL "https://github.com/$depot/releases/latest/download/version.json" | sed -n 's/.*"code":\([0-9]*\).*/\1/p')
[ -n "$publie" ] || arret "Impossible de lire la dernière version publiée."
[ "$code" -gt "$publie" ] || arret "La $version n'est pas plus récente que la version déjà publiée : les téléphones l'ignoreraient."

apk=appli-android/app/build/outputs/apk/release/app-release.apk
rm -f "$apk"
(cd appli-android && ./gradlew assembleRelease -PversionAppli="$version" --console=plain -q)

sortie=$(mktemp -d)
cp "$apk" "$sortie/relief-hiver.apk"
printf '{"code":%d,"version":"%s","sha256":"%s"}\n' "$code" "$version" "$(sha256sum "$sortie/relief-hiver.apk" | cut -d' ' -f1)" > "$sortie/version.json"

[ -n "$etiquette" ] || git tag -a "v$version" -m "$notes"
trap 'echo "Publication interrompue : la version est prête mais pas en ligne. Il reste à lancer :
  git push --atomic origin main v$version
  gh release create v$version --repo $depot --verify-tag --latest --title \"Version $version\" --notes \"...\" $sortie/relief-hiver.apk $sortie/version.json" >&2' ERR
git push --quiet --atomic origin main "v$version"
gh release create "v$version" --repo "$depot" --verify-tag --latest --title "Version $version" --notes "$notes" "$sortie/relief-hiver.apk" "$sortie/version.json"
rm -r "$sortie"
