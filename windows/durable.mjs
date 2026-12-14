import {vault} from './vault.mjs'
import {createHash,createCipheriv,createDecipheriv,randomBytes} from 'node:crypto'
import {mkdirSync,readFileSync,writeFileSync,renameSync,existsSync} from 'node:fs'
import {join} from 'node:path'

export function pairing(root,reset=false) {
 const store=vault(join(root,'Pair82'))
 const saved=reset?null:store.load()
 if(saved){
   if(!/^[A-Z2-7]{20}$/.test(saved.code))throw Error('bad_pair')
   return saved.code
 }
 const code=Array.from(randomBytes(20),v=>'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567'[v%32]).join('')
 store.save({code})
 if(store.load()?.code!==code)throw Error('pair_write')
 return code
}

const hash=s=>createHash('sha256').update(s).digest()
export function receipts(directory,code) {
 const key=hash('manyu-receipts-v1:'+code)
 const folder=join(directory,'resume82',hash(key).toString('hex').slice(0,20))
 mkdirSync(folder,{recursive:true})
 return async function run(id,image,model,submit){
  if(!id)return submit()
  if(!/^[0-9a-f-]{36}$/.test(id))return {error:'任务编号不正确'}
  const file=join(folder,hash(id).toString('hex')+'.bin')
  const aad=Buffer.from(id)
  function save(value){
   const iv=randomBytes(12),cipher=createCipheriv('aes-256-gcm',key,iv)
   cipher.setAAD(aad)
   const bytes=Buffer.concat([iv,cipher.update(JSON.stringify({image,model,value})),cipher.final(),cipher.getAuthTag()])
   writeFileSync(file+'.tmp',bytes,{flush:true})
   renameSync(file+'.tmp',file)
  }
  try{
   if(existsSync(file)){
    const raw=readFileSync(file)
    const dec=createDecipheriv('aes-256-gcm',key,raw.subarray(0,12))
    dec.setAAD(aad)
    dec.setAuthTag(raw.subarray(-16))
    const record=JSON.parse(Buffer.concat([dec.update(raw.subarray(12,-16)),dec.final()]))
    if(record.image!==image||record.model!==model)return {error:'任务与当前模型或页面不符，请手动重译'}
    return record.value??{error:'已提交但结果未确认，已暂停。请核对后手动重译'}
   }
   save(null)
   const value=await submit()
   if(value.limited) {
    const {unlinkSync}=await import('node:fs')
    unlinkSync(file)
   } else save(value)
   return value
  }catch{return {error:'任务记录异常，已暂停，请手动检查'}}
 }
}
