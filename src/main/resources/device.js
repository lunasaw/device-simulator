'use strict'
const by = id => document.getElementById(id)
const write = (id, value) => { by(id).textContent = value }
const dump = (id, value) => write(id, JSON.stringify(value, null, 2))
const blank = value => value == null ? '未观测' : value
const historyRows = []
const form = by('device')
const headers = {'X-DS-Token': document.querySelector('meta[name=instance]').content}
let latest, selected, waiting = false, polling = false, ended = false, editing, frameUrl
const current = () => latest?.devices.find(d => d.deviceId === selected)
const channel = () => ({deviceId:selected,channelId:by('channel').value})
function choices(select, values, empty = false) {
  const before = select.value
  const entries = empty ? [''].concat(values) : values
  if (JSON.stringify([...select.options].map(o=>o.value)) === JSON.stringify(entries)) return
  select.replaceChildren(...entries.map(v=>new Option(v || '不启用',v)))
  if(entries.includes(before)) select.value=before
}
function notice(msg, error=false) {
  const box=document.querySelector('dialog[open] [role=alert]') || by('feedback')
  box.textContent=msg
  box.classList.toggle('error',error)
  if(error) { box.tabIndex=-1; box.focus() }
}
function tiles(id, pairs) {
  const target=by(id)
  target.replaceChildren()
  for (const [label,value] of pairs) {
    const tile=document.createElement('div')
    for (const [tag,text] of [['dt',label],['dd',blank(value)]]) {
      const el=document.createElement(tag)
      el.textContent=text
      tile.append(el)
    }
    target.append(tile)
  }
}
function plot(name) {
  const ctx=by(name).getContext('2d')
  const max=Math.max(1,...historyRows.map(r=>r[name]||0))
  ctx.clearRect(0,0,480,70)
  ctx.lineWidth=2.5
  ctx.strokeStyle='#08766f'
  ctx.beginPath()
  historyRows.forEach((sample,i)=>{
    if (sample[name]==null) return
    const x=476-(historyRows.length-i-1)*8, y=66-60*sample[name]/max
    if (!i || sample.t-historyRows[i-1].t>5000 || historyRows[i-1][name]==null) ctx.moveTo(x,y)
    else ctx.lineTo(x,y)
    ctx.fillStyle='#08766f'
    ctx.fillRect(x-1.5,y-1.5,3,3)
  })
  ctx.stroke()
}
const labels={stopped:'已停止',running:'运行中',starting:'启动中',stopping:'回收中'}
function drawList() {
  if(!latest) return
  const mode=by('filter').value, query=by('search').value.trim().toLowerCase()
  const filtered=latest.devices.filter(d=>(!mode || mode===d.state || (mode==='anomaly' && d.anomaly)) &&
    [d.deviceId,d.name,d.gbId,d.serial].some(value=>value?.toLowerCase().includes(query)))
  filtered.sort((a,b)=>Number(b.anomaly)-Number(a.anomaly))
  const list=by('list')
  const buttons=new Map([...list.querySelectorAll('button')].map(b=>[b.dataset.key,b]))
  if(!filtered.length) { list.textContent=latest.devices.length?'没有匹配的设备':'新建设备，或从部署文件导入。'; return }
  if(!buttons.size) list.textContent=''
  for(const [index,d] of filtered.entries()) {
    const b=buttons.get(d.deviceId)||document.createElement('button')
    b.dataset.key=d.deviceId
    b.setAttribute('aria-pressed',String(d.deviceId===selected))
    b.textContent=(d.anomaly?'异常 · ':'')+d.name
    const sub=document.createElement('small')
    sub.textContent=d.deviceId+' · '+d.kind+' · '+d.channels.length+' 通道 · '+labels[d.state]
    b.append(sub)
    b.onclick=()=>{selected=d.deviceId; resetPreview(); drawList(); drawDevice()}
    if(list.children[index]!==b) list.insertBefore(b,list.children[index]||null)
    buttons.delete(d.deviceId)
  }
  buttons.forEach(b=>b.remove())
}
function resetPreview() {
  if(frameUrl) URL.revokeObjectURL(frameUrl)
  by('frame').hidden=true
  write('clips','')
}
function drawDevice() {
  const d=current()
  by('detail').hidden=!d
  write('title',d?.name||'选择设备')
  write('state',d?labels[d.state]:'未选择')
  if(!d) return
  by('state').dataset.tone=d.anomaly?'fail':d.state==='running'?'pass':'pending'
  write('targets',[d.deviceId,'第 '+d.epoch+' 代','国标 '+(d.gbTarget||'未启用'),'ONVIF '+(d.onvifTarget||'未启用')].join('　'))
  const gb=d.gb, on=d.onvif
  tiles('specific',[['国标状态',gb?.state],['注册在线时长 / 秒',gb? Math.floor(gb.onlineMs/1000):null],
    ['心跳 RTT / ms',gb?.heartbeatRttMs],['服务就绪',on?(on.ready?'是':'否'):null],['活动会话',d.media?.activeSessions],
    ['首包耗时 / ms',d.media?.sessions?.filter(s=>s.active).map(s=>blank(s.firstPacketMs)).join(' / ')||null]])
  write('endpoint',on?.ready?'XAddr　'+on.soap:'')
  write('issue',[d.error,...d.faults].filter(Boolean).join(' · '))
  choices(by('channel'),d.channels.map(c=>c.channelId))
  const c=d.channels.find(row=>row.channelId===by('channel').value)
  write('chInfo',c?[c.name,c.online?'在线':'离线','主源 '+c.main,'辅源 '+c.sub,c.armed?'已布防':'已撤防'].join(' · '):'空目录')
  dump('media',d.media||'未观测')
  dump('signals',{gb,onvif:on})
  dump('physical',{position:d.position,channel:c})
}
function draw(data) {
  if(latest && latest.runId!==data.runId) { ended=true;notice('实例已更换，请刷新页面重新连接。',true);return }
  if(latest && data.sample<=latest.sample) return
  latest=data
  by('cancelBatch').hidden=!data.batch
  by('cancelBatch').disabled=!data.batch || data.batch.cancelled
  if(!current()) { selected=data.devices[0]?.deviceId; resetPreview() }
  const m=data.metrics
  const t=Date.parse(data.at)
  historyRows.push({...m,t})
  if(historyRows.length>60) historyRows.shift()
  for(const name of ['registered','activeLive','kbps']) plot(name)
  write('instance','实例 '+data.runId.slice(0,8)+' · '+(data.batch?'批量 '+data.batch.completed+' / '+data.batch.target:'本机回环'))
  write('fresh','采样 '+new Date(t).toLocaleTimeString()+' · #'+data.sample)
  by('fresh').dataset.tone='pass'
  tiles('overview',[['运行 / 初始化 / 目标',[m.started,m.initialized,m.target].join(' / ')],['有效注册',m.registered],['心跳新鲜',m.heartbeatFresh],
    ['ONVIF 就绪',m.onvifReady],['异常设备',m.anomalous],['直播',m.activeLive],['回放',m.activePlayback],['下载',m.activeDownload],['发送 kbps',m.kbps]])
  tiles('more',[['注册失败',m.registrationFailures],['重连',m.reconnects],['信令请求',m.requests],['成功',m.successes],['失败',m.failures],['超时',m.timeouts],
    ['累计字节',m.bytesSent],['RTP 包',m.packets],['活动订阅',m.subscriptions],['活动告警',m.activeAlarms],['本地录制',m.recording],['语音',m.activeTalk],
    ['在途',m.inFlight],['未释放',m.unreleased],['远端未确认',m.remoteUnconfirmed],['平台展示',m.platformDisplayed]])
  choices(by('source').elements.ref,data.options.source)
  choices(by('route').elements.ref,data.options.route)
  drawList()
  drawDevice()
}
async function refresh() {
  if(polling||ended) return
  polling=true
  try {
    const r=await fetch('/sim/v1/status',{headers,signal:AbortSignal.timeout(5000)})
    if(!r.ok) throw Error()
    draw(await r.json())
  } catch { write('fresh','采样已过期'); by('fresh').dataset.tone='fail' }
  finally { polling=false }
}
async function run(path,data,after) {
  if(waiting||ended||!latest) return
  waiting=true
  document.querySelectorAll('button').forEach(b=>b.disabled=true)
  notice('正在执行…')
  try {
    const snap=path==='snapshot'
    const r=await fetch('/sim/v1/'+path+(snap?'?'+new URLSearchParams(data):''),snap?{headers}:
      {method:'POST',headers:{...headers,'Content-Type':'application/json'},body:JSON.stringify(data)})
    if(snap && r.ok) {
      resetPreview()
      frameUrl=URL.createObjectURL(await r.blob())
      by('frame').src=frameUrl
      by('frame').hidden=false
    } else {
      const result=await r.json()
      if(path==='batch') dump('batchResult',result.results||[])
      if(!r.ok || !result.ok) throw Error(result.reason||'运行失败')
      after?.(result)
    }
    notice(ended?'实例已关闭':'操作已完成，请以设备实测状态为准。')
  } catch(e) { notice(e.message,true) }
  finally {
    waiting=false
    document.querySelectorAll('button').forEach(b=>b.disabled=ended)
    await refresh()
  }
}
function aliases(f) {
  for(const key of ['gb','onvif']) choices(f.elements[key+'Target'],latest.options[key],true)
}
function policy() {
  const d=Object.fromEntries(new FormData(form))
  dump('policy',[d.gbTarget && latest.options.targets.gb[d.gbTarget],d.onvifTarget && latest.options.targets.onvif[d.onvifTarget]].filter(Boolean))
}
function editor(d) {
  if(!latest) return
  form.reset()
  aliases(form)
  editing=d?.deviceId
  for(const el of form.elements) if(el.name && el.name!=='channels') el.value=d?.[el.name]??(el.name==='kind'?'IPC':'')
  form.elements.deviceId.readOnly=!!editing
  form.elements.channels.value=d?d.channels.map(c=>[c.channelId,c.gbId,c.name,c.main,c.sub].join(',')).join('\n'):'C1'
  by('editor').showModal()
  policy()
  notice('')
}
form.onchange=policy
form.onsubmit=e=>{
  e.preventDefault()
  const data=Object.fromEntries([...new FormData(form)].filter(([,v])=>v.trim()))
  data.channels=(data.channels||'').split('\n').filter(line=>line.trim()).map(line=>{
    const values=line.split(',').map(s=>s.trim())
    return Object.fromEntries(['channelId','gbId','name','main','sub'].map((k,i)=>[k,values[i]]).filter(([,v])=>v))
  })
  if(editing) {
    const d=latest.devices.find(d=>d.deviceId===editing)
    if(!d) return notice('设备已删除。',true)
    if(d.state==='running') {
      for(const key of ['gbTarget','onvifTarget','serial','kind','model','gbId']) {
        if(data[key]!==d[key]) return notice('更换身份或目标前请停止设备。',true)
        delete data[key]
      }
      if(d.kind==='IPC') delete data.channels
    } else {
      if(!data.gbTarget) data.disableGb=true
      if(!data.onvifTarget) data.disableOnvif=true
    }
  }
  run(editing?'configure':'devices',data,()=>{ selected=data.deviceId;by('editor').close() })
}
by('new').onclick=()=>editor(null)
by('edit').onclick=()=>editor(current())
by('openBulk').onclick=()=>{
  if(!latest) return
  aliases(by('many'))
  by('bulk').showModal()
  notice('')
}
by('many').onsubmit=e=>{
  e.preventDefault()
  const f=Object.fromEntries(new FormData(e.target)), {action}=f
  const payload={action}
  if(action==='create') {
    Object.assign(payload,{prefix:f.prefix,count:+f.count,gbCount:+f.gbCount,onvifCount:+f.onvifCount})
    for(const k of ['gbTarget','onvifTarget','gbStart','channelStart']) if(f[k]) payload[k]=f[k]
  } else Object.assign(payload,{deviceIds:f.deviceIds.split(',').map(s=>s.trim()),rate:+f.rate,concurrency:+f.concurrency})
  if(confirm('对 '+(payload.count||payload.deviceIds?.length||0)+' 台设备执行 '+action+'？')) run('batch',payload)
}
for(const dialog of document.querySelectorAll('dialog')) {
  dialog.querySelector('[data-close]').onclick=()=>dialog.close()
  dialog.oncancel=e=>{ if(waiting) e.preventDefault() }
  dialog.onclick=e=>{if(!waiting && e.target===dialog && e.clientX<dialog.getBoundingClientRect().left) dialog.close()}
}
for(const b of document.querySelectorAll('[data-action]')) b.onclick=()=>run('lifecycle',{deviceId:selected,action:b.dataset.action})
by('remove').onclick=()=>confirm('删除已停止设备 '+selected+' 的配置？封存录像保留。')&&run('delete',{deviceId:selected})
by('exit').onclick=()=>confirm('停止并关闭本实例的所有设备？')&&run('shutdown',{runId:latest.runId},()=>{ended=true})
for(const state of ['on','off']) by(state).onclick=()=>run('channels',{...channel(),state})
by('snap').onclick=()=>run('snapshot',{...channel(),role:by('role').value})
by('channel').onchange=()=>{resetPreview();drawDevice()}
by('role').onchange=resetPreview
for(const f of by('inspector').querySelectorAll('form')) f.onsubmit=e=>{
  e.preventDefault()
  const data=Object.fromEntries(new FormData(f)), id={deviceId:selected}
  switch(f.id) {
    case 'source': return run('sources',{...channel(),role:by('role').value,ref:data.ref})
    case 'alarm': return run('alarms',{...channel(),type:data.type,state:e.submitter.value})
    case 'position': return run('position',{...id,latitude:+data.latitude,longitude:+data.longitude})
    case 'route': return run('position',{...id,ref:data.ref})
    case 'recordings': return run('recordings',{...channel(),startMs:Date.parse(data.start),endMs:Date.parse(data.end)},v=>dump('clips',v.recordings))
    case 'fault': return run('faults',{...id,type:data.type,...data.type==='stream-loss'?{sessionId:data.sessionId}:{},...e.submitter.value?{clear:true}:{durationMs:1000*data.duration}})
  }
}
by('cancelBatch').onclick=async()=>{
  if(!latest.batch) return
  by('cancelBatch').disabled=true
  try {
    const response=await fetch('/sim/v1/batch',{method:'POST',headers:{...headers,'Content-Type':'application/json'},
      body:JSON.stringify({action:'cancel',batchId:latest.batch.batchId})})
    const out=await response.json()
    notice(out.ok?'已取消未执行项，请等待在途操作完成':out.reason,!out.ok)
  } catch { notice('无法确认取消结果，请查看设备状态。',true) }
}
by('search').oninput=drawList
by('filter').onchange=drawList
by('reload').onclick=refresh
refresh()
setInterval(refresh,2000)
