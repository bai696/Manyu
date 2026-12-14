export const defaultModel='gpt-6.1-terra'
export function preferred(models,manual=false){
 return manual ? undefined : models.find(m=>m.visibility==='list'&&m.slug===defaultModel)?.slug
}
