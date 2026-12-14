import {execFileSync} from 'node:child_process'
import {mkdirSync,readFileSync,writeFileSync,renameSync,existsSync,unlinkSync,lstatSync} from 'node:fs'
import {randomUUID} from 'node:crypto'
import {join} from 'node:path'
import net from 'node:net'
const ps=join(process.env.SystemRoot,'System32','WindowsPowerShell','v1.0','powershell.exe')
function run(code,input=''){
 try{
  return execFileSync(ps,['-NoProfile','-NonInteractive','-Command',"$ErrorActionPreference='Stop';"+code],{input,encoding:'ascii',windowsHide:true,timeout:18000,stdio:['pipe','pipe','ignore']}).trim()
 }catch{throw Error('protected_store')}
}
function transform(bytes,op){
 const result=run("Add-Type -AssemblyName System.Security; $d=[Convert]::FromBase64String([Console]::In.ReadToEnd());$v=[Security.Cryptography.ProtectedData]::"+op+"($d,[Text.Encoding]::UTF8.GetBytes('ManyuVisionCheck/v1'),[Security.Cryptography.DataProtectionScope]::CurrentUser);[Console]::Write([Convert]::ToBase64String($v))",bytes.toString('base64'))
 if(!result)throw Error('empty_store')
 return Buffer.from(result,'base64')
}
export async function lock(dir){
 const srv=net.createServer(s=>s.destroy())
 const {createHash}=await import('node:crypto')
 const key=createHash('sha256').update(dir.toLowerCase()).digest('hex')
 await new Promise((ok,fail)=>{srv.once('error',fail);srv.listen('\\\\.\\pipe\\ManyuVisionCheck-'+key,ok)})
 return ()=>srv.close()
}
export function vault(dir){
 mkdirSync(dir,{recursive:true})
 if(lstatSync(dir).isSymbolicLink())throw Error('unsafe_store')
 run("$p=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::In.ReadToEnd()));$sid=[Security.Principal.WindowsIdentity]::GetCurrent().User;$a=New-Object System.Security.AccessControl.DirectorySecurity;$a.SetAccessRuleProtection($true,$false);$a.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($sid,'FullControl','ContainerInherit,ObjectInherit','None','Allow'));[IO.Directory]::SetAccessControl($p,$a)",Buffer.from(dir).toString('base64'))
 const path=join(dir,'session.dpapi')
 return {
  load(){return existsSync(path)?JSON.parse(transform(readFileSync(path),'Unprotect').toString('utf8')):null},
  save(record){
   const encrypted=transform(Buffer.from(JSON.stringify(record)),'Protect')
   const tmp=path+'.'+randomUUID()
   try{
    writeFileSync(tmp,encrypted,{flag:'wx',flush:true})
    renameSync(tmp,path)
   }finally{if(existsSync(tmp))unlinkSync(tmp)}
  }
 }
}
export function earliest(value){
 if(!value)return 0
 const x=Number(value)
 const time=Number.isFinite(x)?(x>1e12?x:x*1000):Date.parse(value)
 if(!Number.isFinite(time))throw Error('unknown_refresh_time')
 return time
}
export function tokens(old,tok){
 const scopes=(tok.scope??old.scopes??'').split(/\s+/)
 if(!scopes.includes('chatgpt.tokens.use.direct')||!scopes.includes('offline_access')||!tok.access_token||!tok.refresh_token||!(tok.expires_in>0))throw Error('grant')
 return {...old,access:tok.access_token,refresh:tok.refresh_token,id:tok.id_token??old.id,scopes:scopes.join(' '),expires:Date.now()+1000*tok.expires_in,earliest:earliest(tok.earliest_refresh_at)}
}
export async function renew(record,exchange,storage){
 if(Date.now()<Math.max(record.expires-180000,record.earliest))return record
 const updated=tokens(record,await exchange(record))
 storage.save(updated)
 return updated
}
