#!/usr/bin/env python3
"""Met à jour pistes.js : pistes de descente et remontées mécaniques des Alpes, d'après OpenStreetMap.

Usage : python3 maj-pistes.py        (environ 15 s, aucune dépendance)
Données © les contributeurs d'OpenStreetMap, licence ODbL : https://www.openstreetmap.org/copyright
"""
import collections, http.client, json, math, os, re, sys, time, urllib.error, urllib.parse, urllib.request

ZONE = '43.6,5.2,46.5,7.85'   # sud, ouest, nord, est : Alpes françaises et versants voisins
SERVEURS = ['https://overpass-api.de/api/interpreter', 'https://overpass.private.coffee/api/interpreter']
SORTIE = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'pistes.js')
MINI = {'pistes': 5000, 'remontees': 1500}   # en dessous, la réponse est incomplète : on garde l'ancien fichier

REQUETE = f'''[out:json][timeout:120][bbox:{ZONE}];
way["piste:type"~"downhill|connection"]->.p;
.p out tags geom;
rel(bw.p)["piste:type"~"downhill|connection"];out body;
rel["piste:type"~"downhill"][type=multipolygon];out geom;
(way[aerialway];way[railway=funicular];);out tags geom;'''

# Couleurs des pistes : 0 non classée, 1 verte, 2 bleue, 3 rouge, 4 noire, 5 hors-piste balisé (freeride)
NIVEAU = {'novice': 1, 'easy': 2, 'intermediate': 3, 'advanced': 4, 'expert': 4, 'extreme': 4, 'freeride': 5}
TYPE = {'chair_lift': 'Télésiège', 'mixed_lift': 'Télésiège et télécabine', 'gondola': 'Télécabine', 'cable_car': 'Téléphérique', 'funicular': 'Funiculaire',
        'platter': 'Téléski', 'drag_lift': 'Téléski', 't-bar': 'Téléski', 'j-bar': 'Téléski', 'rope_tow': 'Fil neige', 'magic_carpet': 'Tapis roulant'}
FINI = ('abandoned', 'disused', 'razed', 'demolished', 'removed', 'dismantled', 'proposed', 'construction', 'planned')
MORT = re.compile(r'✝|†|démont(é|age)|hors service|stillgelegt|\(fermé|abb?andon', re.I)
NAUTIQUE = re.compile('water|wake|nautiq|aquat', re.I)
ROUTE = re.compile(r"(route|chemin|rue|impasse|all[ée]e|sentier|gr ?\d|voie|avenue|boulevard|place|promenade|d ?\d|piste (de |du |des |d'|vtt)|tour d|mont[ée]e|strada|via |weg|torrent|ruisseau)", re.I)


def telecharger():
    corps = urllib.parse.urlencode({'data': REQUETE}).encode()
    for essai in range(4):
        serveur = SERVEURS[essai % len(SERVEURS)]
        try:
            r = urllib.request.Request(serveur, corps, {'User-Agent': 'ski-map-extract/1.0'})
            with urllib.request.urlopen(r, timeout=150) as f:
                d = json.load(f)
            if d.get('remark'):
                raise ValueError(d['remark'])
            return d
        except (OSError, ValueError, http.client.HTTPException) as e:
            print(f'{serveur} : {e}', file=sys.stderr)
            time.sleep(5 * (essai + 1))
    sys.exit("OpenStreetMap ne répond pas : l'ancien fichier est conservé. Réessayez plus tard.")


def hors_service(t, prefixe):
    """Démonté, fermé définitivement ou pas encore construit."""
    def oui(c):   # construction=2003 est une année de construction, pas un chantier
        v = t.get(c, 'no')
        return v not in ('no', '') and not (c.endswith('construction') and v[:4].isdigit())
    return any(oui(k) or oui(prefixe + k) for k in FINI) \
        or t.get(prefixe + 'status', t.get('operational_status', '')) in ('closed', 'abandoned', 'disused', 'construction', 'proposed') \
        or any(t.get(f'{k}:{prefixe[:-1]}') for k in ('disused', 'abandoned')) \
        or bool(MORT.search(' '.join(t.get(k, '') for k in ('name', 'fixme', 'statut'))))


