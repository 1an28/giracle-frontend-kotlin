import {Database} from "bun:sqlite"; import {mkdirSync} from "fs"; import {deflateSync} from "zlib";
const d=new Database("/root/backend-run/dev.db"); d.exec("PRAGMA busy_timeout=5000");
const cols=(t:string)=>d.query(`pragma table_info("${t}")`).all().map((x:any)=>x.name+(x.pk?"*":""));
for (const t of ["Message","MessageFileAttached","ChannelJoin","User","RoleLink","Channel"]) console.log(t,cols(t).join(","));
const admin=(d.query("select id from User where name='admin'").get() as any).id;
const N=100, now=Date.now();
const ch="chan-big"; d.run("insert or ignore into Channel(id,name,description,isArchived,createdUserId) values(?,?,?,0,?)",[ch,"賑やか","",admin]);
d.run("insert or ignore into ChannelJoin(userId,channelId,channelJoinedAt) values(?,?,?)",[admin,ch,now]);
for(let i=0;i<N;i++){const id="user-"+String(i).padStart(3,"0");
 d.run("insert or ignore into User(id,name,selfIntroduction,isBanned,isBot,isDeleted,createdAt) values(?,?,?,0,0,0,?)",[id,"人"+String(i).padStart(3,"0"),"",now-86400000*30+i*1000]);
 d.run("insert or ignore into RoleLink(roleId,userId,roleLinkedAt) values('MEMBER',?,?)",[id,now]);
 d.run("insert or ignore into ChannelJoin(userId,channelId,channelJoinedAt) values(?,?,?)",[id,ch,now]);}
const M=600; for(let i=0;i<M;i++){const u="user-"+String((i*37)%N%40).padStart(3,"0"); const id="m-"+String(i).padStart(4,"0");
 d.run("insert or ignore into Message(id,content,isSystemMessage,isEdited,userId,channelId,createdAt) values(?,?,0,0,?,?,?)",[id,"発言 "+i,u,ch,now-86400000+i*60000]);}
console.log(d.query("select count(*) c from Message").get());
