import {interfaces} from './bridge.mjs'
for(const {name,ip} of interfaces()) console.log(ip+' '+Buffer.from(name).toString('base64'))
