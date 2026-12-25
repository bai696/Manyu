// Bounds apply to page jobs only. Each unique request owns a single promise.
export class PagePool {
  constructor({maximum=6, waitMs=24000, clock=Date.now}={}) {
    this.maximum=maximum
    this.limit=maximum
    this.waitMs=waitMs
    this.clock=clock
    this.jobs=new Map()
    this.queue=[]
    this.running=0
    this.until=0
    this.good=0
  }
  get size(){return this.jobs.size}
  get cooldown(){return Math.max(0,this.until-this.clock())}
  submit(key,priority,run){
    const same=this.jobs.get(key)
    if(same){
      same.priority ||= priority
      return same.promise
    }
    if(this.cooldown) return Promise.resolve(this.limited())
    if(this.queue.length>=4){
      if(priority){
        let evictIndex=-1
        for(let i=this.queue.length-1;i>=0;i--){
          if(!this.queue[i].priority){evictIndex=i;break}
        }
        if(evictIndex<0) return Promise.resolve({error:'预翻译队列已满，请稍后继续'})
        const [evicted]=this.queue.splice(evictIndex,1)
        clearTimeout(evicted.timer)
        this.jobs.delete(evicted.key)
        evicted.resolve({error:'预翻译队列已满，已让位于当前阅读页'})
      }else{
        return Promise.resolve({error:'预翻译队列已满，请稍后继续'})
      }
    }
    let resolve
    const promise=new Promise(done=>{resolve=done})
    const job={key,priority,run,resolve,promise}
    this.jobs.set(key,job)
    this.queue.push(job)
    job.timer=setTimeout(()=>{
      const index=this.queue.indexOf(job)
      if(index<0)return
      this.queue.splice(index,1)
      this.jobs.delete(key)
      resolve({error:'排队超时，本页未提交'})
    },this.waitMs)
    this.drain()
    return promise
  }
  limited(){return {error:'服务限流或额度不足（429），已暂停新任务，请稍后手动继续',limited:true,parallel:this.limit,retryMs:this.cooldown}}
  throttle(retryMs){
    this.good=0
    if(!this.cooldown)this.limit=Math.max(1,Math.floor(this.limit/2))
    this.until=Math.max(this.until,this.clock()+Math.max(30000,Number(retryMs)||0))
    for(const next of this.queue.splice(0)){
      clearTimeout(next.timer)
      this.jobs.delete(next.key)
      next.resolve(this.limited())
    }
  }
  drain(){
    while(!this.cooldown && this.running<this.limit && this.queue.length){
      const index=this.queue.findIndex(job=>job.priority)
      const [job]=this.queue.splice(Math.max(0,index),1)
      clearTimeout(job.timer)
      this.running++
      Promise.resolve().then(job.run).catch(()=>({error:'翻译任务中断'})).then(result=>{
        if(result.limited){
          this.throttle(result.retryMs)
          result=this.limited()
        }else if(!result.error && !this.cooldown && this.limit<this.maximum && ++this.good>=8){
          this.limit++
          this.good=0
        }
        this.running--
        this.jobs.delete(job.key)
        job.resolve(result)
        this.drain()
      })
    }
  }
}
