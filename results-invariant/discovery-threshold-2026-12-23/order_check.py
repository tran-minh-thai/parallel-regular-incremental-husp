import re,sys
L,D=sys.argv[1:]
src={'SIGN':'SIGN.txt','LEVIATHAN':'LEVIATHAN.txt','BIBLE':'BIBLE.txt','FIFA':'FIFA.txt','KOSARAK':'kosarak_sequences.txt','C8T1S5I8N5K':'data.slen_8.tlen_1.seq.patlen_5.lit.patlen_8.nitems_5000_spmf.txt'}
def rel(p):
    for l in open(p):
        ev=[tuple(re.findall(r'(\d+)\[',e)) for e in l.split('-1')]; ev=[e for e in ev if e]
        if ev: yield tuple(ev)
def spmf(p):
    for l in open(p,errors='replace'):
        if l[:1] in '@#%': continue
        ev=[tuple(e.split()) for e in l.replace('-2','').split('-1')]; ev=[e for e in ev if e]
        if ev: yield tuple(ev)
for d,f in src.items():
    a=list(rel(f'{D}/{d}_seq.txt')); b=list(spmf(f'{L}/02_ChuanSPMF/spmf-chuoi-goc/{f}'))
    n=min(len(a),len(b)); same=sum(x==y for x,y in zip(a,b)); srt=sum(tuple(tuple(sorted(e)) for e in x)==tuple(tuple(sorted(e)) for e in y) for x,y in zip(a,b))
    print(d,'release',len(a),'SPMF',len(b),'same position',same,'(items sorted)',srt,'multiset equal',sorted(a)==sorted(b),flush=True)