def simplifier(P, tol=1.0):
    """Douglas-Peucker, tolérance en mètres."""
    if len(P) < 3:
        return P
    kx, ky = 111320 * math.cos(math.radians(P[0][1])), 110540
    Q = [(x * kx, y * ky) for x, y in P]
    garde, pile = {0, len(P) - 1}, [(0, len(P) - 1)]
    while pile:
        a, b = pile.pop()
        (ax, ay), (bx, by) = Q[a], Q[b]
        dx, dy = bx - ax, by - ay
        n2, pire, k = dx * dx + dy * dy, tol, None
        for i in range(a + 1, b):
            px, py = Q[i][0] - ax, Q[i][1] - ay
            u = max(0, min(1, (px * dx + py * dy) / n2)) if n2 else 0
            d = math.hypot(px - u * dx, py - u * dy)
            if d > pire:
                pire, k = d, i
        if k:
            garde.add(k)
            pile += [(a, k), (k, b)]
    return [P[i] for i in sorted(garde)]


def coder(P):
    """Polyligne compacte (format Google, 5 décimales, soit 1 m environ)."""
    s, ax, ay = [], 0, 0
    for x, y in P:
        x, y = round(x * 1e5), round(y * 1e5)
        for v in (y - ay, x - ax):
            v = ~(v << 1) if v < 0 else v << 1
            while v >= 32:
                s.append(chr((32 | v & 31) + 63))
                v >>= 5
            s.append(chr(v + 63))
        ax, ay = x, y
    return ''.join(s)


def recoller(troncons):
    """Une piste est découpée en tronçons : on recolle ceux qui se suivent, pour des noms lisibles et un fichier plus léger."""
    debut, fin = collections.defaultdict(list), collections.defaultdict(list)
    for i, (_, g) in enumerate(troncons):
        debut[g[0]].append(i)
        fin[g[-1]].append(i)
    vus, sorties = set(), []

    def suivant(i, ici, la, bout):
        q = troncons[i][1][bout]
        c = [j for j in ici[q] if troncons[j][0] == troncons[i][0]]
        r = [j for j in la[q] if troncons[j][0] == troncons[i][0]]
        return c[0] if len(c) == 1 and len(r) == 1 and c[0] not in vus else None
    for i in range(len(troncons)):
        if i in vus:
            continue
        vus.add(i)
        chaine, a, b = list(troncons[i][1]), i, i
        while (j := suivant(b, debut, fin, -1)) is not None:
            vus.add(j); chaine += troncons[j][1][1:]; b = j
        while (j := suivant(a, fin, debut, 0)) is not None:
            vus.add(j); chaine = troncons[j][1][:-1] + chaine; a = j
        sorties.append((troncons[i][0], chaine))
    return sorties


def seules(surfaces, lignes):
    """Surfaces où ne passe aucun tracé : la page les entoure et donne leur nom, sinon elles passent inaperçues."""
    cases = collections.defaultdict(list)
    for _, g in lignes:
        for (ax, ay), (bx, by) in zip(g, g[1:]):
            n = 1 + int(math.hypot(bx - ax, by - ay) * 5000)   # un point tous les 20 m environ
            for i in range(n):
                x, y = ax + (bx - ax) * i / n, ay + (by - ay) * i / n
                cases[int(x * 200), int(y * 200)].append((x, y))

    def dedans(x, y, g):
        return sum((ay > y) != (by > y) and x < (bx - ax) * (y - ay) / (by - ay) + ax for (ax, ay), (bx, by) in zip(g, g[1:])) % 2

    def vide(g):
        X, Y = [int(x * 200) for x, _ in g], [int(y * 200) for _, y in g]
        return not any(dedans(x, y, g) for i in range(min(X), max(X) + 1) for j in range(min(Y), max(Y) + 1) for x, y in cases.get((i, j), ()))
    return [vide(g) for *_, g in surfaces]


def points(g):
    return [(p['lon'], p['lat']) for p in g if p]


