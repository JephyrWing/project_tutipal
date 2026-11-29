import { test } from 'node:test'
import assert from 'node:assert/strict'
import { screenResult } from '../src/utils/screenResult.js'
import { screenSummaryText } from '../src/utils/screenSummary.js'
import { createScreenAnalysis } from '../src/utils/screenAnalysis.js'

const ready = {schemaVersion:1,status:'ready',summary:'요약',detail:'PRIVATE_DETAIL',warnings:[],text:'구형 표시'}
test('versioned status is authoritative and detail is display only', () => {
 assert.equal(screenResult(ready).summary,'요약');assert.equal(screenResult(ready).detail,'PRIVATE_DETAIL')
 assert.equal(screenSummaryText({...ready,status:'no_text'}),'')
 assert.equal(screenSummaryText({...ready,schemaVersion:2}),'')
 assert.equal(screenResult({text:'legacy',detail:'UNCONFIRMED'}).detail,null)
})
for (const status of ['no_text','needs_confirmation']) test(`${status} never records or attaches notice/detail to chat`, async () => {
 const records=[],answers=[];let describes=0
 const response={schemaVersion:1,status,summary:null,detail:null,warnings:['insufficient_evidence'],text:'MODEL_UNSAFE_TEXT'}
 const engine=createScreenAnalysis({capture:async()=>({status:'ok',image:'synthetic',changed:false}),
  describe:async()=>{describes++;return response},observe:async(...a)=>records.push(a),
  onAnswer:a=>answers.push(a),onSuggestion:()=>{},onGone:()=>{},onError:e=>{throw e}})
 engine.setRunning(true);await engine.look();await engine.look()
 assert.equal(describes,1);assert.deepEqual(records,[]);assert.equal(await engine.summaryForChat(),undefined)
 assert.equal((await engine.resultForDisplay()).status,status);assert.ok(!answers.join('').includes('MODEL_UNSAFE_TEXT'))
})
test('ready persists/attaches only summary; stop clears full detail and late response', async () => {
 const records=[],results=[];let resolve;let calls=0
 const pending=new Promise(r=>resolve=r)
 const engine=createScreenAnalysis({capture:async()=>({status:'ok',image:'synthetic',changed:true}),
  describe:()=>++calls===1?Promise.resolve(ready):pending,observe:async(...a)=>records.push(a),
  onAnswer:()=>{},onResult:r=>results.push(r),onSuggestion:()=>{},onGone:()=>{},onError:e=>{throw e}})
 engine.setRunning(true);await engine.look();assert.equal(await engine.summaryForChat(),'요약')
 assert.equal((await engine.resultForDisplay()).detail,'PRIVATE_DETAIL')
 assert.ok(!JSON.stringify(records).includes('PRIVATE_DETAIL'))
 const work=engine.look();await Promise.resolve();engine.setRunning(false);resolve({...ready,detail:'LATE'});await work
 assert.equal(await engine.resultForDisplay(),undefined);assert.equal(results.at(-1),null)
})
test('malformed versioned responses never downgrade to text', () => {
 for (const value of [2,[],{}, {...ready,schemaVersion:2},{...ready,status:'unknown'}, {...ready,detail:null},
  {...ready,summary:'가'.repeat(401)},{...ready,detail:'나'.repeat(6001)}, {...ready,warnings:['RAW_SECRET']},
  {...ready,status:'no_text',summary:'unsafe',detail:null}]) assert.throws(()=>screenResult(value))
 assert.equal(screenResult({...ready,summary:'가'.repeat(400),detail:'나'.repeat(6000)}).detail.length,6000)
})
