import assert from 'node:assert/strict'
import {mkdtempSync,readFileSync} from 'node:fs'
import {randomUUID,randomBytes,createCipheriv,createDecipheriv,createHash} from 'node:crypto'
import {pairing,receipts} from './durable.mjs'
import {makeServer} from './bridge.mjs'
import {once} from 'node:events'
import {EventEmitter} from 'node:events'
import {tmpdir} from 'node:os'
import {join} from 'node:path'
const root=mkdtempSync(join(tmpdir(),'manyu-test82-'))
const code=pairing(root)
assert.equal(pairing(root),code)
assert(!readFileSync(root+'/Pair82/session.dpapi').includes(code))
const key=createHash('sha256').update('manyu-v1:'+code).digest()
let count=0
function server(){return makeServer(code,async()=>{count++; await new Promise(ok=>setTimeout(ok,60));return {text:JSON.stringify([{src:'hi',zh:'你好',box:[0,2,80,99]}])}},'demo',root)}
async function post(s,obj){
 const id=randomBytes(12),cipher=createCipheriv('aes-256-gcm',key,id)
 cipher.setAAD(Buffer.from('manyu-request'))
 const packet=Buffer.concat([id,cipher.update(JSON.stringify(obj)),cipher.final(),cipher.getAuthTag()])
 const req={socket:{localAddress:'10.0.0.1',remoteAddress:'10.0.0.2'},url:'/page',method:'POST',headers:{'content-type':'application/octet-stream','content-length':packet.length},async *[Symbol.asyncIterator](){yield packet}}
 const res=new EventEmitter()
 res.writeHead=n=>{res.n=n;return res}
 res.end=v=>res.emit('result',v)
 const done=once(res,'result')
 s.emit('request',req,res)
 const [raw]=await done
 assert.equal(res.n,200)
 const d=createDecipheriv('aes-256-gcm',key,raw.subarray(0,12))
 d.setAAD(Buffer.concat([Buffer.from('manyu-reply'),id]))
 d.setAuthTag(raw.subarray(-16))
 return JSON.parse(Buffer.concat([d.update(raw.subarray(12,-16)),d.final()]))
}
const s=server()
assert((await post(s,{})).resume82)
const obj={jpeg:Buffer.from([255,216,255,217]).toString('base64'),w:100,h:100,ticket82:randomUUID()}
const [a,b]=await Promise.all([post(s,obj),post(s,obj)])
assert.equal(a.groups[0].zh,'你好')
assert.deepEqual(a,b)
assert.deepEqual(await post(server(),{...obj,memory:{}}),a)
assert.equal(count,1)
let id=randomUUID()
await receipts(root,code)(id,'a','b',async()=>{throw Error('interrupted')})
const missing=await receipts(root,code)(id,'a','b',()=>{count++})
assert.match(missing.error,/未确认/)
assert.equal(count,1)
assert.notEqual(pairing(root,true),code)
console.log('PASS DPAPI restart, rotation, encrypted probe, same-ticket concurrency, restart reuse, unknown pause')
