"""Compare discovery work under the old and the integer threshold; check the old mode against the measured campaign."""
import csv,sys,re
from collections import defaultdict
from pathlib import Path
aud=Path(sys.argv[1]); camp=Path(sys.argv[2]); only=sys.argv[3].split(',') if len(sys.argv)>3 else None
CNT=["seed_nodes","discovery_nodes","candidates","fresh","gap_rejected","tracked_seed","tracked","answers"]
cells=list(csv.DictReader(open(camp/'results/9950x/cells.tsv',encoding='utf-8'),delimiter='\t'))
for f in sorted(aud.glob('*.csv')):
    ds=f.stem
    if only and ds not in only: continue
    A=list(csv.DictReader(open(f)))
    pair=defaultdict(dict)
    for r in A: pair[(r['scenario'],r['label'],r['lambda'],r['reg_flag'],r['delta'],r['abs_b'],r['batches'],r['old_part'])][r['mode']]=r
    n=same=0; diff=[]; mn=None
    for k,v in pair.items():
        if len(v)<2: print("INCOMPLETE",ds,k,list(v)); continue
        o,w=v['old'],v['new']; n+=1
        for m in (o,w):
            t=int(m['threshold'])
            if mn is None or t<mn[0]: mn=(t,m['mode'],k)
        d=[c for c in CNT if o[c]!=w[c]]
        if d: diff.append((k,d,o,w))
        else: same+=1
    print(f"{ds}: cells {n}, all counts equal {same}, differ {len(diff)}, fallbacks {sum(int(r['fallbacks']) for r in A)}, smallest threshold {mn}")
    by=defaultdict(int)
    for k,d,o,w in diff: by[tuple(d)]+=1
    print("   differing counters:",dict(by))
    if diff:
        for c in ("discovery_nodes","candidates","fresh","tracked","answers"):
            rel=max(((int(o[c])-int(w[c]))/max(1,int(o[c])),k[:3],o[c],w[c]) for k,d,o,w in diff)
            print(f"   {c}: largest relative drop {100*rel[0]:.3f}% at {rel[1:]}, any increase {any(int(w[c])>int(o[c]) for _,_,o,w in diff)}")
    # campaign check
    exp='SUITE' if ds=='KOSARAK' else 'SUITE-RN'
    runs=[camp/c['run_dir']/'results.csv' for c in cells if c['experiment']==exp and c['dataset']==ds and c['status']=='OK']
    idx=defaultdict(set)
    for r in A:
        if r['mode']=='old': idx[(r['scenario'],r['label'],float(r['delta']),r['abs_b'],r['batches'])].add((r['tracked_seed'],r['tracked'],r['answers']))
    ok=bad=no=0; ex=set(); seen=set()
    for p in runs:
        for row in csv.DictReader(open(p,encoding='utf-8')):
            if not row['algorithm'].startswith('P-RIncHUSP') or row['status']!='OK' : continue
            sc=row['scenario'].split('-')[0]; key=(sc,row['distribution'],float(row['minUtilRatio']),row['abs_b'],row['n_batches'])
            tr=(row['tracked_seed'],row['tracked'],row['hs_count'])
            if (key,tr,row['algorithm']) in seen: continue
            seen.add((key,tr,row['algorithm']))
            if key not in idx: no+=1; ex.add(('nokey',)+key+(row['algorithm'],)); continue
            if tr in idx[key]: ok+=1
            else: bad+=1; ex.add(('MISMATCH',)+key+(row['algorithm'],row['mu'],tr,tuple(idx[key])[:3]))
    print(f"   campaign rows (distinct): reproduced {ok}, mismatch {bad}, no audit cell {no}")
    for e in sorted(ex,key=str)[:12]: print("     ",e)
