import {Database} from "bun:sqlite"; const d=new Database("/root/backend-run/dev.db",{readonly:true});
const r=d.query("select path,status,createdAt t from RequestLog order by createdAt").all() as any[];
console.log("rows",r.length,new Date(r[0].t).toISOString(),new Date(r.at(-1).t).toISOString());
// 15 秒以上の空きで回を分ける
let runs:any[][]=[[]];for(const x of r){const c=runs.at(-1)!;if(c.length&&x.t-c.at(-1).t>8000)runs.push([]);runs.at(-1)!.push(x)}
for(const c of runs.slice(-14)){ if(c.length<30)continue; const k:any={};const ic:any={};
 const f=c.findIndex(x=>x.status==401); const pre=f<0?c:c.slice(0,f);
 for(const x of pre){const p=x.path.includes('/user/icon/')?'icon':x.path.includes('/user/info/')?'info':x.path.includes('get-history')?'history':x.path.includes('/message/file/')?'file':'other';k[p+x.status]=(k[p+x.status]||0)+1;if(p=='icon')ic[x.path]=(ic[x.path]||0)+1}
 const h:any={};Object.values(ic).forEach((n:any)=>h[n]=(h[n]||0)+1);
 console.log(new Date(c[0].t).toISOString(),"len",c.length,"dur",c.at(-1).t-c[0].t,"first401",f<0?null:c[f].t-c[0].t,"before401",pre.length,JSON.stringify(k),"icon/人",JSON.stringify(h));}
