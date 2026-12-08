#!/usr/bin/env python3
"""Offline report generator for the local native Sip-Proxy GB28181 fixture."""
import argparse, array, csv, html, json, math, re, sys
from pathlib import Path

TIMEOUT=0xffffffff
SK='—'
ESC=lambda x:html.escape(str(x),quote=True)
FMT=lambda v,d=2: SK if v is None else f'{v:,.{d}f}'
KEYS=('p50','p95','p99','max')
COLORS=['#076ec2','#007f73','#a74716','#7240ba']
def rows(p):
    if not p.is_file():return []
    with p.open() as f:return [json.loads(s) for s in f if s.strip()]
def nearest(samples,q):
    n=len(samples)
    if not n:return None
    value=samples[math.ceil(n*q)-1]
    return None if value==TIMEOUT else value/1000
def stats(values):
    values=sorted(values)
    return dict(zip(KEYS,[nearest(values,q) for q in (.5,.95,.99,1)]))
def ms_stats(values):
    return stats([TIMEOUT if n is None else round(n*1000) for n in values])
def parse_pairs(line):
    return dict(re.findall(r'([a-zA-Z_]+)=([^\s]+)',line))
def parse_log(log):
    sdk=[];res=[];bycall={}
    for line in log.splitlines():
        if line.startswith('STOCK_SIP '):
            sdk.append({k:int(v) for k,v in parse_pairs(line).items() if v.isdecimal()})
        if not line.startswith('POINTAPP '):continue
        item=parse_pairs(line)
        if line.startswith('POINTAPP resource '):
            res.append({k:int(v) for k,v in item.items()})
        else:
            c=item.get('call')
            if not c or not item.get('nano','').isdecimal():continue
            slot=bycall.setdefault(c,{})
            if line.startswith('POINTAPP sent ') and item.get('kind') in ('invite','bye'):
                slot[item['kind']+'_sent']=int(item['nano'])
            if (item.get('event')=='INVITE_OK' and item.get('state')=='true'):
                slot['invite_ok']=int(item['nano'])
            if line.startswith('POINTAPP bye_response ') and item.get('code')=='200':
                slot['bye_ok']=int(item['nano'])
                slot['bye_cseq']=int(item['cseq'])
    return sdk,res,bycall
