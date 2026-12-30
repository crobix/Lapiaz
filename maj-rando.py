#!/usr/bin/env python3
"""Met à jour rando.js : itinéraires de ski de randonnée et massifs du bulletin d'avalanche, pour les Alpes françaises.

Usage : python3 maj-rando.py        (environ 20 s, aucune dépendance ; maj-pistes.py doit être dans le même dossier)
Itinéraires : Fondation Petzl et Skitourenguru, diffusés par l'IGN, Licence Ouverte. Massifs : Météo-France, Licence Ouverte.
"""
import collections, concurrent.futures, http.client, importlib, json, math, os, re, sys, time, urllib.parse, urllib.request

outils = importlib.import_module('maj-pistes')
SORTIE = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'rando.js')
COUCHE = 'TRACES.RANDO.HIVERNALE'
WFS = 'https://data.geopf.fr/wfs/ows?' + urllib.parse.urlencode({
    'SERVICE': 'WFS', 'VERSION': '2.0.0', 'REQUEST': 'GetFeature', 'TYPENAMES': COUCHE + ':traces_rando_hivernale', 'OUTPUTFORMAT': 'application/json',
    'SRSNAME': 'EPSG:4326', 'SORTBY': 'cleabs', 'BBOX': outils.ZONE + ',urn:ogc:def:crs:EPSG::4326'})
PAGE, MINI = 5000, 2500   # en dessous de 2 500 itinéraires, la réponse est incomplète : on garde l'ancien fichier


def lire(url):
    for essai in range(4):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={'User-Agent': 'ski-map-extract/1.0'}), timeout=60) as f:
                return json.load(f)
        except (OSError, ValueError, http.client.HTTPException) as e:
            erreur = e
            time.sleep(2 * (essai + 1))
    sys.exit(f"{url.split('?')[0]} : {erreur}. L'ancien fichier est conservé.")


def telecharger():
    page = lambda debut: lire(f'{WFS}&COUNT={PAGE}&STARTINDEX={debut}')
    premiere = page(0)
    total = premiere['numberMatched']
    with concurrent.futures.ThreadPoolExecutor(3) as ex:
        pages = [premiere, *ex.map(page, range(PAGE, total, PAGE))]
    F = [f for p in pages for f in p['features']]
    if len({f['id'] for f in F}) != total:
        sys.exit(f"{len(F)} tronçons reçus sur {total} : l'ancien fichier est conservé.")
    return F


def longueur(P):
    return sum(math.hypot((a[0] - b[0]) * 111320 * math.cos(math.radians(a[1])), (a[1] - b[1]) * 110540) for a, b in zip(P, P[1:]))


def massifs():
    """Contours officiels des massifs du bulletin : [numéro, nom, anneaux, région]."""
    fiche = lire('https://www.data.gouv.fr/api/1/datasets/archive-des-bulletins-avalanches/')
    adresses = sorted(r['url'] for r in fiche['resources'] if 'liste-massifs' in r['url'])
    if not adresses:
        sys.exit("Contours des massifs introuvables sur data.gouv.fr : l'ancien fichier est conservé.")
    M = []
    for f in lire(adresses[-1])['features']:
        p, g = f['properties'], f['geometry']
        if p['mountain'].startswith('Alpes'):
            P = [g['coordinates']] if g['type'] == 'Polygon' else g['coordinates']
            M.append([p['code'], p['title'], [outils.coder(outils.simplifier([tuple(q[:2]) for q in a[0]], 20)) for a in P], p['mountain']])
    return sorted(M)


def main():
    F = telecharger()
    noms, passages, troncons = {}, collections.defaultdict(collections.Counter), collections.defaultdict(set)
    for f in F:   # plusieurs itinéraires partagent la même montée : un seul tracé, avec la liste des itinéraires
        p = f['properties']
        i = noms.setdefault(' '.join(p['nom_de_la_trace'].split()), len(noms))
        g = tuple(map(tuple, f['geometry']['coordinates']))
        troncons[g, bool(p['passage_delicat'])].add(i)
        passages[i][g] += 1

    def fiche(nom, i):   # sous un même nom, la source réunit parfois plusieurs variantes qui repassent par les mêmes tronçons : longueur moyenne
        n = max(passages[i].values())
        km = round(sum(longueur(g) * k for g, k in passages[i].items()) / n / 1000, 1)
        return [nom, km, n] if n > 1 else [nom, km]
    if len(noms) < MINI:
        sys.exit(f"Réponse incomplète ({len(noms)} itinéraires) : l'ancien fichier est conservé.")
    lignes = outils.recoller([((int(delicat), tuple(sorted(T))), list(g)) for (g, delicat), T in troncons.items()])
    edition = re.search(r'\d{4}-\d\d-\d\d', lire(f'https://data.geopf.fr/tms/1.0.0/{COUCHE}/metadata.json')['description'])
    M = massifs()
    if not edition or len(M) < 15:
        sys.exit("Date ou massifs manquants : l'ancien fichier est conservé.")
    sortie = {'edition': edition[0], 'itineraires': [fiche(n, i) for n, i in noms.items()],
              'troncons': [[d, T, outils.coder(outils.simplifier(g, 1.5))] for (d, T), g in lignes], 'massifs': M}
    texte = "/* Itinéraires : © Fondation Petzl, Skitourenguru et IGN. Massifs : © Météo-France, édition 2026. Licence Ouverte 2.0 : https://www.etalab.gouv.fr/licence-ouverte-open-licence/ . Fichier produit par maj-rando.py, ne pas modifier à la main. */\nwindow.RANDO=" \
        + json.dumps(sortie, ensure_ascii=False, separators=(',', ':')) + ';\n'
    with open(SORTIE + '.tmp', 'w', encoding='utf-8') as f:
        f.write(texte)
    os.replace(SORTIE + '.tmp', SORTIE)
    print(f"{len(noms)} itinéraires, {len(lignes)} tronçons, {len(M)} massifs, édition du {sortie['edition']}, {len(texte.encode()) // 1024} Ko")


if __name__ == '__main__':
    main()
