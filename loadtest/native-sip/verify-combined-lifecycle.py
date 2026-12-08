import array, collections, json, math, pathlib, re, sys
d=pathlib.Path(sys.argv[1]); shape=sys.argv[2]
assert shape in ('smoke','acceptance')
n,rounds=(128,3) if shape=='smoke' else (10_000,120)
read=lambda p:[json.loads(x) for x in (d/p).read_text().splitlines()]
summary={}
wire=read('wire.jsonl')
sched=next(v for v in wire if v['phase']=='schedule')
assert sched['end_ns']-sched['anchor_ns']==rounds*5_000_000_000
rows=[v for v in wire if v['phase']=='round']
pending_failures=[]
def check(test,msg):
    if not test: pending_failures.append(msg)
check(len(rows)==rounds,'incomplete_round_export')
if len(rows)==rounds:
    assert {v['round'] for v in rows}==set(range(1,rounds+1))
    raw=array.array('I')
    with (d/'raw-microseconds.bin').open('rb') as f:raw.fromfile(f,2*n*rounds)
    sentinel=2**32-1
    total=n*rounds
    p99s=[]
    acks=sent=0
    measured_times=array.array('I')
    measured_send_delays=array.array('I')
    for i,row in enumerate(rows):
        assert row['round']==i+1 and row['attempted']==n
        lt=raw[i*n:(i+1)*n]; ls=raw[total+i*n:total+(i+1)*n]
        assert len(lt)==len(ls)==n
        for a,b in zip(lt,ls):
            assert a==sentinel or b!=sentinel
        a=n-lt.count(sentinel); b=n-ls.count(sentinel); acks+=a; sent+=b
        assert a==row['acks'] and b==row['actual_sends']
        t=sorted(lt)[math.ceil(.99*n)-1]
        m=t/1000 if t<sentinel else None
        assert m==row['p99_ms']
        p99s.append(m)
        measured_times.extend(lt)
        measured_send_delays.extend(ls)
    def qs(values):
        if not values:return {}
        s=sorted(values)
        return {f'p{q}_ms':(a/1000 if a!=sentinel else None) for q in (50,90,95,99,100) for a in [s[math.ceil(q/100*len(s))-1]]}
    summary.update(rounds=rounds,attempted=total,actual_sends=sent,acks=acks,total_gate_fail_rounds=sum(x is None or x>=1000 for x in p99s),max_finite_round_p99=max((x for x in p99s if x is not None),default=None),all_heartbeat_rt=qs(measured_times),all_send_lag=qs(measured_send_delays))
    check(summary['total_gate_fail_rounds']==0,'one_or_more_5s_heartbeat_windows_fail_p99')
life=read('lifecycle.jsonl')
device_set=set(range(1,n+1))
stats={}
for phase in ('register','renew','logout'):
    r=[x for x in life if x['phase']==phase]
    stats[phase]={'attempts':len(r),'passed':sum(v['ok'] for v in r),'distinct_ok_devices':len({v['device'] for v in r if v['ok']}),
        'total_rt':qs([(v['end_ns']-v['start_ns'])//1000 if v['ok'] else sentinel for v in r])}
    if phase in ('register','logout'):
        check(len(r)==n and {v['device'] for v in r if v['ok']}==device_set,f'{phase}_identity_inventory')
    elif shape=='acceptance':
        good=collections.Counter(v['device'] for v in r if v['ok'])
        check(len(r)==n*4 and good=={i:4 for i in device_set},'renew_per_identity')
summary['lifecycle']=stats
samples=[]
for ln in (d/'sdk.log').open():
    if ln.startswith('POINTAPP resource '):
        samples.append({k:int(v) for k,v in re.findall(r'(\w+)=(-?\d+)',ln)})
samples.sort(key=lambda q:q['nano'])
summary['max_jvm_metrics_gap_seconds']=max([(b['nano']-a['nano'])/1e9 for a,b in zip(samples,samples[1:])],default=None)
if samples:
    summary['server']={'samples':len(samples),'dialog_peak':max(x['dialogs'] for x in samples),'dialog_final':samples[-1]['dialogs'],'gc_count':samples[-1]['gc_count'],'gc_time_ms':samples[-1]['gc_ms'],'heap_used_peak_mib':max(x['heap_used'] for x in samples)/1048576,'heap_post_gc_observed_peak_mib':max(x['heap_post_gc'] for x in samples)/1048576}
    check(samples[-1]['dialogs']==0,'native_dialog_registry_not_zero')
usable=read('usage.jsonl')
if usable:
    summary['proc']={v:{'base':usable[0][v],'peak':max(s[v] for s in usable),'final':usable[-1][v]} for v in ('threads','rss_kib','fd')}
final=(d/'final.txt').read_text().strip()
check(' sessions=0 ' in final,'native_session_registry_not_zero')
summary['native_final']=final
summary['failures']=pending_failures
(d/'verified-combined-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
print(json.dumps(summary,ensure_ascii=False))
raise SystemExit(bool(pending_failures))