def report_tcp(path, requested):
    wire=rows(path/'wire.jsonl')
    steady=[r for r in wire if r.get('phase')=='round']
    progress=[r for r in wire if r.get('phase')=='progress']
    plan=next((r for r in wire if r.get('phase')=='registered'),{})
    summary=next((r for r in reversed(wire) if r.get('phase')=='summary'),{})
    chosen=(steady or progress)
    n=plan.get('expected',0)
    schedule=next((r for r in wire if r.get('phase')=='schedule'),{})
    total_rounds=summary.get('rounds',schedule.get('rounds') or len(steady) or max((r['round'] for r in progress),default=0))
    num=requested or total_rounds
    chosen=[x for x in chosen if x['round']<=num]
    raw=path/'raw-microseconds.bin'
    actual={};lags={};bad=0
    if raw.is_file() and steady and summary and total_rounds and n:
        assert raw.stat().st_size==n*total_rounds*8,'length inconsistent (raw format uint32)'
        lat=array.array('I'); delays=array.array('I')
        assert lat.itemsize==4
        count=n*min(num,total_rounds)
        with raw.open('rb') as f:
            lat.fromfile(f,count)
            f.seek(n*total_rounds*4)
            delays.fromfile(f,count)
        if sys.byteorder=='big':lat.byteswap();delays.byteswap()
        assert [r['round'] for r in steady]==list(range(1,total_rounds+1)),'non-consecutive final rounds'
        for r in chosen:
            a=(r['round']-1)*n
            v=lat[a:a+n]
            l=delays[a:a+n]
            sent=n-l.count(TIMEOUT)
            assert len(v)==n and r['attempted']==n and r['misses']==v.count(TIMEOUT) and r['acks']==n-v.count(TIMEOUT)
            assert r['ge_1s']==sum(i>=1_000_000 for i in v)
            assert sent>=r['acks']
            r.update({'lat_'+k:v for k,v in stats(v).items()})
            r.update({'sched_'+k:v for k,v in stats(l).items()})
            if 'actual_sends' in r:
                assert r['actual_sends']==sent,'per-round actual send mismatch'
            if 'actual_sends' in r or r['misses']==0:r['sends']=sent
            else:r['ack_recorded_sends']=sent  # Legacy fixture lag is written only after a matching ACK.
        actual=stats(lat); lags=stats(delays)
        bad=lat.count(TIMEOUT)
    else:
        for r in chosen:
            r['lat_p99']=r.get('p99_ms');r['sched_p99']=r.get('schedule_p99_ms')
            if 'actual_sends' in r:r['sends']=r['actual_sends']
    log=path/'sdk.log'
    sdk,jvm,points=parse_log(log.read_text(errors='replace') if log.is_file() else '')
    if jvm and sdk and len(jvm)==len(sdk):
        for a,b in zip(jvm,sdk): a.update({k:v for k,v in b.items() if k not in a})
    else:
        # A still-running log may have written its last counter but not the matching resource sample.
        for a,b in zip(jvm,sdk):a.update({k:v for k,v in b.items() if k not in a})
    final=path/'final.txt'
    final_native={}
    if final.is_file():
        val=final.read_text()
        if val.startswith('STOCK_SIP '):final_native={k:int(v) for k,v in parse_pairs(val).items() if v.isdecimal()}
        if not final_native:
            try:final_native=json.loads(val)
            except ValueError:pass
    proc=rows(path/'usage.jsonl')
    pp=rows(path/'pointplay.jsonl')
    if pp and num:
        pp=[p for p in pp if not p.get('round') or p['round']<=num]
    if pp and 'phase' in pp[0]:
        pp=[p for p in pp if p.get('phase')=='transaction']
    pointdata=[]
    calls=set()
    for p in pp:
        c=p.get('call_id')
        ob=points.get(c,{})
        match=bool(c) and c not in calls
        if c:calls.add(c)
        checks=(p.get('cseq_invite'),p.get('cseq_bye'))
        seq_ok=all(isinstance(x,int) for x in checks) and checks[1]==checks[0]+1
        def delta(a,b):
            return (b-a)/1e6 if isinstance(a,int) and isinstance(b,int) and b>=a else None
        inv=delta(ob.get('invite_sent'),ob.get('invite_ok'))
        bye=delta(ob.get('bye_sent'),ob.get('bye_ok'))
        if not seq_ok or ob.get('bye_cseq')!=checks[1]:bye=None
        wire_ok=bool(p.get('invite_ack_wire_ok') and p.get('bye_ok_wire_sent'))
        ok=match and seq_ok and wire_ok and inv is not None and bye is not None
        pointdata.append(dict(round=p.get('round'),pointplay_attempted=p.get('pointplay_attempted'),ok=ok,invite_rt_ms=inv,bye_rt_ms=bye,
                              dialog_rt_ms=delta(ob.get('invite_sent'),ob.get('bye_ok')) if ok else None,
                              invite_ack_rt_ms=delta(p.get('invite_200_wire_send_ns'),p.get('invite_ack_wire_rx_ns')) if ok else None,
                              device=p.get('device'),error=p.get('error')))
    sdk_last=sdk[-1] if sdk else {}
    if final_native: sdk_last=final_native
    phase_points=[p for p in wire if p.get('phase') in ('schedule','anchor','steady') or 'anchor_ns' in p]
    origin_ns=next((r.get('origin_ns') or r.get('anchor_ns') or r.get('steady_origin_ns') or r.get('at_ns') for r in phase_points if (r.get('origin_ns') or r.get('anchor_ns') or r.get('steady_origin_ns') or r.get('at_ns'))),None)
    life=rows(path/'lifecycle.jsonl')
    recover=rows(path/'recovery.jsonl')
    return dict(recover=recover,life=life,n=n,num=num,chosen=chosen,total_rounds=total_rounds,actual=actual,lags=lags,raw=bool(actual),
                bad=bad,sdk=sdk,sdk_last=sdk_last,jvm=jvm,proc=proc,pp=pointdata,plan=plan,summary=summary,origin=origin_ns,
                finalized=final.is_file() and bool(final_native))

