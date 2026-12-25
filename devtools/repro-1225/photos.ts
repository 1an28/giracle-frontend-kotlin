import {Database} from "bun:sqlite"; import {mkdirSync,writeFileSync} from "fs"; import {deflateSync,crc32} from "zlib";
const d=new Database("/root/backend-run/dev.db"); d.exec("PRAGMA busy_timeout=5000");
const ck=(t:string,b:Buffer)=>{const x=Buffer.concat([Buffer.from(t),b]);const l=Buffer.alloc(4);l.writeUInt32BE(b.length);const c=Buffer.alloc(4);c.writeUInt32BE(crc32(x)>>>0);return Buffer.concat([l,x,c]);};
const w=160,h=120,raw=Buffer.alloc((w*3+1)*h,120); for(let y=0;y<h;y++) raw[y*(w*3+1)]=0; const ih=Buffer.alloc(13); ih.writeUInt32BE(w,0); ih.writeUInt32BE(h,4); ih[8]=8; ih[9]=2;
const png=Buffer.concat([Buffer.from([137,80,78,71,13,10,26,10]),ck("IHDR",ih),ck("IDAT",deflateSync(raw)),ck("IEND",Buffer.alloc(0))]);
const dir="/root/backend-run/STORAGE/file/chan-big"; mkdirSync(dir,{recursive:true});
for(let i=5;i<600;i+=10){const m="m-"+String(i).padStart(4,"0");const u=(d.query("select userId from Message where id=?").get(m) as any).userId; writeFileSync(`${dir}/p${i}.png`,png);
 d.run("insert or ignore into MessageFileAttached(id,channelId,userId,actualFileName,savedFileName,size,type,messageId,createdAt) values(?,?,?,?,?,?,?,?,?)",["f-"+i,"chan-big",u,`p${i}.png`,`p${i}.png`,png.length,"image/png",m,Date.now()]);}
console.log(d.query("select count(*) c from MessageFileAttached").get());
