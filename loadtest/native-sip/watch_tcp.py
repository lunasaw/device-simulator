import pathlib,os,sys,time,json
p=pathlib.Path('/proc')/sys.argv[1]
while p.exists():
 try:
  s=dict(line.split(':',1) for line in (p/'status').read_text().splitlines())
  print(json.dumps(dict(at_ns=time.monotonic_ns(),threads=int(s['Threads']),rss_kib=int(s['VmRSS'].split()[0]),fd=len(os.listdir(p/'fd')))),flush=True)
 except (OSError,KeyError):break
 time.sleep(.1)
