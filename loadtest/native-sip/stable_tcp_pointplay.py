"""Normal GB28181 SIP lifecycle on fixed private loopback; bounded profile only."""
import array, asyncio as A, collections, json, math, os, re, socket, sys, time
from pathlib import Path
from digest_wire import HOST,PLATFORM,digest,parse
N,ROUNDS,PORT=(1,3,25112) if sys.argv[1:]==["single"] else (2,3,25112) if sys.argv[1:]==["pair"] else (128,3,25112) if sys.argv[1:]==['smoke'] else (10000,120,25060) if sys.argv[1:]==['acceptance'] else (0,0,0)
assert N and HOST=='127.0.0.1' and PORT in (25112,25060)
PLAYERS=min(N,2) if N<=128 else 10
play_fd=None
play_out=None
lifecycle_out=None
KEY=None
PERIOD=5.0
MAX_SCHEDULE_LATE=1.0
RESPONSE_TIMEOUT=2.8
LATE_HISTORY=16
TO=0xffffffff
def u32():return array.array('I',[TO])*N
times=[u32() for _ in range(ROUNDS)]
lags=[u32() for _ in range(ROUNDS)]
fail={}
def emit(**data):print(json.dumps(data,separators=(',',':')),flush=True)
def bump(k):fail[k]=fail.get(k,0)+1