def buckets(points, limit=300):
    if len(points)<=limit:return points
    w=math.ceil(len(points)/limit)
    return [max(points[i:i+w],key=lambda p:p[1]) for i in range(0,len(points),w)]
def svg_chart(title,units,traces,gate=None,desc=''):
    allpts=[(x,y) for _,pts in traces for x,y in pts if isinstance(y,(int,float)) and math.isfinite(y)]
    if not allpts:return f'<article><h3>{ESC(title)}</h3><p class="missing">未采集或尚未完成。</p></article>'
    x0=min(p[0] for p in allpts); x1=max(p[0] for p in allpts)
    ymax=max(p[1] for p in allpts) or 1
    if gate is not None and gate<=ymax*1.5:ymax=max(gate,ymax)
    ymax*=1.06
    xp=lambda x:64+(x-x0)*500/(x1-x0 or 1)
    yp=lambda y:170-y*134/ymax
    elements=[]
    for j in range(5):
        v=j*ymax/4;y=yp(v)
        elements.append(f'<line x1="64" y1="{y:.1f}" x2="564" y2="{y:.1f}" stroke="#dbe2eb"/><text x="58" y="{y+4:.1f}" text-anchor="end">{v:,.1f}</text>')
    for j in range(5):
        x=64+j*125;v=x0+(x1-x0)*j/4
        elements.append(f'<text x="{x:.1f}" y="190" text-anchor="middle">{v:.0f}s</text>')
    if gate is not None and gate<=ymax:
        y=yp(gate)
        elements.append(f'<line x1="64" y1="{y:.1f}" x2="564" y2="{y:.1f}" stroke="#aa3a24" stroke-width="1.5" stroke-dasharray="6 5"/>')
    legend=[]
    for idx,(name,pts) in enumerate(traces):
        pts=[(x,y) for x,y in pts if isinstance(y,(int,float)) and math.isfinite(y) and y>=0]
        if not pts:continue
        pts=buckets(pts)
        color=COLORS[idx%len(COLORS)]
        seq=' '.join(f'{xp(x):.1f},{yp(y):.1f}' for x,y in pts)
        if len(pts)>1:elements.append(f'<polyline fill="none" stroke="{color}" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" points="{seq}"/>')
        if len(pts)<16:
            elements.extend(f'<circle cx="{xp(x):.1f}" cy="{yp(y):.1f}" r="2.5" fill="{color}"><title>{ESC(name)} {y:.3f} {ESC(units)} @ {x:.2f}s</title></circle>' for x,y in pts)
        legend.append(f'<span><b style="color:{color}">●</b> {ESC(name)}</span>')
    return f'<article><h3>{ESC(title)} <small>{ESC(units)}</small></h3><svg role="img" aria-label="{ESC(title)}" viewBox="0 0 584 199">{"".join(elements)}</svg><div class="legend">{"".join(legend)}</div><p class="note">{ESC(desc)}</p></article>'

def writecsv(path,seq):
    may=list(seq)
    keys=list(dict.fromkeys(k for row in may for k in row))
    with path.open('x',newline='',encoding='utf-8-sig') as f:
        w=csv.DictWriter(f,fieldnames=keys)
        w.writeheader()
        w.writerows(may)

