import {configureWindows} from './windows-network.mjs'
import {vault,lock,renew,tokens} from './vault.mjs'
import {randomUUID,randomBytes,createHash,createPublicKey,verify} from 'node:crypto'
import {join} from 'node:path'
import {existsSync} from 'node:fs'
import {spawn} from 'node:child_process'
import http from 'node:http'
import {start,parse} from './bridge.mjs'
import {createInterface} from 'node:readline/promises'
import {defaultModel,preferred} from './models.mjs'
let selected=''
const auth='https://auth.openai.com',resource='https://api.openai.com/v1'
const scope='openid profile email offline_access resource.invoke chatgpt.tokens.use.direct'
const dir=join(process.env.LOCALAPPDATA,'ManyuVisionCheck','SessionV1')
const random=()=>randomBytes(32).toString('base64url')
let stage='init',status=0,reason='',unlock
function check(x){if(!x)throw Error('check')}
async function request(url,options={}){
 status=0
 const res=await fetch(url,{...options,redirect:'error',signal:AbortSignal.timeout(url.endsWith('/responses')?110000:25000)})
 status=res.status
 if(!res.ok){
  const raw=await res.text().catch(()=>'')
  let e={}
  try{e=JSON.parse(raw)}catch{}
  const code=e.error?.code??e.error
  if(['invalid_grant','invalid_token','refresh_token_reused','refresh_token_invalidated','refresh_token_expired','access_denied','unsupported_country_region_territory','invalid_scope'].includes(code))reason=code
  const retry=res.headers.get('retry-after')
  const retryMs=retry ? (Number.isFinite(Number(retry)) ? Number(retry)*1000 : Date.parse(retry)-Date.now()) : 0
  throw Object.assign(Error('http'),{status:res.status,retryMs,detail:raw.slice(0,600)})
 }
 return res
}
async function exchange(args){
 return (await request(auth+'/api/accounts/oauth/token',{method:'POST',body:new URLSearchParams({...args,resource})})).json()
}
async function identity(token,client,nonce){
 const keys=(await (await request(auth+'/.well-known/jwks.json')).json()).keys
 const parts=token.split('.');check(parts.length===3)
 const decode=s=>JSON.parse(Buffer.from(s,'base64url'))
 const [head,payload,sig]=parts,h=decode(head)
 const key=keys.find(k=>k.kid===h.kid&&k.kty==='RSA')
 check(h.alg==='RS256'&&key&&verify('RSA-SHA256',Buffer.from(head+'.'+payload),createPublicKey({key,format:'jwk'}),Buffer.from(sig,'base64url')))
 const c=decode(payload)
 check(c.iss===auth&&[c.aud].flat().includes(client)&&c.sub&&c.exp>Date.now()/1000&&(!nonce||nonce===c.nonce)&&(!c.azp||c.azp===client))
 return c.sub
}
async function catalog(record,phase){
 stage='models'
 const c=await (await request(resource+'/models',{headers:{Authorization:'Bearer '+record.access}})).json()
 const list=c.models.filter(m=>m.visibility==='list'&&m.slug)
 check(list.length)
 if(process.argv[2]==='check')console.log(list.map(m=>m.slug).join(', '))
 if(phase==='server'){
  const manual=process.argv.includes('--choose')
  selected=preferred(list,manual)
  if(!selected && process.env.MANYU_IP82) throw Error("model_unavailable")
  if(!selected){
   console.log(manual?'本次手动选模型，下次正常启动仍优先使用 GPT-6.1 Terra。':'未找到 GPT-6.1 Terra。不会自动替换。')
   console.log('请仅选择支持图片的模型。')
   list.forEach((m,i)=>console.log(i+1,m.display_name||m.slug,'('+m.slug+')'))
   const rl=createInterface({input:process.stdin,output:process.stdout})
   const choice=await rl.question('如要使用其他模型，输入对应序号。直接回车退出  ')
   rl.close()
   selected=list[Number(choice)-1]?.slug
   if(!selected){console.log('未启动翻译服务');process.exitCode=0;return 0}
  }
  console.log('本次模型',selected)
 }
 console.log(JSON.stringify({phase,http:status,models:list.length,terra:list.some(m=>m.slug===defaultModel),remainingSeconds:Math.round((record.expires-Date.now())/1000),refreshAllowedIn:Math.max(0,Math.round((record.earliest-Date.now())/1000))}))
 return list.length
}
async function login(db,record){
 stage='login'
 const state=random(),nonce=random(),secret=random(),ticket=random()
 const challenge=createHash('sha256').update(secret).digest('base64url')
 const client=record.client||'dynamic_agent_client'
 let busy=false,origin,redirect,timer
 const result=Promise.withResolvers()
 function reply(r,text){
  r.writeHead(200,{'Content-Type':'text/html;charset=utf-8','Cache-Control':'no-store','Referrer-Policy':'no-referrer','Content-Security-Policy':"default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'"})
  r.end('<!doctype html><meta charset="utf-8"><title>漫屿 · 授权测试</title><style>body{max-width:670px;margin:10vh auto;padding:25px;color:#173949;font:18px/1.8 system-ui}a{color:#106a6b}</style><h2>漫屿 · 电脑端登录保持测试</h2>'+text+'<p><a href="https://chatgpt.com/#settings/Usage">查看 ChatGPT 用量</a></p>')
 }
 const server=http.createServer(async(q,r)=>{
  if(q.headers.host!==origin.slice(7)||q.method!=='GET'||!q.url.startsWith('/'))return r.writeHead(403).end()
  const u=new URL(q.url,origin),p=u.searchParams
  if(u.pathname==='/'+ticket){
   const params=new URLSearchParams({client_id:client,ext_agent_host_id:record.host,response_type:'code',redirect_uri:redirect,scope,resource,state,nonce,code_challenge_method:'S256',code_challenge:challenge})
   if(!record.client)params.set('agent_name_hint','Manyu Vision Check')
   return reply(r,'<p>授权后，本工具会在你当前 Windows 账户下加密保存 ChatGPT 登录和续期凭据。后续可在这台电脑恢复授权。测试只查询模型列表，不上传图片或调用模型。</p><p>可通过工具退出并删除本地凭据。请仅在你信任的个人电脑上使用。</p><a href="'+auth+'/api/accounts/authorize?'+params.toString().replaceAll('&','&amp;')+'">Continue with ChatGPT</a>')
  }
  if(busy||u.pathname!=='/auth/callback'||p.get('state')!==state)return r.writeHead(404).end()
  busy=true;clearTimeout(timer)
  try{
   stage='consent'
   if(p.has('error')){reason='access_denied';throw Error()}
   const issued=p.get('client_id')||record.client
   check(p.get('code')&&issued&&issued!=='dynamic_agent_client'&&(!record.client||issued===record.client))
   stage='exchange'
   const tok=await exchange({grant_type:'authorization_code',code:p.get('code'),client_id:issued,redirect_uri:redirect,code_verifier:secret})
   stage='identity'
   const sub=await identity(tok.id_token,issued,nonce)
   check(!record.sub||record.sub===sub)
   stage='save'
   const fresh=tokens({client:issued,host:record.host,sub},tok)
   db.save(fresh)
   const n=await catalog(fresh,'authorized')
   reply(r,'<p>授权已加密保存，当前可选模型 '+n+' 个。可关闭窗口。测试不发送图片，后续符合条件的请求使用 ChatGPT 套餐额度。</p>')
   result.resolve()
  }catch(e){reply(r,'<p>本次检查未完成，阶段 '+stage+'。没有发起模型推理。</p>');result.reject(e)}
 })
 try{
  await new Promise((ok,fail)=>{server.once('error',fail);server.listen(0,'127.0.0.1',ok)})
  origin='http://127.0.0.1:'+server.address().port;redirect=origin+'/auth/callback'
  const chrome=[process.env.LOCALAPPDATA,process.env.ProgramFiles,process.env['ProgramFiles(x86)']].map(p=>p+'/Google/Chrome/Application/chrome.exe').find(p=>existsSync(p))
  check(chrome)
  const child=spawn(chrome,['--new-window',origin+'/'+ticket],{detached:true,stdio:'ignore',windowsHide:false})
  child.once('error',result.reject);child.unref()
  timer=setTimeout(()=>result.reject(Error('timeout')),300000)
  console.log('Waiting for Chrome approval (5 minutes)')
  await result.promise
 }finally{clearTimeout(timer);server.close()}
}
async function main(){
 const mode=process.argv[2]||'check'
 check(['login','check','logout','serve'].includes(mode))
 stage='lock';unlock=await lock(dir)
 stage='store';const db=vault(dir)
 let rec=db.load()
 if(!rec&&mode==='login'){rec={host:'urn:uuid:'+randomUUID()};db.save(rec)}
 if(!rec||(!rec.refresh&&mode!=='login')){console.log('请先运行登录工具');process.exitCode=2;return}
 if(mode==='logout'){
  stage='revoke'
  let confirmed=false
  try{
   configureWindows()
   const conf=await (await request(auth+'/.well-known/openid-configuration')).json()
   check(conf.revocation_endpoint===auth+'/api/accounts/oauth/revoke')
   for(let n=0;n<2&&!confirmed;n++){
    try{
     const res=await request(conf.revocation_endpoint,{method:'POST',body:new URLSearchParams({token:rec.refresh,token_type_hint:'refresh_token',client_id:rec.client})})
     confirmed=res.status===200
    }catch{if(status&&status<500)break;await new Promise(ok=>setTimeout(ok,1200))}
   }
  }finally{
   db.save({host:rec.host,sub:rec.sub,client:rec.client})
   console.log(confirmed?'已撤销续期授权并清除本地令牌':'本地令牌已清除，远端撤销未确认，请检查 ChatGPT 安全设置。')
  }
  return
 }
 stage='network';configureWindows()
 if(mode==='login')return login(db,rec)
 stage='refresh'
 async function ready(){
 const next=await renew(rec,async old=>{
  const tok=await exchange({grant_type:'refresh_token',client_id:old.client,refresh_token:old.refresh})
  if(tok.id_token)check(await identity(tok.id_token,old.client)===old.sub)
  return tok
 },db)
 if(next!==rec){
  const proof=db.load()
  check(proof.sub===rec.sub&&proof.client===rec.client&&proof.refresh===next.refresh&&proof.access===next.access)
  console.log(JSON.stringify({phase:'rotation',accessChanged:next.access!==rec.access,refreshChanged:next.refresh!==rec.refresh,verifiedOnDisk:true}))
 }
 return next
 }
 const next=await ready()
 if(!await catalog(next,mode==='serve'?'server':next===rec?'restored':'refreshed'))return
 if(mode==='serve'){
  rec=next
  stage='server'
  let refreshing
  await start(selected,async (body,step)=>{
   step('授权续期')
   refreshing ??= ready().then(next => {rec=next}).finally(()=>{refreshing=undefined})
   await refreshing
   step('云端请求')
   const res=await request(resource+'/responses',{method:'POST',headers:{Authorization:'Bearer '+rec.access,'Content-Type':'application/json'},body:JSON.stringify(body)})
   step('接收译文')
   return parse(res.body)
  })
 }
}
try{await main()}catch(e){
 console.log(JSON.stringify({stage,http:status,error:reason||(e.code==='EADDRINUSE'?'busy':'check_failed')}))
 process.exitCode=1
}finally{unlock?.()}