class Conn:
    def __init__(self,j,r,w):
        self.j,self.r,self.w=j,r,w
        self.source=w.get_extra_info('sockname')[1]
        self.fp=f"sip:3402000000132{j+1:07d}@127.0.0.1:{self.source};transport=tcp"
        self.id=f"3402000000132{j+1:07d}"
        self.server=f"sip:{PLATFORM}@127.0.0.1:{PORT}"
        self.call=f"stable-reg-{self.source}-{j}@loopback.invalid"
        self.seq=0
        self.expired=collections.OrderedDict()
        self.frame_prefix=None
    async def frame(self):
        # Keep an already consumed header if cancellation occurs while reading its body.
        # StreamReader readuntil/readexactly buffer any unconsumed bytes through cancellation.
        if self.frame_prefix is None:
            rawh=await self.r.readuntil(b'\r\n\r\n')
            start,h,_=parse(rawh)
            size=int(h['content-length'])
            if not 0<=size<32768:raise ValueError('invalid content length')
            self.frame_prefix=(start,h,size)
        start,h,size=self.frame_prefix
        body=await self.r.readexactly(size) if size else b''
        self.frame_prefix=None
        return start,h,body,time.monotonic_ns()
    async def tx(self, method, call, to, body=b'', extra=(), sent=None):
        self.seq+=1
        seq=f'{self.seq} {method}'
        branch=f'z9hG4bK-stable-{self.source}-{self.j}-{self.seq}'
        hdr=[f'{method} {self.server} SIP/2.0',
             f'Via: SIP/2.0/TCP 127.0.0.1:{self.source};rport;branch={branch}',
             'Max-Forwards: 70',f'From: <{self.fp}>;tag=stable-{self.j}',
             f'To: <{to}>',f'Call-ID: {call}',f'CSeq: {seq}',f'Contact: <{self.fp}>',
             *extra, f'Content-Length: {len(body)}']
        raw=('\r\n'.join(hdr)+'\r\n\r\n').encode()+body
        at=time.monotonic_ns()
        recent=(call,seq,branch)
        self.w.write(raw)
        if sent is not None:sent(at)
        try:
            async with A.timeout(RESPONSE_TIMEOUT):
                await self.w.drain()
                while True:
                    status,h,_,ended=await self.frame()
                    parts=status.split()
                    if len(parts)<2 or parts[0]!='SIP/2.0' or not parts[1].isdigit():
                        raise ValueError('bad SIP response status')
                    via=h['via']
                    m=re.search(r';branch=([^; ,]+)',via)
                    if not via.startswith('SIP/2.0/TCP ') or not m:
                        raise ValueError('bad SIP response transport/branch')
                    seen=(h['call-id'],h['cseq'],m[1])
                    if seen in self.expired:
                        bump('late:discarded_final' if int(parts[1])>=200 else 'late:discarded_provisional')
                        continue
                    if seen!=recent:raise ValueError('wrong transaction')
                    if int(parts[1])<200:continue
                    return int(parts[1]),h,at,ended
        except TimeoutError:
            self.expired[recent]=True
            if len(self.expired)>LATE_HISTORY:self.expired.popitem(last=False)
            raise
    async def read_request(self, method):
        async with A.timeout(1.8):
            while True:
                first,h,body,at=await self.frame()
                if first.startswith('SIP/2.0 '):
                    via=h.get('via','')
                    m=re.search(r';branch=([^; ,]+)',via)
                    if (via.startswith('SIP/2.0/TCP ') and m
                        and (h['call-id'],h['cseq'],m[1]) in self.expired):
                        bump('late:discarded_during_pointplay')
                        continue
                    raise ValueError('unmatched response during pointplay')
                assert first.startswith(method+' sip:') and first.endswith(' SIP/2.0')
                assert h['via'].startswith('SIP/2.0/TCP ')
                return first,h,body.decode(),at
    async def send_pointplay_ok(self,h,sdp='',tag=''):
        to=h['to']
        if tag:
            assert ';tag=' not in to
            to+=f';tag={tag}'
        fields=['SIP/2.0 200 OK',f"Via: {h['via']}",f"From: {h['from']}",f"To: {to}",
            f"Call-ID: {h['call-id']}",f"CSeq: {h['cseq']}",f'Contact: <{self.fp}>']
        raw=sdp.encode()
        if raw:fields.append('Content-Type: application/sdp')
        fields.append(f'Content-Length: {len(raw)}')
        at=time.monotonic_ns()
        self.w.write(('\r\n'.join(fields)+'\r\n\r\n').encode()+raw)
        async with A.timeout(.5):
            await self.w.drain()
        return at
    async def play(self,k):
        def cmd(kind,value):
            t=time.monotonic_ns()
            b=f'{kind} {value}\n'.encode()
            assert len(b)<4096 and os.write(play_fd,b)==len(b)
            return t
        row=dict(round=k+1,device=self.j+1,pointplay_attempted=True,invite_ack_wire_ok=False,bye_ok_wire_sent=False)
        try:
            row['invite_submit_ns']=cmd('invite',self.id)
            first,h,sdp,inv=await self.read_request('INVITE')
            assert first.startswith(f'INVITE sip:{self.id}@127.0.0.1:') and 's=Play' in sdp
            call=h['call-id']; num,method=h['cseq'].split()
            assert method=='INVITE'
            row.update(call_id=call,cseq_invite=int(num),invite_wire_rx_ns=inv)
            port,ssrc=re.search(r'm=video (\d+) ',sdp)[1],re.search(r'(?m)^y=(\d+)',sdp)[1]
            tag=f'play-{self.j}-{k}'
            ans='\r\n'.join(['v=0',f'o={self.id} 0 0 IN IP4 127.0.0.1','s=Play','c=IN IP4 127.0.0.1','t=0 0',f'm=video {port} RTP/AVP 96','a=sendonly','a=rtpmap:96 PS/90000',f'y={ssrc}',''])
            row['invite_200_wire_send_ns']=await self.send_pointplay_ok(h,ans,tag)
            _,a,_,ack=await self.read_request('ACK')
            assert a['call-id']==call and a['cseq']==f'{num} ACK' and a['to'].endswith(f';tag={tag}')
            row['invite_ack_wire_ok']=True
            row['invite_ack_wire_rx_ns']=ack
            row['bye_submit_ns']=cmd('bye',call)
            _,b,_,bye=await self.read_request('BYE')
            assert b['call-id']==call and b['cseq']==f'{int(num)+1} BYE' and b['to'].endswith(f';tag={tag}')
            row.update(cseq_bye=int(num)+1,bye_wire_rx_ns=bye)
            row['bye_200_wire_send_ns']=await self.send_pointplay_ok(b)
            row['bye_ok_wire_sent']=True
            return True
        except Exception as e:
            row['error']=type(e).__name__
            return False
        finally:
            print(json.dumps(row,separators=(',',':')),file=play_out,flush=True)
    async def register(self, expiry, phase):
        started=time.monotonic_ns()
        first=second=None
        ok=False
        try:
            first,second=await self.register_wire(expiry)
            ok=True
        finally:
            end=time.monotonic_ns()
            row=dict(phase=phase,device=self.j+1,ok=ok,start_ns=started,end_ns=end,challenge_us=first,auth_us=second)
            print(json.dumps(row,separators=(',',':')),file=lifecycle_out)
    async def register_wire(self, expiry):
        e=(f'Expires: {expiry}',)
        s,h,t1,t2=await self.tx('REGISTER',self.call,self.fp,extra=e)
        if s!=401:raise ValueError('missing authentication challenge')
        auth=digest(h['www-authenticate'],self.id,KEY,self.server)
        s,h,t3,t4=await self.tx('REGISTER',self.call,self.fp,extra=e+('Authorization: '+auth,))
        if s!=200 or h.get('expires')!=str(expiry):raise ValueError('invalid registration response')
        return (t2-t1)//1000,(t4-t3)//1000
    async def heartbeat(self,k,sent=None):
        body=(f'<?xml version="1.0" encoding="UTF-8"?>\r\n<Notify><CmdType>Keepalive</CmdType><SN>{k+1}</SN><DeviceID>{self.id}</DeviceID><Status>OK</Status></Notify>\r\n').encode()
        s,h,at,ended=await self.tx('MESSAGE',f'stable-hb-{self.source}-{self.j}-{k}@loopback.invalid',self.server,body,('Content-Type: Application/MANSCDP+xml',),sent=sent)
        if s!=200:raise ValueError('invalid heartbeat response')
        return at,ended

