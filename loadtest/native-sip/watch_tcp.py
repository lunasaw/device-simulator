import pathlib,os,sys,time,json,subprocess
pid=sys.argv[1]
p=pathlib.Path('/proc')/pid
if p.exists():
 # Linux: measured source of record.
 while p.exists():
  try:
   s=dict(line.split(':',1) for line in (p/'status').read_text().splitlines())
   print(json.dumps(dict(at_ns=time.monotonic_ns(),threads=int(s['Threads']),rss_kib=int(s['VmRSS'].split()[0]),fd=len(os.listdir(p/'fd')))),flush=True)
  except (OSError,KeyError):break
  time.sleep(.1)
 sys.exit(0)
# Non-Linux local debugging (macOS): sample via ps/lsof at 1 s; values are indicative only, not comparable with /proc runs.
def sample():
 rss=subprocess.run(['ps','-o','rss=','-p',pid],capture_output=True,text=True)
 if rss.returncode!=0 or not rss.stdout.strip():return None
 thr=subprocess.run(['ps','-M','-p',pid],capture_output=True,text=True)
 fds=subprocess.run(['lsof','-n','-P','-p',pid],capture_output=True,text=True)
 return dict(at_ns=time.monotonic_ns(),threads=max(0,len(thr.stdout.splitlines())-1),
             rss_kib=int(rss.stdout.split()[0]),fd=max(0,len(fds.stdout.splitlines())-1),source='ps-lsof')
while True:
 try:
  row=sample()
 except (OSError,ValueError):break
 if row is None:break
 print(json.dumps(row),flush=True)
 time.sleep(1)
