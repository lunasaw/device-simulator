#!/usr/bin/env node
// Isolated UI fixture only: no SIP process or external network access.
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import { join } from 'node:path';
const { chromium } = await import(process.env.NATIVE_PLAYWRIGHT_MODULE
  ? pathToFileURL(process.env.NATIVE_PLAYWRIGHT_MODULE).href : 'playwright');
const distRoot = new URL('../web/dist/', import.meta.url);
const html = (await readFile(new URL('index.html', distRoot), 'utf-8'))
  .replace('PAGE_ACCESS', '')
  .replace('ENTRY_MODE', 'console');
const log=[];
const reportDir=process.env.NATIVE_UI_VERIFIED_REPORT;
const reportFixtures={
  'heartbeat-rounds.csv':'round,lat_p99\n1,125\n2,24.53\n4,19\n',
  'pointplay.csv':'ok,dialog_rt_ms\nTrue,136.01\n',
  'server-proc.csv':'elapsed_s,rss_kib\n0,512000\n5,533504\n10,1000000\n',
  'server-jvm.csv':'elapsed_s,heap_post_gc\n0,40000000\n5,500000000\n10,390000000\n',
  'native-registry.csv':'sessions\n0\n10000\n0\n',
};
const proofPassword='fixtureOnly123!';
const upstream={host:'127.0.0.1',port:25060,platformId:'34020000002000000001',transport:'TCP'};
const expectedStart={profile:'tcp-10k',upstream};
let failStatus=false, failConfig=false, rejectPasswordRequest=false;
const config={configured:true,allowCredentialOverride:true,upstream:{host:'127.0.0.1',platformId:'34020000002000000001',
  username:null,usernameMode:'per-device-id',passwordConfigured:true,transport:'TCP'},
  rules:{deviceIdTemplate:'34020000001320000001…',heartbeatSeconds:5,renewalSeconds:150,registrationExpirySeconds:300},
  profiles:[{id:'tcp-smoke',port:25112,totalRounds:3},{id:'tcp-10k',port:25060,totalRounds:120}]};
const initial={configured:true,active:false,state:'IDLE',profile:null,phase:'',runId:null,
  progress:{},verdicts:{signal:'UNVERIFIED',pointplay:'UNVERIFIED',cleanup:'UNVERIFIED',memory:'UNVERIFIED',udpCold:'UNVERIFIED'},reportReady:false,message:''};