async def main():
    global play_fd,play_out,lifecycle_out,KEY
    if os.environ.get('SIP_CONSOLE_PASSWORD_STDIN') == '1':
        KEY=sys.stdin.readline(130).rstrip('\n')
        if not re.fullmatch(r'[A-Za-z0-9!@#%^*._+=-]{12,128}',KEY):raise ValueError('invalid console credential')
    else:
        KEY=Path(os.environ['SIP_FIXTURE_PASSWORD_FILE']).read_text().strip()
    if len(KEY)<12:raise ValueError('private fixture password must be 12+ characters')
    play_fd=os.open('control.fifo',os.O_WRONLY|os.O_NONBLOCK)
    play_out=open('pointplay.jsonl','w',buffering=1)
    lifecycle_out=open('lifecycle.jsonl','w',buffering=131072)
    recovery_out=open('recovery.jsonl','w',buffering=131072)
    def recovery(phase,c,k,e=None):
        if e is not None:bump(phase+':'+type(e).__name__)
        row=dict(phase=phase,round=k+1,device=c.j+1,type=type(e).__name__ if e else None,nano=time.monotonic_ns())
        print(json.dumps(row,separators=(',',':')),file=recovery_out)
    stop_path=os.environ.get("SIP_CONSOLE_STOP_FILE")
    def stopping():return stop_path is not None and Path(stop_path).is_file()
    slots=A.Semaphore(64)
    async def connect(j):
        async with slots:
            w=None
            try:
                async with A.timeout(4):r,w=await A.open_connection(HOST,PORT,limit=16384)
                if w.get_extra_info('sockname')[0]!=HOST:raise ValueError('nonfixture socket')
                c=Conn(j,r,w)
                await c.register(300,'register')
                return c
            except Exception as e:
                bump('initial:'+type(e).__name__)
                if w:w.close()
                return None
    startreg=time.monotonic()
    allc=[]
    # Wave admission preserves the single local listener and does not burst connect at once.
    for off in range(0,N,128):
        if stopping():break
        allc+=await A.gather(*(connect(j) for j in range(off,min(N,off+128))))
        if off%1024==0:await A.sleep(.02)
    cs=[c for c in allc if c is not None]
    assert len({c.source for c in cs})==len(cs)
    emit(phase='registered',expected=N,actual=len(cs),seconds=round(time.monotonic()-startreg,3),errors=fail.copy())
    renew=[0]*ROUNDS
    anchor=time.monotonic()+2.0
    emit(phase='schedule',anchor_ns=int(anchor*1e9),end_ns=int((anchor+ROUNDS*PERIOD)*1e9),period_sec=PERIOD,rounds=ROUNDS,subset_pointplay=PLAYERS)
    async def steady(c):
        offset=PERIOD*c.j/N
        for k in range(ROUNDS):
            due=anchor+offset+PERIOD*k
            await A.sleep(max(0,due-time.monotonic()))
            if stopping():return
            if time.monotonic()>due+MAX_SCHEDULE_LATE:
                bump('schedule:slot_expired_unsent')
                recovery('schedule_expired_unsent',c,k)
                continue
            heartbeat_ok=False
            try:
                def mark(at):lags[k][c.j]=max(0,(at-int(due*1e9))//1000)
                at,end=await c.heartbeat(k,mark)
                times[k][c.j]=(end-at)//1000
                heartbeat_ok=True
            except TimeoutError as e:
                recovery('heartbeat_timeout',c,k,e)
            except (OSError,A.IncompleteReadError) as e:
                recovery('heartbeat_terminal_transport',c,k,e)
                return
            except Exception as e:
                recovery('heartbeat_terminal_protocol',c,k,e)
                return
            if k%30==c.j%30 and time.monotonic()<=due+MAX_SCHEDULE_LATE:
                try:await c.register(300,'renew');renew[k]+=1
                except TimeoutError as e:recovery('renew_timeout',c,k,e)
                except Exception as e:recovery('renew_terminal',c,k,e);return
            if not stopping() and heartbeat_ok and c.j%(N//PLAYERS)==0 and not await c.play(k):
                recovery('pointplay_terminal',c,k)
                bump('pointplay:wire_failure')
                # A failed play can leave an in-progress dialog; never misattribute such a frame.
                return
    async def report():
        for k in range(ROUNDS):
            await A.sleep(max(0,anchor+(k+1)*PERIOD+3.0-time.monotonic()))
            if stopping() or k==ROUNDS-1:return
            if stop_path is not None or (k+1)%12==0:
                publish(k)
    def metrics(k):
        lat=sorted(times[k]); i=math.ceil(N*.99)-1
        slot_lag=sorted(lags[k])[i]
        return dict(round=k+1, attempted=N, actual_sends=sum(v!=TO for v in lags[k]), acks=sum(v!=TO for v in lat), misses=lat.count(TO),
            ge_1s=sum(v>=1_000_000 for v in lat),p99_ms=None if lat[i]==TO else lat[i]/1000,
            schedule_p99_ms=None if slot_lag==TO else slot_lag/1000,renew=renew[k])
    def publish(k):emit(phase='progress',**metrics(k),errors=fail.copy())
    completed=False
    try:
        if len(cs)==N and not stopping():
            await A.gather(*(steady(c) for c in cs),report())
            completed=True
    finally:
        emit(phase='draining',registered=len(cs))
        async def close(c):
            async with slots:
                try:await c.register(0,'logout');return 1
                except Exception as e:bump('logout:'+type(e).__name__);return 0
                finally:c.w.close()
        down=sum(await A.gather(*(close(c) for c in cs)))
    rows=[metrics(k) for k in range(ROUNDS)]
    for o in rows:emit(phase='round',**o)
    with open('raw-microseconds.bin','wb') as f:
        for a in times+lags:a.tofile(f)
    lifecycle_out.flush()
    recovery_out.flush()
    elapsed=round(time.monotonic()-anchor,3)
    cancelled=stopping()
    passed=not cancelled and completed and all((x['p99_ms'] is not None and x['p99_ms']<1000) for x in rows) and down==N
    emit(phase='summary',expected=N,rounds=ROUNDS,registered=len(cs),cancelled=cancelled,acks=sum(x['acks'] for x in rows),misses=sum(x['misses'] for x in rows),
         sent_without_ack=sum(x['actual_sends']-x['acks'] for x in rows),logout=down,errors=fail,elapsed_including_logout_sec=elapsed,passed_latency=passed,worst_valid_p99_ms=max((x['p99_ms'] or 0) for x in rows))
    return 0 if passed else 10 if cancelled else 1
if __name__=='__main__':raise SystemExit(A.run(main()))
