import collections,json,math,pathlib,re,sys
d=pathlib.Path(sys.argv[1])
expected=int(sys.argv[2])
def read(p):
    return [json.loads(x) for x in p.read_text().splitlines()]
data=read(d/'pointplay.jsonl')
by={}; invited={}; sent={}
def attrs(line):
    return dict(re.findall(r'(\w+)=([^ ]+)',line))
for l in (d/'sdk.log').read_text().splitlines():
    if l.startswith('POINTAPP bye_response '):
        a=attrs(l); by.setdefault(a['call'],[]).append(a)
    elif l.startswith('POINTAPP event=INVITE_OK '):
        a=attrs(l); invited.setdefault(a['call'],[]).append(a)
    elif l.startswith('POINTAPP sent '):
        a=attrs(l); sent[(a['call'],a['kind'])]=int(a['nano'])
rounds={}; measured=[]; wire_fail=[]
for r in data:
    call=r.get('call_id')
    rec={**r}
    def dt(end,start):
        return (end-start)/1_000_000
    if r['invite_ack_wire_ok'] and len(invited.get(call,[]))==1 and invited[call][0]['state']=='true' and (call,'invite') in sent:
        rec['invite_rt_ms']=dt(int(invited[call][0]['nano']),sent[(call,'invite')])
        rec['invite_response_to_ack_ms']=dt(r['invite_ack_wire_rx_ns'],r['invite_200_wire_send_ns'])
    if r['bye_ok_wire_sent'] and len(by.get(call,[]))==1 and by[call][0]['code']=='200' and int(by[call][0]['cseq'])==r['cseq_bye'] and (call,'bye') in sent:
        rec['bye_rt_ms']=dt(int(by[call][0]['nano']),sent[(call,'bye')])
        rec['full_rt_ms']=dt(int(by[call][0]['nano']),r['invite_submit_ns'])
    if not all(key in rec and rec[key]>=0 for key in ('invite_rt_ms','bye_rt_ms','full_rt_ms')):
        wire_fail.append((r['round'],r['device']))
    measured.append(rec)
def quant(vals,total):
    a=sorted(vals+[math.inf]*(total-len(vals)))
    return {f'p{q}_ms':(x if math.isfinite(x) else None) for q in (50,95,99,100) for x in [a[math.ceil(q/100*len(a))-1]]}
out=dict(planned=expected,attempted=len(data),failed=expected-len(data)+len(wire_fail),distinct_dialogs=len({r.get('call_id') for r in data if r.get('call_id')}),unmatched_invites=set(invited)-set(r.get('call_id') for r in data),unmatched_byes=set(by)-set(r.get('call_id') for r in data))
out={k:sorted(v) if isinstance(v,set) else v for k,v in out.items()}
for k in ('invite_rt_ms','bye_rt_ms','full_rt_ms'):
    a=[r[k] for r in measured if k in r and r[k]>=0]
    out[k]=dict(ok=len(a),**quant(a,max(expected,len(data))))
out['latency_p99_under_1s']=all(out[k]['p99_ms'] is not None and out[k]['p99_ms']<1000 for k in ('invite_rt_ms','bye_rt_ms','full_rt_ms'))
assert len({(r['round'],r['device']) for r in data})==len(data)
with (d/'pointplay-verified-rows.jsonl').open('w') as f:
    for m in measured:print(json.dumps(m),file=f)
(d/'pointplay-summary.json').write_text(json.dumps(out,indent=2)+'\n')
print(json.dumps(out))
assert len(data)==expected and out['latency_p99_under_1s'] and not out['failed'] and out['distinct_dialogs']==expected and not out['unmatched_invites'] and not out['unmatched_byes']