let status={...initial,configured:false};
const js=(res,n,data)=>{res.writeHead(n,{'Content-Type':'application/json','Cache-Control':'no-store'});res.end(JSON.stringify(data));};
const server=createServer(async(req,res)=>{
  const u=new URL(req.url,'http://127.0.0.1');
  const path=u.pathname;
  if(req.method==='GET'&&path.startsWith('/assets/')){
    const file = await readFile(new URL(path.slice(1), distRoot));
    const ct = path.endsWith('.css') ? 'text/css; charset=utf-8' : 'text/javascript; charset=utf-8';
    res.writeHead(200,{'Content-Type':ct});res.end(file);return;
  }
  if(req.method==='GET'&&!path.startsWith('/api/')){
    res.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});res.end(html);return;
  }
  if(req.method==='GET'&&path==='/api/status')return js(res,200,{state:'IDLE'});
  if(req.method==='GET'&&path==='/api/native/status')return failStatus?js(res,503,{}):js(res,200,status);
  if(req.method==='GET'&&path==='/api/native/config')return failConfig?js(res,503,{error:'配置未就绪'}):js(res,200,config);
  if(req.method==='GET'&&path==='/api/native/report')return js(res,status.reportReady?200:404,{reportReady:status.reportReady});
  if(req.method==='GET'&&path.startsWith('/api/native/report/')){
    const file=path.slice('/api/native/report/'.length);
    if(!status.reportReady||!Object.hasOwn(reportFixtures,file))return js(res,404,{});
    const payload=reportDir?await readFile(join(reportDir,file)):reportFixtures[file];
    res.writeHead(200,{'Content-Type':'text/csv; charset=utf-8'});res.end(payload);return;
  }
  if(req.method!=='POST')return js(res,404,{});
  let payload;
  for await(const chunk of req)payload=(payload??'')+chunk;
  const body=payload?JSON.parse(payload):undefined;
  log.push([path,u.search,body]);
  if(path==='/api/native/start'&&!u.search&&body?.profile==='tcp-10k'){
    if(rejectPasswordRequest)return js(res,403,{error:'Fixture simulates a server error containing '+proofPassword});

    status={...initial,state:'STEADY',active:true,profile:'tcp-10k',phase:'steady',runId:'fixture-001',progress:{round:5,totalRounds:120,connections:10000,acks:50000,misses:0,p99Ms:24.53,elapsedMs:25000}};
  }else if(path==='/api/native/stop'&&!u.search){
    status={...status,state:'DRAINING',phase:'drain'};
  }else if(path==='/api/native/reset'&&!u.search){
    status={...initial,state:'IDLE'};
  }else return js(res,400,{error:'unexpected fixture request'});
  return js(res,202,status);
});
await new Promise(r=>server.listen(0,'127.0.0.1',r));
const base='http://127.0.0.1:'+server.address().port;
let browser;
try{
  browser=await chromium.launch(process.env.SIP_CHROMIUM_PATH ? {executablePath:process.env.SIP_CHROMIUM_PATH} : {});
  const width=Number(process.env.NATIVE_UI_VIEWPORT)||390;
  const page=await browser.newPage({viewport:{width,height:840}});
  const errors=[];
  page.on('pageerror',e=>errors.push(e.message));
  await page.route('**/*',r=>new URL(r.request().url()).origin===base?r.continue():r.abort());
  const exact=(id,value)=>page.waitForFunction(([id,value])=>document.getElementById(id).textContent===value,[id,value]);
  const byId=id=>page.locator('#'+id);
  const button=name=>page.getByRole('button',{name,exact:true});
  const goNative=async()=>{await page.getByRole('tab',{name:'模拟器基线'}).focus();await page.keyboard.press('ArrowRight');};
  await page.goto(base);
  assert.equal(await page.getByRole('tab',{name:'原生 TCP 验收'}).getAttribute('aria-selected'),'true');
  await page.getByRole('tab',{name:'模拟器基线'}).click();
  await byId('baseline-panel').waitFor();
  await exact('state-label','待初始化');
  assert.equal(await page.getByRole('tab',{name:'模拟器基线'}).getAttribute('aria-selected'),'true');
  assert.deepEqual(log,[]);
  await goNative();
  await exact('native-state','原生运行器未配置');
  assert.ok(await page.getByRole('link',{name:'新建压测任务'}).isVisible());
  status={...initial};
  await exact('native-state','待启动');
  await page.getByRole('link',{name:'新建压测任务'}).click();
  await page.getByRole('heading',{name:'新建压测任务'}).waitFor();
  await page.waitForFunction(()=>document.getElementById('native-profile').options.length===3);
  assert.ok(await button('提交并启动压测').isDisabled());
  await byId('native-profile').selectOption('tcp-smoke');
  assert.equal(await byId('task-upstream-host').inputValue(),'127.0.0.1');
  assert.equal(await byId('task-upstream-port').inputValue(),'25112');
  assert.equal(await byId('task-platform-id').inputValue(),'34020000002000000001');
  assert.ok(await byId('task-upstream-host').evaluate(e=>e.readOnly));
  await byId('task-password').waitFor();
  assert.equal(await byId('task-password').getAttribute('autocomplete'),'new-password');
  assert.equal(await byId('task-password').inputValue(),'');
  assert.equal(await byId('task-sip-user').inputValue(),'按设备编号使用独立用户名');
  await exact('task-secret-status','已配置，密码仅由服务器持有');
  await exact('task-expiry','300 秒');
  await exact('task-heartbeat','5 秒');
  await exact('task-renewal','150 秒');
  await byId('native-profile').selectOption('tcp-10k');
  assert.equal(await byId('task-upstream-port').inputValue(),'25060');
  assert.deepEqual(log,[]);
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth),true);
  if(process.env.NATIVE_UI_SCREENSHOT)await page.screenshot({path:process.env.NATIVE_UI_SCREENSHOT,fullPage:true});
  await byId('task-password').fill(proofPassword);
  await byId('native-profile').selectOption('tcp-smoke');
  assert.equal(await byId('task-password').inputValue(),'');
  await byId('native-profile').selectOption('tcp-10k');
  await byId('task-password').fill('invalid-quote"password');
  await button('提交并启动压测').click();
  await page.getByRole('alert').filter({hasText:'临时密码需为'}).waitFor();
  assert.deepEqual(log,[]);
  rejectPasswordRequest=true;
  await byId('task-password').fill(proofPassword);
  await button('提交并启动压测').click();
  await exact('task-error','启动未确认。请检查本机运行器状态后再试。');
  assert.equal(await byId('task-password').inputValue(),'');
  assert.ok(!page.url().includes(proofPassword));
  assert.equal(await page.evaluate(secret=>JSON.stringify({...localStorage,...sessionStorage}).includes(secret),proofPassword),false);
  assert.notEqual(await page.locator('body').innerText().then(t=>t.includes(proofPassword)),true);
  rejectPasswordRequest=false;
  await button('提交并启动压测').click();
  await exact('native-state','稳态运行');
  await exact('native-round','5 / 120');
  await exact('native-connections','10,000');
  await exact('native-p99','24.53 ms');
  await exact('native-time','00:00:25');
  assert.ok(await byId('native-chart').isVisible());
  assert.ok(await byId('native-report').isHidden());
  await button('停止并注销').click();
  await exact('native-state','注销中');
  assert.ok(await button('停止并注销').isDisabled());
  await page.reload();
  assert.deepEqual(log,[['/api/native/start','',{...expectedStart,upstream:{...upstream,password:proofPassword}}],['/api/native/start','',expectedStart],['/api/native/stop','',undefined]]);
  await exact('native-state','注销中');
  status={...status,state:'COMPLETE',active:false,reportReady:true,
    ...(reportDir?{runId:'tcp-reference',progress:{round:120,totalRounds:120,connections:0,acks:1200000,misses:0,p99Ms:11.893},elapsedMs:606220}:{}),
    verdicts:{signal:'PASS',pointplay:'PASS',cleanup:'PASS',memory:'UNVERIFIED',udpCold:'FAIL'}};
  await exact('native-verdict-signal','通过');
  await exact('native-verdict-memory','未核验');
  await exact('native-verdict-udpCold','未通过');
  await exact('native-chart-source','报告采样');
  if(!reportDir)await exact('native-pointplay-p99','136.01 ms');
  assert.ok(await byId('native-memory-chart').isVisible());
  assert.equal(await byId('native-memory-chart').locator('path').count(),2);
  assert.ok(await byId('native-verdict-memory').getAttribute('data-tone')==='pending');
  if(process.env.NATIVE_UI_DASHBOARD_SCREENSHOT)await page.screenshot({path:process.env.NATIVE_UI_DASHBOARD_SCREENSHOT,fullPage:true});
  await page.getByRole('link',{name:'性能与资源'}).click();
  await page.waitForURL('**/#performance');
  assert.ok(await byId('performance').isVisible());
  await page.getByRole('link',{name:'打开验收图表报告 ↗'}).waitFor();
  assert.equal(await byId('native-report').getAttribute('href'),'/api/native/report');
  failStatus=true;
  await exact('native-connectivity','连接中断，显示上次记录');
  assert.ok(await byId('native-report').isHidden());
  assert.ok(await button('清除本轮显示').isDisabled());
  failStatus=false;
  await exact('native-connectivity','本机状态已同步');
  await button('清除本轮显示').click();
  await exact('native-state','待启动');
  status={...initial,state:'UNKNOWN',message:'注销未确认'};
  await exact('native-state','结果待复核');
  assert.ok(await button('清除本轮显示').isDisabled());
  failConfig=true;
  await page.getByRole('link',{name:'新建压测任务'}).click();
  await exact('task-error','配置未就绪');
  assert.ok(await button('提交并启动压测').isDisabled());
  assert.equal(await byId('task-upstream-host').inputValue(),'');
  await page.getByRole('link',{name:'取消',exact:true}).click();
  await exact('native-state','结果待复核');
  assert.equal(await page.evaluate(()=>document.documentElement.scrollWidth<=window.innerWidth),true);
  assert.deepEqual(errors,[]);
  assert.deepEqual(log,[['/api/native/start','',{...expectedStart,upstream:{...upstream,password:proofPassword}}],['/api/native/start','',expectedStart],['/api/native/stop','',undefined],['/api/native/reset','',undefined]]);
  console.log('NATIVE_UI_LOCAL_MOCK_PASS');
}finally{
  await browser?.close();await new Promise(r=>server.close(r));
}