def main():
    ap=argparse.ArgumentParser()
    ap.add_argument('--run',type=Path,required=True)
    ap.add_argument('--output',type=Path,required=True,help='must not exist; prevents rewriting old reports')
    ap.add_argument('--rounds',type=int,default=None)
    ap.add_argument('--label',default='单实例 TCP 验收证据')
    ap.add_argument('--acceptance',action='store_true',help='assert the exact 10000 × 120 joint proof, never use for smoke/historical')
    opts=ap.parse_args()
    t=report_tcp(opts.run,opts.rounds)
    r=t['chosen']
    lat=t['actual'];delays=t['lags'];n=t['n'];nround=t['num'];q=t['pp'];rfull=t['raw'] and len(r)==nround and all(x['round']==i+1 for i,x in enumerate(r))
    counts=dict(good=sum(x['acks'] for x in r),miss=sum(x['misses'] for x in r),slow=sum(x['ge_1s'] for x in r),renew=sum(x['renew'] for x in r))
    ex=t['summary'];native=t['sdk_last'];final=t['finalized'];qok=sum(p['ok'] for p in q)
    registered=t['plan'].get('actual')
    exact_window=(rfull and n==10000 and nround==120 and t['total_rounds']==120)
    life=t['life']
    recover=[x for x in t['recover'] if not x.get('round') or x['round']<=nround]
    rec_counts={}
    for x in recover:
        k=x.get('phase') or 'other'
        rec_counts[k]=rec_counts.get(k,0)+1
    def life_rows(phase):
        return [x for x in life if x.get('phase')==phase]
    lifec={k:life_rows(k) for k in ('register','renew','logout')}
    def life_stats(k):
        seq=lifec[k]
        return ms_stats([(x['end_ns']-x['start_ns'])/1e6 if x.get('ok') and isinstance(x.get('end_ns'),int) and isinstance(x.get('start_ns'),int) and x['end_ns']>=x['start_ns'] else None for x in seq])
    life_verified=bool(life) and all(x.get('ok') for x in life) and len(lifec['renew'])==counts['renew'] and all(
        len(lifec[k])==n and {x['device'] for x in lifec[k]}==set(range(1,n+1)) for k in ('register','logout'))
    full_sends=sum(x.get('sends',0) for x in r) if r and all('sends' in x for x in r) else None
    rt_ok=exact_window and all(r1.get('lat_p99') is not None and r1['lat_p99']<1000 for r1 in r)
    drain_ok=final and ex.get('logout')==n==native.get('offline') and native.get('sessions')==0
    after_play=[x for x in t['jvm'] if x.get('sessions')==0]
    target_pp=(len(q)==1200 and qok==1200 and all(sum(p['round']==i for p in q)==10 for i in range(1,121))
                and bool(after_play) and after_play[-1].get('dialogs')==0
                and all(ms_stats([p[k] for p in q])['p99']<1000 for k in ('invite_rt_ms','bye_rt_ms')))
    counts_ok=final and counts['good']==native.get('keepalive') and (counts['renew']+n==native.get('register')) and not ex.get('errors')
    register_ok=registered==n
    if not opts.acceptance:
        status='独立诊断' if r else '尚在取证'
    else:
        status='完整通过' if rt_ok and drain_ok and target_pp and counts_ok and register_ok and life_verified and full_sends==10000*120 else '尚未通过或证据不齐'
    anchor=t['origin']
    prs=t['proc'];jvm=t['jvm'];sdk=t['sdk']
    start=anchor or (prs[0]['at_ns'] if prs else jvm[0]['nano'] if jvm else 0)
    for o in prs:o['elapsed_s']=(o['at_ns']-start)/1e9
    for i,o in enumerate(jvm):
        o['elapsed_s']=(o['nano']-start)/1e9
        if i and o['nano']>jvm[i-1]['nano']:
            z=jvm[i-1]
            o['cpu_cores_pct']=max(0,(o['cpu_ns']-z['cpu_ns'])*100/(o['nano']-z['nano']))
            o['new_collections']=o['gc_count']-z['gc_count'];o['collection_time_ms']=o['gc_ms']-z['gc_ms']
    for o in sdk:o['from_first_sample_s']=(o['t']-sdk[0]['t'])/1000 if 't' in o and 't' in sdk[0] else None
    # On a diagnostic first-N slice, do not show later resource samples as if part of its window.
    if opts.rounds and anchor:
        showpr=[s for s in prs if s['elapsed_s']<=opts.rounds*5+5]; showj=[s for s in jvm if s['elapsed_s']<=opts.rounds*5+5]
    elif opts.rounds and not anchor:
        # There is no monotonic mapping from steady slot to monitor clock in older fixtures.
        showpr=prs;showj=jvm
    else:showpr=prs;showj=jvm
    tm=lambda data,key,unit=1:[(s['elapsed_s'],s[key]/unit) for s in data if isinstance(s.get(key),(int,float)) and s[key]>=0]
    per=lambda k:[(5*x['round'],x.get(k)) for x in r]
    speed=lambda k:[(5*x['round'],x[k]/5) for x in r if k in x]
    ps=lambda k:[(5*int(x['round'] or i+1),x[k]) for i,x in enumerate(q)]
    curve_time='资源采样轴以本轮稳态起点为 0，负值为注册前。' if anchor else '资源采样轴从监控开始计时，与心跳轮次轴不完全对齐。'
    cards=[
      svg_chart('心跳端到端延迟','ms',[(k.upper(),per('lat_'+k)) for k in KEYS],1000,'单笔实际发出至匹配回执，超时进入分位数。缺失的分位数不是 0。'),
      svg_chart('发端调度迟到','ms',[(k.upper(),per('sched_'+k)) for k in ('p50','p95','p99')],None,'计划时刻至实际发出，独立于 RT；历史发端日志仅在 ACK 匹配后写入发出时间。'),
      svg_chart('完成吞吐','次/秒',[('预定',speed('attempted')),('实际发出',speed('sends')),('匹配有效回执',speed('acks'))],None,'每轮实际回执数 ÷ 5 秒。未完成 ACK 不从分母中剔除。'),
      svg_chart('超时与慢事务','条/轮',[('未回执',per('misses')),('≥1 秒（含超时）',per('ge_1s'))]),
      svg_chart('鉴权续期','台/轮',[('续期成功',per('renew'))]),
      svg_chart('JVM 进程 CPU','% / 单核等价',[('5 秒采样',tm(showj,'cpu_cores_pct'))],None,'100% 为一个 CPU 核满载；不是宿主机整体利用率。'+curve_time),
      svg_chart('内存','MiB',[('进程 RSS',tm(showpr,'rss_kib',1024)),('JVM 已用堆',tm(showj,'heap_used',1048576)),('JVM 已提交堆',tm(showj,'heap_committed',1048576)),('最近 GC 后堆',tm(showj,'heap_post_gc',1048576))],None,'RSS 不是 JVM 堆；GC 后值由 JVM 通知更新，不是瞬时曲线。'+curve_time),
      svg_chart('GC 暂停统计','ms / 样本周期',[('GC 累计耗时增量',tm(showj,'collection_time_ms'))],None,'JVM GC MXBean 的耗时增量，不能从此估计单次最大停顿。'+curve_time),
      svg_chart('线程数','条',[('进程线程',tm(showpr,'threads'))],None,curve_time),
      svg_chart('文件描述符与注册表','个',[('进程 FD',tm(showpr,'fd')),('在线注册',tm(showj,'sessions')),('点播对话',tm(showj,'dialogs'))],None,'FD 包含所有文件描述符，并非 TCP 连接数；注册表与 FD 独立采样。'+curve_time),
      svg_chart('点播信令 RT','ms',[('原生 INVITE→200',ps('invite_rt_ms')),('原生 BYE→200',ps('bye_rt_ms')),('INVITE→BYE 200',ps('dialog_rt_ms'))],1000,'原生 endpoint 发出至收到相关 200；完整对话含测试保持间隙。只覆盖信令，不代表拉流。'),
    ]
    gcs=[o.get('gc_count') for o in showj if 'gc_count' in o]
    chart_summary=[
      ('心跳全样本 P99',FMT(lat.get('p99'),3)+' ms' if lat.get('p99') is not None else ('超时' if lat else SK)),
      ('心跳成功／计划',f'{counts["good"]:,} / {sum(x["attempted"] for x in r):,}'),
      ('点播双事务完成／计划',f'{qok:,} / {len(q):,}' if q else SK),
      ('真实注销／注册表剩余',f'{FMT(ex.get("logout"),0)} / {FMT(native.get("sessions"),0)}' if final else '待清理终测'),
    ]
    def table(cols,data):
        return '<div class="overflow"><table><thead><tr>'+''.join(f'<th>{ESC(c)}</th>' for c in cols)+'</tr></thead><tbody>'+''.join('<tr>'+''.join(f'<td>{ESC(v)}</td>' for v in row)+'</tr>' for row in data)+'</tbody></table></div>'
    def exact_stats(v):
        return [FMT(v.get(k),3) if v.get(k) is not None else ('超时' if k in v else SK) for k in KEYS]
    ts=table(['采样口径','P50 ms','P95 ms','P99 ms','最大 ms'],[
      ['全部心跳 RT',*exact_stats(lat)],['发端调度迟到',*exact_stats(delays)],
      ['原生 INVITE→200',*exact_stats(ms_stats([p['invite_rt_ms'] for p in q]) if q else {})],
      ['原生 BYE→200',*exact_stats(ms_stats([p['bye_rt_ms'] for p in q]) if q else {})],
      ['对端发送 200→收到 ACK',*exact_stats(ms_stats([p['invite_ack_rt_ms'] for p in q]) if q else {})],
      ['完整点播会话',*exact_stats(ms_stats([p['dialog_rt_ms'] for p in q]) if q else {})],
      ['鉴权注册（两次请求）',*exact_stats(life_stats('register'))],
      ['鉴权续期（两次请求）',*exact_stats(life_stats('renew'))],
      ['鉴权注销（两次请求）',*exact_stats(life_stats('logout'))],
    ])
    def mins_last(seq,key,factor=1):
        a=[x[key]/factor for x in seq if isinstance(x.get(key),(int,float)) and x[key]>=0]
        return [FMT(v) for v in [a[0],max(a),a[-1]]] if a else [SK]*3
    def st(x):return SK if x is None else x
    rt=table(['资源','初值','峰值','末值'],[
        ['CPU 单核等价 %',*mins_last(showj,'cpu_cores_pct')],
        ['RSS MiB',*mins_last(showpr,'rss_kib',1024)],
        ['已用堆 MiB',*mins_last(showj,'heap_used',1048576)],
        ['最近 GC 后堆 MiB',*mins_last(showj,'heap_post_gc',1048576)],
        ['JVM GC 次数（累计）',*mins_last(showj,'gc_count')],
        ['JVM GC 耗时 ms（累计）',*mins_last(showj,'gc_ms')],
        ['线程',*mins_last(showpr,'threads')],['FD',*mins_last(showpr,'fd')],
        ['原生注册会话',*mins_last(showj,'sessions')],['原生点播对话',*mins_last(showj,'dialogs')],
    ])
    rt_rows=table(['检查','结果'],[
        ['本机独立连接登记',f'{st(registered)} / {st(n or None)}'],
        ['时间窗口',f'{len(r)} / {nround or 0} 轮，每轮 5 秒'+('；最终逐笔记录' if rfull else '；快照或未完成')],
        ['心跳缺失、超时／≥1 秒',f'{counts["miss"]:,} / {counts["slow"]:,}'],
        ['心跳实际发出／有效回执',f'{FMT(full_sends,0)} / {counts["good"]:,}'],
        ['心跳均值吞吐（发出／回执每秒）',f'{FMT(full_sends/(len(r)*5) if rfull and r and full_sends is not None else None)} / {FMT(counts["good"]/(len(r)*5) if rfull and r else None)}'],
        ['续期有效回执（所选轮）',f'{counts["renew"]:,}'],
        ['客户端记录错误',json.dumps((ex or (r[-1] if r else {})).get('errors',{}),ensure_ascii=False) if ex or r else '未出终态'],
        ['逐笔恢复／未发原因',json.dumps(rec_counts,ensure_ascii=False) if recover else SK],
        ['原生注销与点播清理',f'注册剩余 {native.get("sessions",SK)}；点播对话 {after_play[-1].get("dialogs",SK) if after_play else SK}' if final else '未出终态'],
    ])
    css="""html{color-scheme:light;background:#eef3f8}body{margin:0;color:#14263a;font:15px/1.55 system-ui,-apple-system,'PingFang SC',sans-serif}main{max-width:1230px;margin:auto;padding:32px 22px 72px}header{background:#11263b;color:#eef6ff;border-radius:18px;padding:25px 28px;margin-bottom:20px}.pill{display:inline-block;border:1px solid #8bbce8;border-radius:100px;padding:3px 11px;font-size:.83rem;letter-spacing:.06em}h1{font-size:clamp(1.65rem,4vw,2.55rem);line-height:1.18;margin:.55em 0 .22em}h2{font-size:1.12rem;margin:1.6em 0 .55em}h3{font-size:.99rem;margin:0 0 .35em}.note,small,.missing{color:#385572;font-size:.83rem}.grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:14px}.stats{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}.stats b{display:block;line-height:1.17;margin-top:7px;overflow-wrap:anywhere;font-size:1.16rem}.stats article,.grid article,.over,.overflow{background:#fff;border:1px solid #d4dfe9;border-radius:12px;padding:13px 15px}.legend{display:flex;gap:10px;flex-wrap:wrap;font-size:.82rem}.note{margin:.4rem 0 0}svg{display:block;width:100%;max-height:198px;overflow:visible;color:#43596e}svg text{font:10px system-ui;fill:currentColor}.overflow{overflow:auto}table{border-collapse:collapse;width:100%;font-variant-numeric:tabular-nums;white-space:normal}td,th{text-align:left;padding:.43em .52em;border-bottom:1px solid #e5ecf4}tbody tr:last-child td{border-bottom:0}th{color:#2f4e6c}a{color:#075a9f}nav a{display:inline-block;margin-right:.7rem}footer{margin-top:28px;color:#385572}@media(max-width:760px){.stats{grid-template-columns:repeat(2,minmax(0,1fr))}.grid{grid-template-columns:1fr}main{padding:16px 12px 40px}header{padding:19px}.overflow{padding:8px}table{font-size:.86rem}}"""
    stats_html=''.join(f'<article><small>{ESC(a)}</small><b>{ESC(b)}</b></article>' for a,b in chart_summary)
    outfile=opts.output
    outfile.mkdir(mode=0o700)
    writecsv(outfile/'heartbeat-rounds.csv',r)
    writecsv(outfile/'server-proc.csv',showpr)
    writecsv(outfile/'server-jvm.csv',showj)
    writecsv(outfile/'native-registry.csv',sdk)
    writecsv(outfile/'pointplay.csv',q)
    writecsv(outfile/'authenticated-lifecycle.csv',life)
    writecsv(outfile/'client-recovery.csv',recover)
    text=f"""<!DOCTYPE html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Sip-Proxy · GB28181 信令验收</title><style>{css}</style><main><header><span class="pill">{ESC(status)}</span><h1>Sip-Proxy · GB28181 信令验收</h1><p>{ESC(opts.label)}。端到端只计实际发送到同事务有效回执；漏回执计超时。{ESC(curve_time)}</p></header><section class="stats">{stats_html}</section><h2>门槛与完整性</h2>{rt_rows}<h2>全样本 RT 分位数</h2>{ts}<h2>服务端资源</h2>{rt}<h2>时间序列</h2><section class="grid">{''.join(cards)}</section><footer>点播只验 INVITE → 200 → ACK → BYE → 200 和对话清除，不涉及 RTP、视频解码或媒体质量。<nav><a href="heartbeat-rounds.csv">心跳 CSV</a><a href="server-proc.csv">进程 CSV</a><a href="server-jvm.csv">JVM CSV</a><a href="native-registry.csv">原生注册表 CSV</a><a href="pointplay.csv">点播 CSV</a><a href="authenticated-lifecycle.csv">鉴权生命周期 CSV</a><a href="client-recovery.csv">客户端恢复事件 CSV</a></nav></footer></main></html>"""
    (outfile/'index.html').write_text(text,encoding='utf-8')
    obj=dict(status=status,registered=registered,rounds=len(r),complete_per_request=rfull,**counts,
             exact_window=exact_window,sends=full_sends,life_verified=life_verified,recovery=rec_counts,lat=lat,delay=delays,pointplay_total=len(q),pointplay_verified=qok,
             rt_ok=rt_ok,drain_ok=drain_ok,target_pointplay_ok=target_pp,native_counters_ok=counts_ok)
    (outfile/'summary.json').write_text(json.dumps(obj,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    print(json.dumps(obj,ensure_ascii=False))
if __name__=='__main__':main()
