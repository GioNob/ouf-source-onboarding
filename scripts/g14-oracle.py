"""Offline G14 oracle. PYTHONPATH points to the immutable prototype. Never publish the external corpus."""
import collections
import hashlib
import json
import sys
from pathlib import Path

import aggancio as a
from regole import G14

ROOT = Path(__file__).resolve().parents[1] / 'contracts' / 'ouf.codelist.v3'
REASONS = dict(zip(('vuoto', 'esatto fuori contesto', 'esatto', 'omonimo', 'negazione rovinata',
                    'altra voce vicina', 'unico', 'debole', 'piu candidati', 'parziale', 'nessuno',
                    'esatto cessata', 'unico cessata'),
                   'EMPTY OUTSIDE_CONTEXT EXACT HOMONYM DAMAGED_NEGATION CLOSE_RIVAL UNIQUE WEAK MULTIPLE PARTIAL NONE EXACT_RETIRED UNIQUE_RETIRED'.split()))


def expected(v, value, context):
    kind, entity, reason = v.classifica(value, context)
    return [{'P': 'POSITIVE', 'N': 'NEGATIVE', 'D': 'DOUBT'}[kind], v.voce(entity), REASONS[reason]]


def external(path):
    import misura as m
    words = {w for entries in m.D['voc'].values() for _, labels, _ in entries
             for label in labels for w, _ in a.gettoni(label)}
    print('tokens', len(words), flush=True)
    total = 0
    delta = collections.Counter()
    with open(path, 'w', encoding='utf8', newline='\n') as out:
        for i, (name, active) in enumerate(m.D['voc'].items()):
            v = m.vocabolario(name, 'G14')
            retired = m.CE['cessate'].get(name, [])
            stable = m.CE['stabile']
            minimal = a.Vocabolario(active, G14, (), retired, stable)
            cases = []
            for ctx in (False, True):
                if ctx and not any(c for _, _, c in active):
                    continue
                for _, _, value, context, _ in m.casi(name, 'tutti', 341, 115, ctx):
                    result = expected(v, value, context)
                    reduced = expected(minimal, value, context)
                    if result != reduced:
                        delta[result[0], reduced[0]] += 1
                    cases.append([value, context, *result])
            group = dict(active=[[v.voce(stable.get(x, x)) if retired else x, list(labels), sorted(c),
                                  stable.get(x, x) if retired else x] for x, labels, c in active],
                         retired=[[x, list(labels), sorted(c), x] for x, labels, c in retired],
                         cases=cases)
            print(json.dumps(group, ensure_ascii=False), file=out, flush=True)
            total += len(cases)
            print(i, total, delta, flush=True)
            m.CACHE.clear()
    print('total', total, delta)



def tables():
    import misura as m
    words = {w for entries in m.D['voc'].values() for _, labels, _ in entries
             for label in labels for w, _ in a.gettoni(label)}
    with (ROOT / 'g14.txt').open('w', encoding='utf8', newline='\n') as out:
        for group in [a.FUNZIONALI, a.NEGAZIONI, {k+y for k,z in a.TASTI.items() for y in z},
                      {''.join(sorted(x)) for x in a.OTTICI}, {chr(x)+chr(y) for x,y in a.SOMIGLIA.items()}]:
            print(*sorted(group), file=out)
        for i in range(0x110000):
            c = chr(i)
            if c.casefold() != c.lower() or len(c.lower()) != 1:
                print(i, c.casefold(), file=out)
        for digest in sorted(hashlib.sha256(w.encode()).hexdigest() for w in words):
            print(digest, file=out)

def synthetic():
    import random
    rng = random.Random(341)
    groups = []
    hashes = set((ROOT / 'g14.txt').read_text(encoding='utf8').splitlines())

    class Attested:
        def __contains__(self, value):
            return hashlib.sha256(value.encode()).hexdigest() in hashes

    for group in range(6):
        def word():
            return ''.join(rng.choice('bcdfghjkmprstvwxyz') + rng.choice('aeiou') for _ in range(4))
        active, retired, values = [], [], []
        for i in range(20):
            x, y = word(), word()
            ident = f'urn:g{group}:{i}'
            other = ident + ':other'
            ctx = ident + ':ctx'
            old = word()
            labels = [x, x+' '+y, 'non '+x+' '+y, y+' 42', y]
            active.append([ident, labels, [ctx], ident])
            active.append([other, [y], [other+':ctx'], other])
            retired.append([old_id := ident+':old', [old], [ctx], old_id])
            values.extend([(x, None), (x.upper(), None), (old, None), (y, ctx), (x[:2]+'. '+y, None),
                           (x[1:], None), (x[:1]+x[2]+x[1]+x[3:], None), (x+y, None),
                           (x+' nn '+y, None), (x+' '+y, other), (y, None), (y+' 43', None),
                           (x+' extra', None), (x[:4]+'q'+x[5:], None), (x+' 11', None),
                           (x+' '+y+' extra', None), (x[1:]+y[1:], None)])
            values.extend((word()+word(), None) for _ in range(5))
        active.extend([['urn:a', ['Mivora'], [], 'urn:a'], ['urn:b', ['Mivora'], ['urn:a'], 'urn:b'],
                       ['urn:c', ['Lavora'], [], 'urn:c'], ['urn:d', ['Ravore'], [], 'urn:d'],
                       ['urn:e', ['Dravix'], ['urn:p'], 'urn:e'], ['urn:f', ['Gravor'], [], 'urn:f']])
        values[:0] = [('Dravox', None), ('Dravox', 'urn:p'), ('Mivora', None), ('Lavore', None), ('', None), ('n.d.', None), ('#', None)]
        vocab = a.Vocabolario([r[:3] for r in active], G14, Attested(), [r[:3] for r in retired])
        cases = []
        counts = collections.Counter()
        for value, ctx in values:
            answer = expected(vocab, value, ctx)
            if counts[answer[0]] < 40:
                cases.append([value, ctx, *answer])
                counts[answer[0]] += 1
        assert len(cases) == 120, counts
        assert cases[0][4] == 'CLOSE_RIVAL' and cases[1][2] == 'POSITIVE'
        groups.append(dict(active=active, retired=retired, cases=cases))
    (ROOT / 'oracle.json').write_text(json.dumps(groups, ensure_ascii=False, separators=(',', ':'))+'\n',
                                      encoding='utf8', newline='\n')


if __name__ == '__main__':
    if sys.argv[1] == '--synthetic':
        synthetic()
    elif sys.argv[1] == '--tables':
        tables()
    else:
        external(sys.argv[1])
