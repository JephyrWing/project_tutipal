// Actual React/dialog/SSE in sandboxed Electron. OS inputs and API responses are synthetic.
import { createServer } from 'vite'
import react from '@vitejs/plugin-react'
import { _electron } from 'playwright'
import { expect } from '@playwright/test'
import electronPath from 'electron'
import { mkdtemp, writeFile, rm } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import os from 'node:os'
import path from 'node:path'
const root = fileURLToPath(new URL('../', import.meta.url))
const temp = await mkdtemp(path.join(os.tmpdir(), 'tutipal-screen-detail-'))
const entry = `
import React from 'react';import{createRoot}from'react-dom/client';import{MemoryRouter}from'react-router-dom';import Widget from '/src/pages/WidgetPage.jsx';
import '/src/styles/global.css';import '/src/styles/app.css';
window.context={mode:'personal',topic:'수학'};window.settings={enabled:true,sourceId:'window:A'};window.target='ok';window.captures=0;
window.desktop={getWidgetChatContext:async()=>{if(window.contextGate)await window.contextGate;return {...window.context}},
 onWidgetChatContextChanged:cb=>{window.fireContext=cb;return()=>{}},captureScreen:async()=>{window.captures++;return{status:window.target,image:'SYNTHETIC_IMAGE',changed:window.frameChanged!==false,sourceId:'window:A'}},
 getScreenTargetStatus:async()=>({status:window.target}),getScreenSettings:async()=>({...window.settings}),getReviewDeletionState:async()=>false,
 onReviewDeletionChanged:cb=>{window.fireDeletion=cb;return()=>{}},onScreenSettingsChanged:cb=>{window.fireSettings=cb;return()=>{}},openChat:()=>{window.openedChat=true}};
createRoot(document.getElementById('root')).render(React.createElement(MemoryRouter,null,React.createElement(Widget)));
`
const server = await createServer({ root, configFile:false, plugins:[react(), {
  name:'screen-detail-fixture', resolveId:id=>id==='/detail-entry.js'?'\0detail-entry':null,
  load:id=>id==='\0detail-entry'?entry:null,
  configureServer(s) { s.middlewares.use(async(req,res,next)=>{
    if (!req.url.startsWith('/detail.html')) return next()
    try { res.setHeader('Content-Type','text/html'); res.end(await s.transformIndexHtml('/detail.html','<div id="root"></div><script type="module" src="/detail-entry.js"></script>')) } catch(e) { next(e) }
  }) },
}], server:{host:'127.0.0.1',port:0}, optimizeDeps:{noDiscovery:true,include:['react','react-dom/client','react/jsx-dev-runtime','react-router-dom']} })
const deferred=()=>{let resolve;return{promise:new Promise(r=>{resolve=r}),resolve}}
let app, gate, screenGate, checks=0
const started=new Date().toISOString()
try {
  await server.listen()
  const main=path.join(temp,'main.cjs')
  await writeFile(main,`const{app,BrowserWindow}=require('electron');app.setPath('userData',${JSON.stringify(path.join(temp,'profile'))});app.whenReady().then(()=>new BrowserWindow({show:false,width:380,height:340,useContentSize:true,webPreferences:{sandbox:true,contextIsolation:true,nodeIntegration:false}}).loadURL('about:blank'));`)
  const env={...process.env};delete env.ELECTRON_RUN_AS_NODE
  app=await _electron.launch({executablePath:electronPath,args:[main],env})
  const page=await app.firstWindow(), errors=[], screens=[], chats=[]
  page.on('pageerror',e=>errors.push(e.message))
  let summary='분수의 통분을 공부하고 있어요.', detail='PRIVATE_DETAIL 통분할 때 분모를 맞추는 이유를 확인해요.\n'.repeat(30), status='ready', invalid=false, accessStatus=0, fail=false
  let session={id:10,myRole:'STUDENT',hideAnswers:false,ended:false}, sessionFailure=0
  let socket, subscription, connections=0
  await page.routeWebSocket('**/ws', ws=>{
    socket=ws
    subscription=undefined;connections++
    ws.onMessage(raw=>{
      const frame=String(raw)
      if(frame.startsWith('CONNECT'))ws.send('CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0')
      if(frame.startsWith('SUBSCRIBE')&&frame.includes('destination:/topic/sessions/10/events'))subscription=/\nid:([^\n]+)/.exec(frame)?.[1]
    })
  })
  const policyEvent=async type=>{
    await expect.poll(()=>!!subscription).toBe(true)
    socket.send(`MESSAGE\nsubscription:${subscription}\nmessage-id:policy-${checks}\ndestination:/topic/sessions/10/events\n\n${JSON.stringify({type,id:10})}\0`)
  }
  await page.route(url=>url.pathname.startsWith('/api/'),async route=>{
    const name=new URL(route.request().url()).pathname
    const json=(body,status=200)=>route.fulfill({status,contentType:'application/json',body:JSON.stringify(body)}).catch(()=>{})
    if(name==='/api/users/me')return json({id:1,role:'USER'})
  if(name.startsWith('/api/sessions/'))return json({id:Number(name.split('/').at(-1)),myRole:'STUDENT',topic:'수학',ended:false})
  if(name==='/api/conversations')return json({id:'31'})
  if(name==='/api/auth/csrf')return json({headerName:'X-CSRF',token:'synthetic'})
    if(name==='/api/review/observe')return json({})
    if(name==='/api/sessions/10')return sessionFailure?json({message:'수업 권한 확인 실패'},sessionFailure):json(session)
    if(name==='/api/screen'){screens.push(route.request().postDataJSON());if(accessStatus)return json({status:accessStatus,message:'수업이 종료됐어요'},accessStatus);const own={schemaVersion:1,status,summary:status==='ready'?summary:null,detail:status==='ready'&&!invalid?detail:null,warnings:[],text:summary};if(screenGate)await screenGate.promise;return json(own)}
    if(/^\/api\/conversations\/[1-9]\d*\/messages$/.test(name)){
      chats.push(route.request().postDataJSON());const own=chats.length
      if(gate)await gate.promise
      if(fail)return json({message:'모의 연결 실패'},503)
      return route.fulfill({contentType:'text/event-stream',body:'event: delta\ndata: '+JSON.stringify({t:'답변 '+own})+'\n\nevent: saved\ndata: {"userMessageId":"11","assistantMessageId":"12"}\n\nevent: done\ndata: {}\n\n'}).catch(()=>{})
    }
    throw Error('Unexpected API '+name)
  })
  await page.goto(`http://127.0.0.1:${server.httpServer.address().port}/detail.html`)
  const open=page.getByRole('button',{name:'자세히 보기',exact:true})
  const dialog=page.getByRole('dialog',{name:'화면 분석 상세'})
  await expect(open).toBeVisible();const captures=await page.evaluate(()=>window.captures), requests=screens.length
  await open.click();await expect(dialog).toBeVisible()
  await expect(dialog.getByText(summary,{exact:true})).toBeVisible()
  await expect(dialog.getByText(detail,{exact:true})).toBeVisible()
  await expect(page.getByText('UNCONFIRMED_DETAIL_DO_NOT_USE')).toHaveCount(0)
  expect(screens.length).toBe(requests);expect(await page.evaluate(()=>window.captures)).toBe(captures)
  expect(await dialog.evaluate(n=>n.scrollHeight>n.clientHeight && n.getBoundingClientRect().bottom<=innerHeight)).toBe(true)
  await dialog.getByRole('button',{name:'상세 닫기'}).scrollIntoViewIfNeeded()
  await expect(dialog.getByRole('button',{name:'상세 닫기'})).toBeFocused()
  await page.keyboard.press('Shift+Tab');expect(await dialog.evaluate(n=>n.contains(document.activeElement))).toBe(true)
  await page.keyboard.press('Escape');await expect(dialog).toHaveCount(0);await expect(open).toBeFocused()
  checks++;console.log('PASS open/close/focus/scroll/no extra requests/no invented detail')
  if(process.env.PT45_DETAIL_SCREENSHOT){
    await open.click();await page.screenshot({path:process.env.PT45_DETAIL_SCREENSHOT});await page.keyboard.press('Escape')
  }

  await open.click();await dialog.getByRole('textbox',{name:'화면 질문'}).fill('なぜ通分するの？')
  await page.evaluate(()=>{window.contextGate=new Promise(r=>{window.releaseContext=r});const form=document.querySelector('dialog form');for(let i=0;i<2;i++)form.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}))})
  await expect(dialog.getByRole('button',{name:'보내기',exact:true})).toBeDisabled()
  await page.evaluate(()=>{window.releaseContext();window.contextGate=null})
  await expect(dialog.getByText('답변 1',{exact:true})).toBeVisible();expect(chats.length).toBe(1)
  expect(chats[0].screenSummary).toBe(summary.trim());expect(chats[0].content).toBe('なぜ通分するの？')
  expect(Object.keys(chats[0]).sort()).toEqual(['clientMessageId','content','screenSummary'])
  expect(JSON.stringify(chats)).not.toContain('PRIVATE_DETAIL');expect(JSON.stringify(chats)).not.toContain('SYNTHETIC_IMAGE');expect(screens.length).toBe(requests)
  checks++;console.log('PASS dialog question one POST and summary only')

  fail=true;await dialog.getByRole('textbox').fill('다시 설명해 줘');await dialog.getByRole('button',{name:'보내기',exact:true}).click()
  await expect(dialog.getByRole('button',{name:'질문 다시 시도'})).toBeVisible();expect(chats.length).toBe(2)
  fail=false;await dialog.getByRole('button',{name:'질문 다시 시도'}).click();await expect(dialog.getByText('답변 3',{exact:true})).toBeVisible()
  checks++;console.log('PASS manual retry only')

  gate=deferred();await dialog.getByRole('textbox').fill('중지 질문');await dialog.getByRole('button',{name:'보내기',exact:true}).click()
  await expect.poll(()=>chats.length).toBe(4);await dialog.getByRole('button',{name:'답변 중지'}).click();gate.resolve();gate=null
  await expect(dialog.getByText('답변을 중지했어요.',{exact:true})).toBeVisible();await expect(page.getByText('답변 4',{exact:true})).toHaveCount(0)
  checks++;console.log('PASS stop rejects late chat')

  await page.keyboard.press('Escape');await page.getByRole('button',{name:'일시정지',exact:true}).click()
  await expect(open).toHaveCount(0);await expect(dialog).toHaveCount(0)
  await page.getByRole('button',{name:'다시 시작',exact:true}).click();await expect(open).toBeVisible();await open.click()
  screenGate=deferred();await page.evaluate(()=>window.fireContext());await expect(dialog).toHaveCount(0)
  await expect.poll(()=>screens.length).toBeGreaterThan(requests+1)
  await page.evaluate(()=>{window.settings={enabled:false};window.fireSettings()});screenGate.resolve();screenGate=null
  await expect(page.getByText('꺼짐',{exact:true})).toBeVisible();await expect(open).toHaveCount(0)
  checks++;console.log('PASS pause/context/off reject late analysis')

  summary='<img src=x onerror=alert(1)> 새 요약';await page.evaluate(()=>{window.settings={enabled:true,sourceId:'window:A'};window.fireSettings()})
  await expect(open).toBeVisible();await open.click();await expect(dialog.getByText(summary,{exact:true})).toBeVisible()
  expect(await dialog.locator('img').count()).toBe(0)
  await page.evaluate(()=>window.fireDeletion(true));await expect(dialog).toHaveCount(0);await expect(open).toHaveCount(0)
  await page.evaluate(()=>window.fireDeletion(false));await page.evaluate(()=>window.fireContext());await expect(open).toBeVisible()
  await page.evaluate(()=>{window.target='gone'});await open.click();await expect(dialog).toHaveCount(0);await expect(page.getByText('창 종료',{exact:true})).toBeVisible()
  checks++;console.log('PASS deletion/closed target/text escaping')
  for(const nextStatus of ['needs_confirmation','no_text']){
    status=nextStatus;await page.evaluate(()=>{window.target='ok';window.fireSettings()});await expect(open).toBeVisible();await open.click()
    await expect(dialog.getByRole('heading',{name:'상세 설명',exact:true})).toHaveCount(0)
    await expect(dialog.getByText(nextStatus==='no_text'?'화면에서 읽을 내용을 찾지 못했어요.':'화면 내용을 정확히 확인하기 어려워요. 글자를 크게 하거나 볼 창을 다시 골라 주세요.')).toBeVisible()
    await page.keyboard.press('Escape')
  }
  checks++;console.log('PASS non-ready notices without invented detail')
  status='ready';await page.evaluate(()=>{window.context={mode:'session',topic:'수학',sessionId:10};window.fireContext()});await expect(open).toBeVisible()
  await expect.poll(()=>screens.at(-1).sessionId).toBe(10)
  checks++;console.log('PASS session context sent to screen API')

  await page.evaluate(()=>{window.frameChanged=false});await open.click();await expect(dialog).toBeVisible()
  const beforePolicy=screens.length
  session={...session,hideAnswers:true};await policyEvent('settings')
  await expect(dialog).toHaveCount(0);await expect(open).toHaveCount(0)
  expect(screens.length).toBe(beforePolicy)
  checks++;console.log('PASS unchanged frame policy notification clears open detail without extra AI')

  await page.evaluate(()=>window.fireContext());await expect(open).toBeVisible()
  session={...session,myRole:'TEACHER'}
  await open.click();await expect(dialog).toHaveCount(0);await expect(open).toHaveCount(0)
  checks++;console.log('PASS role change is rechecked before reopening cached detail')

  await page.evaluate(()=>window.fireContext());await expect(open).toBeVisible();await open.click()
  socket.close();await expect(dialog).toHaveCount(0);await expect(open).toHaveCount(0)
  await expect.poll(()=>connections).toBe(2)
  await expect.poll(()=>!!subscription).toBe(true)
  checks++;console.log('PASS policy notification connection loss invalidates displayed detail')

  await page.evaluate(()=>window.fireContext());await expect(open).toBeVisible()
  sessionFailure=503;await open.click();await expect(dialog).toHaveCount(0);await expect(open).toHaveCount(0)
  checks++;console.log('PASS policy lookup failure never reopens stale detail')
  sessionFailure=0

  await page.evaluate(()=>window.fireContext());await expect(open).toBeVisible()
  session={...session,ended:true};await open.click();await expect(dialog).toHaveCount(0);await expect(open).toHaveCount(0)
  checks++;console.log('PASS ended session cache is rejected before display')
  session={...session,ended:false}
  await page.evaluate(()=>{window.frameChanged=true;window.fireSettings()});await expect(open).toBeVisible()
  invalid=true;await page.evaluate(()=>window.fireContext());await expect(open).toHaveCount(0)
  await expect(page.getByText('화면 분석 결과를 확인하지 못했어요. 잠시 후 다시 시도해 주세요.')).toBeVisible()
  checks++;console.log('PASS invalid response clears full result')
  invalid=false;await page.evaluate(()=>window.fireContext());await expect(open).toBeVisible();await open.click()
  accessStatus=410;await page.evaluate(()=>window.fireContext());await expect(dialog).toHaveCount(0);await expect(open).toHaveCount(0)
  await expect(page.getByText('수업이 종료됐어요',{exact:true})).toBeVisible()
  checks++;console.log('PASS access loss stops analysis and clears modal without personal fallback')
  expect(errors).toEqual([])
  console.log(JSON.stringify({started,ended:new Date().toISOString(),scenarios:15,passed:checks,failed:0,rendererErrors:errors}))
} finally {
  gate?.resolve();screenGate?.resolve()
  await app?.close();await server.close()
  const resolved=path.resolve(temp)
  if(path.dirname(resolved)!==path.resolve(os.tmpdir())||!path.basename(resolved).startsWith('tutipal-screen-detail-'))throw Error('Unexpected temp path')
  await rm(resolved,{recursive:true,force:true})
}
