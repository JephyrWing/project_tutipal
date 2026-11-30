import test from 'node:test'
import assert from 'node:assert/strict'
import {screenResult,ANSWER_HIDDEN_NOTICE} from '../src/utils/screenResult.js'
import {createScreenAnalysis} from '../src/utils/screenAnalysis.js'
const blocked={schemaVersion:1,status:'needs_confirmation',summary:null,detail:null,warnings:['unsupported_content'],reason:'ANSWER_HIDDEN',text:'UNTRUSTED_5/6'}
test('server policy reason maps only to app fixed text',()=>{
 for(const value of [blocked,{text:'UNTRUSTED_5/6',reason:'ANSWER_HIDDEN'}]){
  const result=screenResult(value);assert.equal(result.text,ANSWER_HIDDEN_NOTICE);assert.equal(result.summary,null);assert.equal(result.detail,null)
 }
})
for(const [name,value]of Object.entries({unknown:{...blocked,reason:'OTHER'},ready:{...blocked,status:'ready',summary:'5/6',detail:'5/6'},body:{...blocked,detail:'5/6'},manualSummary:{text:'5/6',summary:'5/6',reason:'ANSWER_HIDDEN'},badWarning:{...blocked,warnings:['other']},badVersion:{...blocked,schemaVersion:2}})){
 test('invalid hidden reason response rejects '+name,()=>assert.throws(()=>screenResult(value)))
}
test('reasonless responses preserve existing ready and no-text behavior',()=>{
 assert.equal(screenResult({schemaVersion:1,status:'ready',summary:'개인 학습',detail:'설명',warnings:[]}).summary,'개인 학습')
 assert.equal(screenResult({...blocked,reason:undefined,status:'no_text'}).text,'화면에서 읽을 내용을 찾지 못했어요.')
 assert.equal(screenResult({...blocked,reason:undefined}).summary,null)
})
test('unchanged screenAnalysis never records or attaches blocked results and does not regenerate',async()=>{
 for(const manual of [false,true]){
  let posts=0,observes=0,changed=true;const answers=[]
  const engine=createScreenAnalysis({capture:async()=>({status:'ok',changed,image:'synthetic',sourceId:'window:synthetic'}),describe:async()=>{posts++;return manual?{text:'5/6',reason:'ANSWER_HIDDEN'}:blocked},observe:async()=>{observes++},checkPolicy:async()=> 'server-policy-key',onAnswer:t=>answers.push(t),onResult:()=>{},onSuggestion:()=>{},onGone:()=>{},onError:e=>{throw e}})
  engine.setRunning(true);await engine.look(manual?'설명해 주세요':undefined)
  assert.equal(answers[0],ANSWER_HIDDEN_NOTICE);assert.equal(observes,0);assert.equal(await engine.summaryForChat(),undefined)
  if(!manual){changed=false;await engine.look();assert.equal(posts,1);assert.equal((await engine.resultForDisplay()).detail,null)}
 }
})
