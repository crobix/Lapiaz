# Lapiaz

Carte des Alpes françaises en hiver, en 2D et en 3D, pour repérer le relief et les rochers avant une sortie à ski de randonnée.

Neige vue par satellite, pentes, arbres, pistes et remontées, itinéraires de ski de randonnée, bulletin d'avalanche, position, direction et altitude.

Un lapiaz est une dalle de calcaire creusée de fissures, que la neige cache en hiver. L'application s'appelait « Relief hiver » jusqu'à la version 0.6 : le fichier `relief-hiver.apk` et l'identifiant `app.reliefhiver` gardent l'ancien nom, dont dépendent les mises à jour.

**Cette carte ne remplace ni le bulletin d'avalanche complet, ni vos observations sur le terrain, ni l'équipement de sécurité.**

## Installer sur Android

1. Sur le téléphone (Android 10 ou plus), ouvrez la page [Versions](../../releases/latest) et téléchargez `relief-hiver.apk`.
2. Ouvrez le fichier et acceptez l'installation. L'application n'est pas sur le Play Store : Android et Google Play Protect affichent un avertissement.
3. À la première mise à jour, l'application demande une fois l'autorisation d'installer des applications.

Quand une nouvelle version existe, une fenêtre s'ouvre au lancement avec la liste des nouveautés. « Installer » la télécharge et l'installe : l'application se ferme, il suffit de la rouvrir. « Plus tard » repose la question le lendemain. Rien n'est téléchargé sans votre accord.

Play Protect peut bloquer une version qu'il ne connaît pas encore : touchez « Plus de détails », puis « Installer quand même ». Sur Android 10 et 11, Android demande aussi votre accord à chaque fois.

En 2027, Google étendra au monde entier la [vérification des développeurs](https://developer.android.com/developer-verification) : une application non enregistrée ne pourra plus être installée ni mise à jour sans activer un mode avancé d'Android.

Le bulletin d'avalanche demande une clé gratuite de Météo-France, à coller dans l'application. Elle reste sur le téléphone.

Votre position n'est pas enregistrée. Les services qui fournissent la carte voient la zone affichée, et Météo-France le massif demandé.

## Ouvrir dans un navigateur

Téléchargez le dépôt et ouvrez `index.html`.

## Modifier et publier

| Fichier | Rôle |
|---|---|
| `index.html` | toute la carte, pour le navigateur et l'application |
| `pistes.js`, `maj-pistes.py` | pistes et remontées, et le script qui les met à jour |
| `rando.js`, `maj-rando.py` | itinéraires de ski de randonnée, et le script qui les met à jour |
| `vignettes.webp` | petites images du menu « Fond », tirées des quatre fonds de la carte |
| `appli-android/` | l'application Android, en Kotlin |
| `.github/workflows/publier.yml` | publie une nouvelle version quand une étiquette est poussée |

Il faut un JDK 21 ou plus récent (`JAVA_HOME`) et le SDK Android (`ANDROID_HOME`).

Version d'essai, qui s'installe à côté de la vraie :

```sh
(cd appli-android && ./gradlew assembleDebug)
```

Nouvelle version pour tous les téléphones, une fois les changements enregistrés avec `git commit` :

```sh
git tag v0.9 -m "- Ce qui a changé"
git push --atomic origin main v0.9
```

GitHub construit l'application, attend l'accord du propriétaire, puis la signe et la publie. Le numéro vient de l'étiquette, et son message est la liste des nouveautés que verront les téléphones, une par ligne commençant par « - ».

La clé qui signe l'application est dans les secrets de l'environnement `publication`, qu'on ne peut pas relire, et sur l'ordinateur du propriétaire, dans `~/.config/relief-hiver/`. Sans elle, plus aucune mise à jour n'est possible : gardez-en une copie.

## Sources

- Fonds, noms et bâtiments, LiDAR HD (relief, hauteur des arbres et nuage de points), occupation du sol CoSIA : © IGN, [Géoplateforme](https://geoservices.ign.fr), Licence Ouverte 2.0
- Relief : [Mapterhorn](https://mapterhorn.com)
- Images satellite : données Copernicus Sentinel-2 modifiées, liste des passages par [Earth Search](https://element84.com/earth-search/), images calculées par [TiTiler](https://titiler.xyz)
- Pistes et remontées : © les contributeurs d'[OpenStreetMap](https://www.openstreetmap.org/copyright), [ODbL 1.0](https://opendatacommons.org/licenses/odbl/1-0/) (`pistes.js` est sous cette licence)
- Itinéraires de ski de randonnée : Fondation Petzl et Skitourenguru, diffusés par l'IGN ; contours des massifs : Météo-France, édition 2026 ; Licence Ouverte 2.0 (`rando.js`)
- Bulletin d'avalanche : Météo-France
- Carte : [MapLibre GL JS](https://maplibre.org) (BSD-3, `appli-android/carte/maplibre-LICENSE.txt`)
- Lecture du nuage de points : décodeur écrit d'après [laz-perf](https://github.com/hobuinc/laz-perf), de Martin Isenburg et Hobu Inc. (Apache 2.0, `appli-android/carte/laz-perf-LICENSE.txt`)
- Police : Barlow (OFL, `appli-android/carte/police/OFL.txt`)