def main():
    d = telecharger()
    E = d['elements']
    herite = {}
    for r in E:
        if r['type'] == 'relation' and r['tags'].get('type') == 'route':
            for m in r['members']:
                if m['type'] == 'way':
                    herite.setdefault(m['ref'], r['tags'])
    connus = {e['tags'].get('name') for e in E if 'piste:type' in e.get('tags', {}) and not {'highway', 'waterway'} & e['tags'].keys()}
    lignes, surfaces, remontees = [], [], []
    for e in E:
        t = e.get('tags', {})
        if 'piste:type' in t and 'aerialway' not in t and (e['type'] == 'way' or t.get('type') == 'multipolygon'):
            if hors_service(t, 'piste:'):
                continue
            h = herite.get(e['id'], {}) if e['type'] == 'way' else {}
            propre = t.get('name', '')
            chemin = 'highway' in t or 'waterway' in t   # le nom peut alors être celui du chemin, pas de la piste
            garde = propre if propre in connus or not ROUTE.match(propre) else ''
            nom = t.get('piste:name') or ('' if chemin else propre) or h.get('piste:name') or h.get('name') or garde or t.get('piste:ref') or h.get('ref') or ''
            niveau = NIVEAU.get(t.get('piste:difficulty') or h.get('piste:difficulty'), 0)
            brut = int(bool(re.search('backcountry|mogul|^no$', t.get('piste:grooming', h.get('piste:grooming', '')))))
            liaison = int('downhill' not in t['piste:type'])
            if e['type'] == 'relation':
                for m in e['members']:
                    if m.get('role') == 'outer' and m.get('geometry'):
                        g = points(m['geometry'])
                        if g[0] == g[-1] and len(g) > 3:
                            surfaces.append((niveau, nom.strip(), g))
                continue
            if t.get('landuse') == 'winter_sports':   # contour d'un domaine entier, pas d'une piste
                continue
            g = points(e['geometry'])
            if len(g) < 2:
                continue
            if g[0] == g[-1] and t.get('area') != 'no' and (t.get('area') == 'yes' or len(g) > 3 and 'oneway' not in t):
                surfaces.append((niveau, nom.strip(), g))
            else:
                lignes.append(((niveau, brut, liaison, nom.strip()), g))
        elif e['type'] == 'way' and ('aerialway' in t or t.get('railway') == 'funicular'):
            genre = TYPE.get(t.get('aerialway') or 'funicular')
            if not genre or hors_service(t, 'aerialway:') or t.get('usage') in ('freight', 'industrial') \
                    or NAUTIQUE.search(' '.join(t.get(k, '') for k in ('sport', 'name', 'operator', 'description'))):
                continue
            if genre == 'Funiculaire' and t.get('tunnel') == 'yes':
                genre = 'Funiculaire souterrain'
            places = t.get('aerialway:occupancy', '')
            remontees.append((genre, t.get('name', '').strip(), int(places) if places.isdigit() else 0, points(e['geometry'])))
    lignes = recoller(lignes)
    if len(lignes) < MINI['pistes'] or len(remontees) < MINI['remontees']:
        sys.exit(f"Réponse incomplète ({len(lignes)} pistes, {len(remontees)} remontées) : l'ancien fichier est conservé.")
    genres = sorted({r[0] for r in remontees})
    sortie = {'date': d['osm3s']['timestamp_osm_base'], 'genres': genres,
              'lignes': [[*c, coder(simplifier(g))] for c, g in lignes],
              'surfaces': [[n, coder(simplifier(g, 1.5))] + ([nom] if seule else []) for (n, nom, g), seule in zip(surfaces, seules(surfaces, lignes))],
              'remontees': [[genres.index(t), n, p, coder(simplifier(g))] for t, n, p, g in remontees]}
    texte = "/* Pistes et remontées : © les contributeurs d'OpenStreetMap, licence ODbL 1.0 : https://opendatacommons.org/licenses/odbl/1-0/ . Fichier produit par maj-pistes.py, ne pas modifier à la main. */\nwindow.PISTES=" \
        + json.dumps(sortie, ensure_ascii=False, separators=(',', ':')) + ';\n'
    with open(SORTIE + '.tmp', 'w', encoding='utf-8') as f:
        f.write(texte)
    os.replace(SORTIE + '.tmp', SORTIE)
    print(f"{len(lignes)} pistes, {len(surfaces)} surfaces, {len(remontees)} remontées, données du {sortie['date'][:10]}, {len(texte.encode()) // 1024} Ko")


if __name__ == '__main__':
    main()
