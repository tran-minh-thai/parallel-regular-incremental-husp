"""Does ceil(delta * U) in double arithmetic ever exceed the exact ceiling at a prefix the experiments query or seed on?

usage: python3 rounding_check.py <directory with NAME_seq.txt and NAME_eui.txt>
The miners compute Math.ceil(ratio * utility) on doubles; Python floats are the same IEEE 754 doubles. The exact value uses fractions.
"""
import math
import re
import sys
from fractions import Fraction

DIR = sys.argv[1]
RUNS = [('SIGN', '0.005'), ('LEVIATHAN', '0.005'), ('BIBLE', '0.005'), ('C8T1S5I8N5K', '0.001'),
        ('FIFA', '0.05'), ('FIFA', '0.04'), ('KOSARAK', '0.015')]         # FIFA: suite, query schedules
SWEPT = {'SIGN', 'LEVIATHAN', 'BIBLE', 'C8T1S5I8N5K'}          # FIFA and KOSARAK run at the declared delta only
MULTIPLES = ['1', '1.5', '2', '3', '0.5', '0.25']
LAMBDAS = ['0.4', '0.7', '0.9', '1', '1.5', '2', '3']


def equal_batches(k, old):
    return [old] + [(1 - old) / (k - 1)] * (k - 1)


SPLITS = [[.25] * 4, [.1, .2, .3, .4], [.4, .1, .4, .1], [.4, .3, .2, .1]]
SPLITS += [equal_batches(k, .25) for k in (2, 4, 8, 16, 32, 64)] + [equal_batches(21, .5), equal_batches(11, .9)]

measured_bad = other_bad = 0
seed = {x: [0, 0, 0] for x in LAMBDAS}
for name, delta in RUNS:
    unit = {}
    for line in open(f'{DIR}/{name}_eui.txt'):
        f = re.split('[,: \t]+', line.strip())
        if len(f) >= 2 and f[0].isdigit():
            unit[f[0]] = int(f[1])
    total = [0]                                                 # total utility of every prefix
    for line in open(f'{DIR}/{name}_seq.txt'):
        hits = re.findall(r'(\d+)\[(\d+)\]', line)
        if hits:
            total.append(total[-1] + sum(unit[i] * int(q) for i, q in hits))
    n = len(total) - 1
    cuts = set()
    for shares in SPLITS:
        at = 0
        for i, x in enumerate(shares):
            at += n - at if i == len(shares) - 1 else max(0, min(math.floor(n * x + .5), n - at))
            cuts.add(at)
    for m in MULTIPLES:
        exact = Fraction(delta) * Fraction(m)
        integral = differ = 0
        for c in cuts:
            e = exact * total[c]
            integral += e.denominator == 1
            differ += math.ceil(float(delta) * float(m) * total[c]) != math.ceil(e)
        used = m == '1' or name in SWEPT
        measured_bad += differ if used else 0
        other_bad += 0 if used else differ
        print(f"{name:12s} delta {delta:5s} x {m:4s} {'run' if used else 'never run':9s} prefixes {len(cuts)} exact product integral {integral} double ceiling differs {differ}")
    for c in cuts:
        base = math.ceil(Fraction(delta) * total[c])
        for x in LAMBDAS:
            e = Fraction(x) * base
            seed[x][0] += 1
            seed[x][1] += e.denominator == 1
            seed[x][2] += math.ceil(float(x) * base) != math.ceil(e)
print('seed factor, ceil(lambda * minUtil): [products, integral, differ]', seed)
# every delta of the ten data sets of the query schedules, at totals where the exact product is an integer
for s in ('0.0002', '0.0005', '0.001', '0.0015', '0.002', '0.003', '0.005', '0.0075', '0.01', '0.015', '0.04', '0.05'):
    q = Fraction(s)
    wrong = sum(math.ceil(float(s) * (q.denominator * k)) != q.numerator * k for k in range(1, 100001))
    print(f'delta {s}: 100000 totals with an integral product, ceiling one too high at {wrong}')
    measured_bad += wrong
print('witness that the two ceilings can differ: 0.07 * 100 =', 0.07 * 100, '-> ceiling', math.ceil(0.07 * 100), 'exact 7')
print(f'RESULT: at thresholds the experiments run, {measured_bad} differ; at thresholds never run, {other_bad} differ')
