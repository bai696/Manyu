import http from 'node:http'
import {execFileSync} from 'node:child_process'
import {join} from 'node:path'

// Ask Windows to apply its own bypass rules to these public URLs only.
const hosts=['auth.openai.com','api.openai.com','www.cloudflare.com']
const script=String.raw`
$ErrorActionPreference='Stop'
$proxy=[System.Net.WebRequest]::GetSystemWebProxy()
foreach ($address in 'https://auth.openai.com/api/accounts/oauth/token','https://api.openai.com/v1/responses','https://www.cloudflare.com/cdn-cgi/trace') {
  $u=[uri]$address
  if ($proxy.IsBypassed($u)) { Write-Output 'DIRECT'; continue }
  $p=$proxy.GetProxy($u)
  if (!$p -or $p.UserInfo -or $p.Scheme -notin 'http','https') {throw 'Unsupported proxy'}
  Write-Output $p.GetLeftPart([System.UriPartial]::Authority)
}
`
export function configureWindows(){
  if(process.platform!=='win32'||!http.setGlobalProxyFromEnv)throw Error('需要 Windows 和支持 setGlobalProxyFromEnv 的 Node.js')
  let routes
  try{
    const ps=join(process.env.SystemRoot,'System32','WindowsPowerShell','v1.0','powershell.exe')
    routes=execFileSync(ps,['-NoProfile','-NonInteractive','-Command',script],
      {encoding:'utf8',timeout:20000,windowsHide:true,stdio:['ignore','pipe','pipe']}).trim().split(/\r?\n/)
  }catch{throw Error('读取 Windows 代理失败，已停止。')}
  const proxies=new Set(routes.filter(x=>x!=='DIRECT'))
  if(routes.length!==hosts.length||proxies.size>1)throw Error('本次检测到多条不同的代理路径，已停止。')
  if(proxies.size){
    const proxy=[...proxies][0]
    const bypass=['localhost','127.0.0.1','[::1]',...hosts.filter((_,i)=>routes[i]==='DIRECT')]
    http.setGlobalProxyFromEnv({HTTPS_PROXY:proxy,NO_PROXY:bypass.join(',')})
  }else if(process.env.NODE_USE_ENV_PROXY==='1'||process.env.NODE_OPTIONS?.includes('--use-env-proxy')){
    throw Error('Windows 指定直连，但 Node 启用了环境代理。已停止。')
  }
  return Object.fromEntries(hosts.map((h,i)=>[h,routes[i]==='DIRECT'?'direct':'system proxy']))
}
