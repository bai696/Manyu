import {vault,lock,renew,tokens} from './vault.mjs'
import {mkdtempSync,readFileSync,rmSync} from 'node:fs'
import {join} from 'node:path'
import assert from 'node:assert/strict'
import {preferred} from './models.mjs'
import {parse,validate,explain} from './bridge.mjs'
const entry={src:'原文',zh:'译文',box:[0,2,80,99]}
const pack=JSON.stringify([entry])
const last='data: '+JSON.stringify({type:'response.completed',response:{output:[{content:[{type:'output_text',text:pack}]}]}})
assert.equal((await parse(new Response(last).body)).text,pack)
assert.equal((await parse(new Response('data: {"type":"response.output_text.delta","delta":"["}\r\n\r\n'+last).body)).text,pack)
await assert.rejects(parse(new Response('data: {"type":"response.incomplete"}\n').body),e=>e.hint==='模型输出未完成')
await assert.rejects(parse(new Response('data: {"type":"response.refusal.done"}\n').body),e=>e.hint.includes('未接受'))
assert.deepEqual(validate(JSON.stringify({groups:[entry,{...entry,box:[1,2,3,5]},{}]}),100,100),[entry])
assert.deepEqual(validate(JSON.stringify([{ko:'原文',zh:'译文',box:[-1,'2',80.1,99]}]),100,100),[entry])
assert.throws(()=>validate('[]',100,100),e=>e.hint.includes('没有识别'))
assert.throws(()=>validate('[',100,100),e=>e.hint.includes('JSON'))
assert.throws(()=>validate(pack,10,10),e=>e.hint.includes('坐标'))
assert(explain({cause:{code:'ECONNRESET'}}).includes('ECONNRESET'))
assert(explain({name:'TimeoutError'}).includes('超时'))
console.log('PASS stream completion, refusal, partial rows, coordinates and network diagnostics')
const sample=['gpt-4o','gpt-6.3-astra','gpt-6.1-terra'].map(slug=>({slug,visibility:'list'}))
assert.equal(preferred(sample),'gpt-6.1-terra')
assert.equal(preferred(sample,true),undefined)
assert.equal(preferred(sample.slice(0,2)),undefined)
assert.equal(preferred([{slug:'gpt-6.1-terra',visibility:'hidden'}]),undefined)
console.log('PASS Terra default, manual selection, missing and hidden models')
const dir=mkdtempSync(join(import.meta.dirname,'mock-'))
const unlock=await lock(dir)
try{
 await assert.rejects(lock(dir))
 const db=vault(dir)
 const one=tokens({client:'dummy',id:'mock-id'},{access_token:'mock-access-1',refresh_token:'mock-refresh-1',expires_in:3600,scope:'chatgpt.tokens.use.direct offline_access'})
 db.save(one)
 assert(!readFileSync(join(dir,'session.dpapi')).includes('mock-access'))
 assert.deepEqual(db.load(),one)
 const fail=()=>{throw Error('network')}
 assert.equal(await renew(one,fail,db),one)
 const late={...one,expires:Date.now()+100000}
 const held={...late,earliest:Date.now()+30000}
 assert.equal(await renew(held,fail,db),held)
 await assert.rejects(renew(late,fail,db))
 assert.deepEqual(db.load(),one)
 await renew(late,()=>({access_token:'mock-access-2',refresh_token:'mock-refresh-2',expires_in:3600}),db)
 assert.equal(db.load().refresh,'mock-refresh-2')
 assert.equal(db.load().access,'mock-access-2')
 console.log('PASS DPAPI, exclusive lock, early/late gates, network failure, rotation and reload (mock)')
}finally{
 unlock()
 if(dir.startsWith(join(import.meta.dirname,'mock-')))rmSync(dir,{recursive:true})
}

