// Real DOM + CDP pointer/touch events, deterministic local API. Not H728/YouTube acceptance.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import {spawn} from 'node:child_process';
const out=path.resolve('.dev/experience-web-test');fs.mkdirSync(out,{recursive:true});
const requests=[],errors=[],receipts=new Map();
const items=Array.from({length:7},(_,i)=>({videoId:'video00000'+(i+1),queueItemId:'q'+(i+1),title:i===0?'<img src=x onerror=alert(1)> Серия 1':'Серия '+(i+1),durationSeconds:600,ready:i!==1&&i!==5,preparationStatus:i===1?'STORAGE_UNAVAILABLE':i===5?'WAITING':'READY',local:i===1||i===4}));
const groups=[{id:'g1',name:'Первый плейлист',source:'CUSTOM',videoIds:items.slice(0,3).map(v=>v.videoId),favorite:false},{id:'g2',name:'Второй плейлист',source:'VK_PLAYLIST',videoIds:[items[3].videoId],favorite:false}];
const state={queueVersion:10,currentIndex:0,items,groups,activeGroupId:'g1',status:'PAUSED',intent:'PAUSE',positionMs:42000,durationMs:600000,bufferedPositionMs:120000,seekable:true,playbackGeneration:1,displayReady:true,prepared:{enabled:true,paused:false,count:items.length,ready:5,limitBytes:10737418240,freeBytes:5000000000,reserveBytes:1073741824,additionalBytes:3926258176,usedBytes:10000,files:items.filter(v=>v.ready||v.local).map(v=>({...v,available:v.ready,bytes:2000})),entries:items.map((v,i)=>({...v,index:i+1,status:v.preparationStatus,bytes:v.ready?2000:0}))},programme:{queueVersion:10,looseVideoIds:items.slice(4).map(v=>v.videoId),groups,videos:items.map(v=>({videoId:v.videoId,status:'NOT_STARTED',positionMs:0,durationMs:600000,favorite:false,bookmarks:[]})),history:[],undo:{available:false},playNextVideoId:null,stopAfterCurrent:false,childScreen:{enabled:false,groupIds:[]}}};
const storage={storageVersion:1,selectedId:'internal',volumes:[{id:'internal',name:'Память приставки',mounted:true,writable:true,totalBytes:16000000000,freeBytes:5000000000,usedBytes:10000,limitBytes:10737418240},{id:'card',name:'microSD',mounted:true,writable:true,totalBytes:64000000000,freeBytes:60000000000,usedBytes:1000,limitBytes:53687091200,removable:true}],migration:{status:'IDLE'}};
const clip={previewId:'single-fixture',status:'COMPLETE',videoId:'video000099',title:'Новый <b>ролик</b>',durationSeconds:180,qualities:[{id:'q480',height:480,sizeBytes:10000000},{id:'q720',height:720,sizeBytes:null}]};
const playlist={previewId:'playlist-fixture',status:'COMPLETE',provider:'YOUTUBE',title:'Уроки',reportedCount:3,entries:[3,1,2].map((n,i)=>({index:i+1,videoId:'video00001'+n,title:'Урок '+n,durationSeconds:60,availability:'AVAILABLE',selectable:true}))};
let failNext=false,failPreparation=false,rejectFrame=false,lastUndo=null;
state.volumePercent=100;
const tvFeed=(key,name,language,ids)=>({key,name,language,origin:'IPTV_ORG',advertising:'UNKNOWN',favorite:false,
 streams:ids.map(id=>({id,label:id,url:'https://media.invalid/'+id+'.m3u8',approved:false,availability:'UNCHECKED'}))});
const tvCatalog={channels:[tvFeed('English@HD','English Kids','eng',['english-hd','english-sd']),
 tvFeed('Russian@SD','Русский детский','rus',['russian-sd'])],live:null,loadError:null};
function queueOnline(entry, remove=false) {
  const pending=state.programme.onlineQueue ||= [];
  const exists=e=>e.groupId===entry.groupId&&e.videoId===entry.videoId;
  if(remove)state.programme.onlineQueue=pending.filter(e=>!exists(e));
  else if(!pending.some(exists))pending.push(entry);
}
function response(res,result,status=200){res.writeHead(status,{'Content-Type':'application/json'});res.end(JSON.stringify(result));}
function changed(){state.queueVersion++;state.programme.queueVersion=state.queueVersion;state.programme.undo={available:true,id:'undo-'+state.queueVersion,label:'изменение программы'};}
function storeUndo(){lastUndo=structuredClone({groups:state.groups,looseVideoIds:state.programme.looseVideoIds});}
const server=http.createServer(async(req,res)=>{
 const pathname=new URL(req.url,'http://localhost').pathname;
 if(!pathname.startsWith('/api/')){const file=path.resolve('app/src/main/assets/web',pathname==='/'?'index.html':pathname.slice(1));if(!file.startsWith(path.resolve('app/src/main/assets/web')+path.sep))return res.writeHead(404).end();try{res.setHeader('Content-Type',file.endsWith('.js')?'text/javascript':file.endsWith('.css')?'text/css':'text/html');res.end(fs.readFileSync(file));}catch{res.writeHead(404).end();}return;}
 let raw='';for await(const part of req)raw+=part;const body=raw?JSON.parse(raw):{};
 if(req.headers.authorization!=='Bearer fixture-only')return response(res,{error:'UNAUTHORIZED'},401);
 if(req.method==='POST'){requests.push({path:pathname,body});if(receipts.has(body.idempotencyKey))return response(res,receipts.get(body.idempotencyKey));if(failNext){failNext=false;return response(res,{error:'VERSION_CONFLICT'},409);}}
 let result={};
 if(pathname==='/api/state')result=state;
 else if(pathname==='/api/storage'){if(req.method==='POST'){assert.equal(body.storageVersion,storage.storageVersion);storage.selectedId=body.storageId;storage.storageVersion++;}result=storage;}
 else if(pathname==='/api/local')result={files:[],jobs:[]};
 else if(pathname==='/api/devices')result={devices:[]};
 else if(pathname==='/api/collections')result={collections:[]};
 else if(pathname==='/api/iptv/catalog')result=tvCatalog;
 else if(pathname==='/api/iptv/play')result=tvCatalog;
 else if(pathname==='/api/iptv/approve-selected'){
  for(const spec of body.streams){
   const stream=tvCatalog.channels.find(c=>c.key===spec.channelKey).streams.find(s=>s.id===spec.streamId&&s.url===spec.url);
   assert(stream && !stream.approved);
   stream.approved=true;
  }
  result={approved:body.streams.length};
 }
 else if(pathname.startsWith('/api/thumbnails/'))return response(res,{error:'NOT_FOUND'},404);
 else if(pathname==='/api/programme'){
  assert.equal(body.queueVersion,state.queueVersion);storeUndo();const p=state.programme;
  if(body.action==='REORDER_LOOSE'){assert.deepEqual([...body.videoIds].sort(),[...p.looseVideoIds].sort());p.looseVideoIds=body.videoIds;}
  else if(body.action==='UPDATE_GROUP'){const group=p.groups.find(g=>g.id===body.groupId);for(const key of ['name','favorite','coverVideoId','coverImageId'])if(Object.hasOwn(body,key))group[key]=body[key];}
  else if(body.action==='MEMBERSHIP'){const target=p.groups.find(g=>g.id===body.toGroupId);if(target)target.videoIds=[...new Set([...target.videoIds,...body.videoIds])];if(body.mode==='MOVE'){if(body.fromGroupId){const from=p.groups.find(g=>g.id===body.fromGroupId);from.videoIds=from.videoIds.filter(id=>!body.videoIds.includes(id));}else p.looseVideoIds=p.looseVideoIds.filter(id=>!body.videoIds.includes(id));}}
  else if(body.action==='FAVORITE_VIDEO')p.videos.find(v=>v.videoId===body.videoId).favorite=body.value;
  else if(body.action==='PLAY_NEXT')p.playNextVideoId=body.videoId;
  else if(body.action==='STOP_AFTER_CURRENT')p.stopAfterCurrent=body.value;
  else if(body.action==='SET_REPEAT'){p.repeatMode=body.mode;p.repeatLimit=body.limit;p.repeatsLeft=body.limit;}
  else if(['QUEUE_ONLINE','REMOVE_ONLINE'].includes(body.action))queueOnline({videoId:body.videoId||null,groupId:body.groupId||null},body.action==='REMOVE_ONLINE');
  else if(body.action==='REORDER_ONLINE'){
   const entries=body.entries;
   const keys=list=>list.map(entry=>entry.videoId||entry.groupId).sort();
   assert.deepEqual(keys(entries),keys(p.onlineQueue));
   p.onlineQueue=entries;
   p.nextGroupId=entries[0].groupId;
   p.nextVideoId=entries[0].videoId||p.groups.find(group=>group.id===p.nextGroupId).videoIds[0];
   p.nextOnline=true;
  }
  else if(body.action==='CHILD_SCREEN')p.childScreen={enabled:body.enabled,groupIds:body.groupIds};
  else if(body.action==='BOOKMARK_ADD')p.videos.find(v=>v.videoId===body.videoId).bookmarks.push({id:'bm1',name:body.name,positionMs:body.positionMs});
  else if(body.action==='BOOKMARK_DELETE')p.videos.find(v=>v.videoId===body.videoId).bookmarks=[];
  else if(body.action==='UNDO'){assert.equal(body.undoId,p.undo.id);}
  else if(body.action==='CREATE_GROUP'){const group={id:'gnew',name:body.name,videoIds:body.videoIds,source:'CUSTOM'};state.groups.push(group);}
  changed();result=state;
 }
 else if(pathname==='/api/queue/group-order'){assert.equal(body.queueVersion,state.queueVersion);storeUndo();if(body.groupIds){state.groups=body.groupIds.map(id=>state.groups.find(g=>g.id===id));state.programme.groups=state.groups;}else state.groups.find(g=>g.id===body.groupId).videoIds=body.videoIds;changed();result=state;}
 else if(pathname==='/api/playback/volume'){
  assert(Number.isInteger(body.percent)&&body.percent>=0&&body.percent<=100);
  state.volumePercent=body.percent;
  result={volumePercent:state.volumePercent};
 }
 else if(pathname==='/api/queue/group-remove'){assert.equal(body.queueVersion,state.queueVersion);state.groups=state.groups.filter(g=>g.id!==body.groupId);state.programme.groups=state.groups;changed();result=state;}
 else if(pathname==='/api/queue/select'){
  assert.equal(body.queueVersion,state.queueVersion);
  state.currentIndex=state.items.findIndex(item=>item.queueItemId===body.queueItemId);
  state.activeGroupId=body.groupId;state.positionMs=body.positionMs;state.status='LOADING';state.intent='PLAY';
  state.programme.onlinePlaylist=body.onlinePlaylist===true;
  changed();result=state;
 }
 else if(pathname==='/api/prepared'){assert.equal(body.queueVersion,state.queueVersion);assert.equal(body.storageVersion,storage.storageVersion);assert(body.videoIds.length>0);result=state.prepared;}
 else if(pathname==='/api/video/preview')result={preview:{...clip,status:'LOADING'}};
 else if(pathname.startsWith('/api/video/preview/'))result={preview:clip};
 else if(pathname==='/api/video/cancel')result={preview:{...clip,status:'CANCELLED'}};
 else if(pathname==='/api/video/apply'){
  assert.equal(body.queueVersion,state.queueVersion);
  if(body.action==='QUEUE_ONLINE'||body.action==='PLAY_NEXT_ONLINE'){
   assert.equal(body.storageVersion,undefined);
   assert.equal(body.qualityId,undefined);
   if(!state.items.some(i=>i.videoId===clip.videoId))state.items.push({...clip,queueItemId:'new-online',local:false});
   if(body.action==='PLAY_NEXT_ONLINE'){
    state.programme.playNextVideoId=clip.videoId;state.programme.nextVideoId=clip.videoId;state.programme.nextGroupId=null;state.programme.nextOnline=true;
   }else queueOnline({videoId:clip.videoId,groupId:null});
   changed();result={videoId:clip.videoId,queueVersion:state.queueVersion,stage:body.action==='PLAY_NEXT_ONLINE'?'SCHEDULED_NEXT':'QUEUED_ONLINE'};
  }else{
   if(!['ADD','WATCH_ONLINE'].includes(body.action))assert.equal(body.storageVersion,storage.storageVersion);
   if(body.action!=='ADD')assert(['q480','q720'].includes(body.qualityId));
   result={videoId:clip.videoId,groupId:body.groupId||null,queueVersion:state.queueVersion,stage:failPreparation?'SAVED':['WATCH_SAVE','WATCH_ONLINE'].includes(body.action)?'PLAYING':body.action==='DOWNLOAD_LATER'?'PREPARING':'SAVED',...(failPreparation?{error:'NO_SPACE'}:{})};
  }
 }
 else if(pathname==='/api/playlists/preview')result={previewId:playlist.previewId};
 else if(pathname.startsWith('/api/playlists/preview/'))result=playlist;
 else if(pathname==='/api/playlists/cancel')result={...playlist,status:'CANCELLED'};
 else if(pathname==='/api/playlists/apply'){
  assert.equal(body.queueVersion,state.queueVersion);
  assert.equal(body.queueOnline,true);
  assert.deepEqual(body.orderedIndices,[2,3,1]);
  const group={id:'import-online',name:'Импортированная программа',videoIds:[items[3].videoId],source:'YOUTUBE_PLAYLIST'};
  state.groups.push(group);
  queueOnline({videoId:null,groupId:group.id});
  changed();result={...state,addition:{groupId:group.id,added:0,skipped:1}};
 }
 else if(pathname==='/api/device/open-launcher'){result={message:'Открываем штатный лаунчер.'};}
 else if(pathname==='/api/covers/frame'){if(rejectFrame)return response(res,{error:rejectFrame===503?'COVER_STORAGE_ERROR':'FRAME_UNAVAILABLE'},rejectFrame===503?503:409);result={coverImageId:'a'.repeat(64)};}
 else if(pathname.startsWith('/api/covers/'))result={image:'data:image/jpeg;base64,/9j/2Q=='};
 else return response(res,{error:'NOT_FOUND'},404);
 if(req.method==='POST'&&body.idempotencyKey)receipts.set(body.idempotencyKey,structuredClone(result));response(res,result);
});
await new Promise(r=>server.listen(0,'127.0.0.1',r));
const port=server.address().port,profile=fs.mkdtempSync(path.join(out,'chrome-'));
const chrome=spawn(process.env.CHROME||'/usr/bin/google-chrome',['--headless=new','--no-first-run','--no-default-browser-check','--proxy-server=direct://','--remote-debugging-port=0','--user-data-dir='+profile,'about:blank'],{stdio:['ignore','ignore',fs.openSync(path.join(out,'chrome.log'),'a')]});
const sleep=ms=>new Promise(r=>setTimeout(r,ms));let ws;
try{
 let cdpPort;for(let i=0;i<50;i++){try{cdpPort=Number(fs.readFileSync(path.join(profile,'DevToolsActivePort'),'utf8').split('\n')[0]);break;}catch{}await sleep(100);}assert(cdpPort);
 const tabs=await(await fetch('http://127.0.0.1:'+cdpPort+'/json')).json();ws=new WebSocket(tabs.find(t=>t.type==='page').webSocketDebuggerUrl);await new Promise((r,j)=>{ws.onopen=r;ws.onerror=j;});let seq=0;const calls=new Map();ws.onmessage=e=>{const m=JSON.parse(e.data);if(m.id){const c=calls.get(m.id);calls.delete(m.id);m.error?c.reject(m.error):c.resolve(m.result);}else if(m.method==='Runtime.exceptionThrown')errors.push(m.params.exceptionDetails.exception?.description||m.params.exceptionDetails.text);};
 const send=(method,params={})=>new Promise((resolve,reject)=>{const id=++seq;calls.set(id,{resolve,reject});ws.send(JSON.stringify({id,method,params}));});
 const ev=async expression=>{const r=await send('Runtime.evaluate',{expression,returnByValue:true,awaitPromise:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value;};
 const wait=async expression=>{for(let i=0;i<80;i++){if(await ev(expression))return;await sleep(100);}throw Error('Timed out: '+expression+'; JS: '+errors.join('; ')+'; dialog: '+await ev('document.getElementById("experienceDialog")?.innerText'));};
 const click=async selector=>{assert(await ev(`!!document.querySelector(${JSON.stringify(selector)})`),'Missing '+selector);await ev(`document.querySelector(${JSON.stringify(selector)}).click()`);};
 const screenshot=async name=>{const shot=await send('Page.captureScreenshot',{format:'png'});fs.writeFileSync(path.join(out,name+'.png'),Buffer.from(shot.data,'base64'));};
 await send('Runtime.enable');await send('Page.enable');await send('Emulation.setDeviceMetricsOverride',{width:1280,height:1000,deviceScaleFactor:1,mobile:false});await send('Page.addScriptToEvaluateOnNewDocument',{source:'localStorage.setItem("parentcast.device.v1",JSON.stringify({deviceId:"fixture",token:"fixture-only"}));window.confirm=()=>true;'});await send('Page.navigate',{url:'http://127.0.0.1:'+port+'/'});await wait('typeof state!=="undefined"&&!!state?.programme&&document.querySelectorAll(".library-card").length===3');
 assert.equal(await ev('familyPage'),'remote');
 for(const [width,height] of [[320,640],[390,844],[430,932]]){
  await send('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor:1,mobile:true});
  assert.deepEqual(await ev(`(() => {
   const nav = document.querySelector('.app-nav').getBoundingClientRect();
   const player = document.querySelector('.now-bar').getBoundingClientRect();
   const usable = id => {
    const target = byId(id), rect = target.getBoundingClientRect();
    const hit = document.elementFromPoint(rect.x + rect.width/2, rect.y + rect.height/2);
    return rect.height >= 44 && rect.top >= 0 && rect.bottom <= player.top && target.contains(hit);
   };
   return {pause:usable('resumePlayback'), next:usable('remoteNext'), volume:usable('playbackVolume'),
    nextTitle:byId('nextVideoTitle').getBoundingClientRect().bottom <= player.top, bars:nav.top >= player.bottom};
  })()`),{pause:true,next:true,volume:true,nextTitle:true,bars:true},`Controls must fit and be tappable at ${width}×${height}`);
 }
 await screenshot('mobile-quick-remote');
 await send('Emulation.setDeviceMetricsOverride',{width:1280,height:1000,deviceScaleFactor:1,mobile:false});
 await ev('showFamilyPage("remote");document.getElementById("openStockLauncher").click();document.getElementById("openStockLauncher").click()');
 await wait('document.getElementById("launcherMessage").textContent==="Открываем штатный лаунчер."');
 assert.equal(requests.filter(r=>r.path==='/api/device/open-launcher').length,1);
 // Live error codes have actionable messages matching the actual recovery route.
 assert.equal(await ev('experienceError(Error("PREVIEW_TIMEOUT"))'),'Источник не ответил вовремя. Проверьте интернет на приставке и повторите предпросмотр.');
 assert.equal(await ev('experienceError(Error("PLAY_NEXT_IN_PROGRESS"))'),'Дождитесь окончания ролика, поставленного следующим, затем выберите новый.');
 assert.equal(await ev('experienceError(Error("FRAME_UNAVAILABLE"))'),'Не удалось получить кадр. Выберите другую позицию или загрузите свою картинку.');
 for(const code of ['COVER_STORAGE_ERROR','COVER_STORAGE_FULL','COVER_TOO_LARGE','COVER_INCOMPLETE','UNSUPPORTED_IMAGE','COVER_NOT_FOUND'])assert.notEqual(await ev('experienceError(Error('+JSON.stringify(code)+'))'),code);
 assert.match(await ev('experienceError(Error("RANGE_UNSUPPORTED"))'),/Добавьте видео без загрузки, затем используйте полную подготовку плейлиста/);
 assert.doesNotMatch(await ev('experienceError(Error("RANGE_UNSUPPORTED"))'),/Скачать для просмотра позже/);
 assert.match(await ev('experienceError(Error("REPRESENTATION_CHANGED"))'),/явно удалите незавершённый файл этого ролика/);
 // Favorite shortcuts are a separate strip; persisted/displayed programme order is untouched.
 assert.deepEqual(await ev('(()=>{const original=state.programme.groups.map(g=>g.id);state.programme.groups[1].favorite=true;programmeViewKey=null;renderQueue();const names=[...document.querySelectorAll(".favorite-links button")].map(b=>b.textContent);const order=[...document.querySelectorAll(".library-card")].map(b=>b.dataset.openGroup);document.querySelector(".favorite-links button").click();const opened=libraryGroupId;state.programme.groups[1].favorite=false;libraryGroupId=null;programmeViewKey=null;renderQueue();return {names,order,opened,persisted:state.programme.groups.map(g=>g.id)}})()'),{names:['★ Второй плейлист'],order:['g1','g2','ungrouped'],opened:'g2',persisted:['g1','g2']});
 // Explicit stream capability permits resume while partial data never becomes offline READY.
 assert.deepEqual(await ev('(()=>{const item=state.items[5];item.canStream=true;state.currentIndex=5;state.streaming={current:{videoId:item.videoId,mode:"STREAM_SAVE",canStream:true,height:720,quality:"a".repeat(64),downloadedBytes:1024,totalBytes:4096,percent:25}};renderState();const result={ready:videoReady(item),canPlay:videoCanWatch(item),disabled:document.getElementById("nowToggle").disabled,text:document.getElementById("streamingProgressText").textContent};state.currentIndex=0;delete item.canStream;delete state.streaming;renderState();return result})()'),{ready:false,canPlay:true,disabled:false,text:'Сохранение видео · 720p · 25% данных · 0.0 МиБ / 0.0 МиБ'});
 // During an in-flight one-shot, the authoritative return item/group overrides the global tail.
 assert.deepEqual(await ev('(()=>{const old={currentIndex:state.currentIndex,activeGroupId:state.activeGroupId};state.currentIndex=3;state.activeGroupId=null;Object.assign(state.programme,{playNextVideoId:null,nextVideoId:state.items[1].videoId,nextGroupId:"g1"});renderState();const returning={id:nextProgrammeItem()?.videoId,title:document.getElementById("nextVideoTitle").textContent,meta:document.getElementById("nextVideoMeta").textContent,strip:document.getElementById("nowNext").textContent};state.programme.nextVideoId=null;state.programme.nextGroupId=null;renderState();const ended={id:nextProgrammeItem(),title:document.getElementById("nextVideoTitle").textContent};delete state.programme.nextVideoId;delete state.programme.nextGroupId;const legacy=nextProgrammeItem()?.videoId;Object.assign(state,old);renderState();return {returning,ended,legacy}})()'),{returning:{id:items[1].videoId,title:items[1].title,meta:'Первый плейлист · 10:00 · Ещё не скачано',strip:'Далее: '+items[1].title},ended:{id:null,title:'В конце программы — остановка'},legacy:items[4].videoId});
 // Stream aggregate progress is distinct from player buffering and from a completed local file.
 assert.deepEqual(await ev('(()=>{const item=state.items[0],old={intent:state.intent,localPlayback:state.localPlayback,paused:state.prepared.paused};state.streaming={current:{videoId:item.videoId,height:720,percent:100}};state.intent="STOP";state.localPlayback=true;renderExperience();const saved=document.getElementById("streamingProgressText").textContent;state.streaming.current.percent=25;state.intent="PLAY";state.localPlayback=false;renderExperience();const playing=document.getElementById("streamingProgressText").textContent;state.intent="PAUSE";state.prepared.paused=true;renderExperience();const paused=document.getElementById("streamingProgressText").textContent;Object.assign(state,{intent:old.intent,localPlayback:old.localPlayback});state.prepared.paused=old.paused;delete state.streaming;renderState();return {saved,playing,paused}})()'),{saved:'Сохранено для офлайн-просмотра · 720p · 100% данных',playing:'Просмотр с сохранением · 720p · 25% данных',paused:'Сохранение на паузе · 720p · 25% данных'});
 // Playlist-card ordering uses the same editor and an explicit exact permutation.
 await ev('openGroupOrder();moveEditor("g2",0)');await click('#experienceOrderSave');await wait('!document.getElementById("experienceDialog").open');assert.deepEqual(requests.filter(r=>r.path==='/api/queue/group-order').at(-1).body.groupIds,['g2','g1']);await ev('openGroupOrder();moveEditor("g1",0)');await click('#experienceOrderSave');await wait('!document.getElementById("experienceDialog").open');
 // Loose editor never uses the global tail. Ready sort honors missing SD, even local/file-catalog entries.
 await click('[data-open-group="ungrouped"]');await click('#editQueueOrder');assert.deepEqual(await ev('programmeEditor.ids'),items.slice(4).map(v=>v.videoId));await ev('sortExperienceOrder("ready")');assert.deepEqual(await ev('programmeEditor.ids'),[items[4].videoId,items[6].videoId,items[5].videoId]);assert.equal(requests.filter(r=>r.path==='/api/programme').length,0);await click('#experienceOrderSave');await wait('!document.getElementById("experienceDialog").open');assert.deepEqual(requests.find(r=>r.body.action==='REORDER_LOOSE').body.videoIds,[items[4].videoId,items[6].videoId,items[5].videoId]);
 await click('#libraryBack');await click('[data-open-group="g1"]');await click('[data-group-action="edit"]');await ev('sortExperienceOrder("ready")');assert.deepEqual(await ev('programmeEditor.ids'),[items[0].videoId,items[2].videoId,items[1].videoId]);await ev('undoEditor()');
 // Keyboard, explicit cancel, stale version guard.
 await ev('document.querySelector(".order-handle").focus()');await send('Input.dispatchKeyEvent',{type:'keyDown',key:'End',code:'End',windowsVirtualKeyCode:35});await send('Input.dispatchKeyEvent',{type:'keyUp',key:'End',code:'End',windowsVirtualKeyCode:35});assert.deepEqual(await ev('programmeEditor.ids'),[items[1].videoId,items[2].videoId,items[0].videoId]);await ev('undoEditor()');assert.deepEqual(await ev('programmeEditor.ids'),items.slice(0,3).map(v=>v.videoId));
 const before=requests.length;changed();await ev('refreshState()');await wait('state.queueVersion==='+state.queueVersion);assert.equal(await ev('document.getElementById("experienceOrderSave").disabled'),true);await click('#experienceOrderSave');assert.equal(requests.length,before);await ev('document.getElementById("experienceDialog").close();refreshState()');await wait('state.queueVersion==='+state.queueVersion);await click('[data-group-action="edit"]');
 // Real mouse pointer path via CDP. No synthetic dispatchEvent for reorder.
 const rects=await ev('[...document.querySelectorAll(".order-row")].map(row=>{const r=row.getBoundingClientRect(),h=row.querySelector(".order-handle").getBoundingClientRect();return {x:h.x+h.width/2,y:r.y+r.height/2}})');await send('Input.dispatchMouseEvent',{type:'mousePressed',x:rects[0].x,y:rects[0].y,button:'left',clickCount:1});await send('Input.dispatchMouseEvent',{type:'mouseMoved',x:rects[2].x,y:rects[2].y,button:'left',buttons:1});await send('Input.dispatchMouseEvent',{type:'mouseReleased',x:rects[2].x,y:rects[2].y,button:'left',clickCount:1});assert.equal(await ev('programmeEditor.ids.at(-1)'),items[0].videoId);await screenshot('desktop-order');await click('#experienceOrderSave');await wait('!document.getElementById("experienceDialog").open');
 // Logical undo request targets exact operation ID and version.
 await click('#programmeUndo');await wait('!experienceBusy');assert.equal(requests.filter(r=>r.body.action==='UNDO').length,1);
 // Real touch pointer reorder on narrow mobile. Also verify cancellation restores the draft.
 await send('Emulation.setDeviceMetricsOverride',{width:320,height:760,deviceScaleFactor:1,mobile:true});await send('Emulation.setTouchEmulationEnabled',{enabled:true,maxTouchPoints:1});await click('[data-group-action="edit"]');const original=await ev('programmeEditor.ids.slice()');let touches=await ev('[...document.querySelectorAll(".order-row")].map(row=>{const r=row.getBoundingClientRect(),h=row.querySelector(".order-handle").getBoundingClientRect();return {x:h.x+h.width/2,y:r.y+r.height/2}})');await send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[touches[0]]});await send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[touches[1]]});await send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});assert.notDeepEqual(await ev('programmeEditor.ids'),original,'Touch must reorder by pointer handle');assert.equal(await ev('document.documentElement.scrollWidth'),320);await screenshot('mobile-order');
 touches=await ev('[...document.querySelectorAll(".order-row")].map(row=>{const r=row.getBoundingClientRect(),h=row.querySelector(".order-handle").getBoundingClientRect();return {x:h.x+h.width/2,y:r.y+r.height/2}})');const beforeCancel=await ev('programmeEditor.ids.slice()');await send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[touches[0]]});await send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[touches[1]]});await send('Input.dispatchTouchEvent',{type:'touchCancel',touchPoints:[]});assert.deepEqual(await ev('programmeEditor.ids'),beforeCancel);await ev('document.getElementById("experienceDialog").close()');
 // Context menu selection, COPY leaves original list, selected preparation uses only selected IDs.
 await ev('document.querySelector(".selection-toolbar>button").click()');await ev('document.querySelector(".programme-select input").click()');const chosen=await ev('[...selectedProgrammeVideos]');await ev('membershipDialog()');await ev('document.querySelector("#experienceDialog select").value="g2";document.querySelector("#experienceDialog select").dispatchEvent(new Event("change"))');await ev('document.querySelectorAll("#experienceDialog .dialog-footer button")[1].click()');await wait('!document.getElementById("experienceDialog").open');assert(requests.some(r=>r.body.action==='MEMBERSHIP'&&r.body.mode==='COPY'&&r.body.toGroupId==='g2'));
 await ev('selectedProgrammeVideos.add(state.groups[0].videoIds[0]);selectionVersion=state.queueVersion;downloadSelected()');await wait('document.getElementById("experienceDialog").open');await ev('document.querySelector("#experienceDialog .dialog-footer button").click()');await wait('!document.getElementById("experienceDialog").open');assert(requests.some(r=>r.path==='/api/prepared'&&r.body.videoIds.length===1));
 // Explicit next, stop-after-current, bookmarks, child exact allow-list, cover frame binding.
 await ev('programmeCommand("PLAY_NEXT",{videoId:state.items[3].videoId})');assert.equal(await ev('document.getElementById("nextVideoTitle").textContent'),items[3].title);await ev('programmeCommand("STOP_AFTER_CURRENT",{value:true})');assert.match(await ev('document.getElementById("nextVideoTitle").textContent'),/Остановка/);await ev('bookmarkDialog(state.items[0].videoId)');await ev('document.querySelector("#experienceDialog input").value="Любимый момент";document.querySelector("#experienceDialog .dialog-footer button").click()');await wait('!!programmeVideo(state.items[0].videoId).bookmarks.length');await ev('document.getElementById("experienceDialog").close()');
 await ev('showFamilyPage("settings");document.getElementById("childScreenEnabled").click();document.querySelector("#childAllowedGroups input").click();saveChildSettings()');assert.deepEqual(state.programme.childScreen,{enabled:true,groupIds:['g1']});
 await ev('coverDialog("g1")');await ev('document.querySelector("#experienceDialog select").value=state.items[0].videoId;document.querySelectorAll("#experienceDialog .dialog-footer button")[1].click()');await wait('!document.getElementById("experienceDialog").open');assert.equal(state.groups.find(g=>g.id==='g1').coverImageId,'a'.repeat(64));
 // A 409 never retries with a silently updated version.
 failNext=true;await ev('editGroup("g1");document.querySelector("#experienceDialog input").value="Конфликт";document.querySelector("#experienceDialog .dialog-footer button").click()');await wait('document.querySelector("#experienceDialog>.message").textContent.includes("Программа изменилась")');assert.notEqual(state.groups.find(g=>g.id==='g1').name,'Конфликт');await ev('document.getElementById("experienceDialog").close()');
 // Single metadata preview does not mutate or play. Only reported quality is offered.
 await ev('showFamilyPage("add");document.getElementById("playlistUrl").value="https://youtu.be/video000099"');await click('#playlistPreviewButton');await wait('videoPreview?.status==="COMPLETE"');assert.deepEqual(await ev('[...document.getElementById("singlePreviewQuality").options].map(o=>o.textContent)'),['480p · около 9.5 МиБ','720p · размер неизвестен']);assert.equal(requests.filter(r=>r.path==='/api/video/apply').length,0);assert.equal(await ev('document.querySelectorAll("#singlePreviewTitle b").length'),0);assert.deepEqual(await ev('(()=>{const original=videoPreview;videoPreview={...videoPreview,videoId:state.items[0].videoId};renderVideoPreview();const result={qualityDisabled:document.getElementById("singlePreviewQuality").disabled,qualityHidden:document.getElementById("singlePreviewQuality").closest("label").hidden,hint:document.getElementById("singleSavedFileHint").textContent,qualityId:document.getElementById("singlePreviewQuality").value};videoPreview=original;renderVideoPreview();return result})()'),{qualityDisabled:false,qualityHidden:false,hint:'Уже скачано. В режиме «Смотреть и сохранять» используется готовый файл; «Смотреть онлайн» откроет поток выбранного качества. Файл останется на приставке.',qualityId:'q480'});await ev('document.getElementById("singlePreviewBody").scrollIntoView({block:"start"})');await screenshot('mobile-single-preview');await ev('document.getElementById("singleWatchSave").click();document.getElementById("singleWatchSave").click()');await wait('familyPage==="remote"&&!videoPreviewBusy');assert.equal(requests.filter(r=>r.path==='/api/video/apply').length,1,'Double click must send one explicit watch command');
 // Saving a choice without downloading must not require a writable card or start playback.
 await ev('showFamilyPage("add");document.getElementById("playlistUrl").value="https://youtu.be/video000099"');await click('#playlistPreviewButton');await wait('videoPreview?.status==="COMPLETE"&&document.getElementById("singlePreviewQuality").options.length===2');await ev('storageState.volumes.forEach(v=>v.mounted=false)');await click('#singleAddOnly');await wait('familyPage==="library"&&!videoPreviewBusy');const saved=requests.filter(r=>r.path==='/api/video/apply').at(-1);assert.equal(saved.body.action,'ADD');assert.equal(saved.body.storageId,undefined);await ev('refreshStorage()');
 // Online playback works without a writable card, never selects storage and suppresses double taps.
 await ev('showFamilyPage("add");document.getElementById("playlistUrl").value="https://youtu.be/video000099"');await click('#playlistPreviewButton');await wait('videoPreview?.status==="COMPLETE"');await ev('storageState.volumes.forEach(v=>v.mounted=false)');const storageWrites=requests.filter(r=>r.path==='/api/storage'&&r.body?.action==='SELECT').length;
 await ev('document.getElementById("singleWatchOnline").click();document.getElementById("singleWatchOnline").click()');await wait('familyPage==="remote"&&!videoPreviewBusy');const onlineApplies=requests.filter(r=>r.path==='/api/video/apply'&&r.body.action==='WATCH_ONLINE');assert.equal(onlineApplies.length,1);assert.equal(onlineApplies[0].body.storageId,undefined);assert.equal(onlineApplies[0].body.storageVersion,undefined);assert.equal(requests.filter(r=>r.path==='/api/storage'&&r.body?.action==='SELECT').length,storageWrites);
 await ev('state.streaming={current:{mode:"ONLINE",height:720}};renderExperience()');assert.match(await ev('document.getElementById("streamingProgressText").textContent'),/Онлайн.*без сохранения/);assert.doesNotMatch(await ev('document.getElementById("streamingProgressText").textContent'),/% данных/);assert.equal(await ev('videoCanWatch({online:true,ready:false,preparationStatus:"STORAGE_UNAVAILABLE"})'),true);await ev('refreshStorage()');
 // Partial success is honest and retry reuses the exact accepted payload.
 failPreparation=true;await ev('showFamilyPage("add");document.getElementById("playlistUrl").value="https://youtu.be/video000099"');await click('#playlistPreviewButton');await wait('videoPreview?.status==="COMPLETE"');await click('#singleDownloadLater');await wait('!videoPreviewBusy&&!document.getElementById("singleApplyRetry").hidden');assert.match(await ev('document.getElementById("singlePreviewMessage").textContent'),/добавлено.*не завершилось/);await click('#singleApplyRetry');await wait('!videoPreviewBusy');const lastApplies=requests.filter(r=>r.path==='/api/video/apply').slice(-2);assert.deepEqual(lastApplies[0].body,lastApplies[1].body);failPreparation=false;
 await click('#singleVideoBack');await ev('document.getElementById("playlistUrl").value="https://youtube.com/playlist?list=PLfixture"');await click('#playlistPreviewButton');await wait('preview?.status==="COMPLETE"');await click('#playlistSelectAllButton');await click('#importOrderEditor');await ev('sortExperienceOrder("episode")');assert.deepEqual(await ev('programmeEditor.ids'),[2,3,1]);await click('#experienceOrderSave');assert.deepEqual(await ev('selectedPayload().orderedIndices'),[2,3,1]);assert.equal(requests.filter(r=>r.path==='/api/playlists/apply').length,0,'Editing import never applies it');
 await send('Emulation.setEmulatedMedia',{features:[{name:'prefers-color-scheme',value:'dark'},{name:'prefers-reduced-motion',value:'reduce'}]});await ev('showFamilyPage("library");libraryGroupId="g1";programmeViewKey=null;renderQueue()');await ev('document.getElementById("queue").scrollIntoView({block:"start"})');await screenshot('mobile-library-dark');assert.equal(await ev('document.documentElement.scrollWidth'),320);// Long list auto-scroll and fixed Save/Cancel are exercised with real touch.
 for(let i=20;i<70;i++){const item={videoId:'video0000'+String(i).padStart(2,'0'),queueItemId:'long'+i,title:'Длинная программа · серия '+i,durationSeconds:600,ready:true,preparationStatus:'READY'};state.items.push(item);state.groups[0].videoIds.push(item.videoId);}changed();await ev('refreshState()');await wait('state.items.length===57');await ev('openProgrammeEditor("g1");document.querySelector("#experienceDialog .dialog-body").scrollTop=260');
 const area=await ev('(()=>{const body=document.querySelector("#experienceDialog .dialog-body"),r=body.getBoundingClientRect(),handle=[...document.querySelectorAll(".order-handle")].find(h=>{const t=h.getBoundingClientRect();return t.y>r.top+10&&t.bottom<r.bottom-60}).getBoundingClientRect();return {x:handle.x+handle.width/2,y:handle.y+handle.height/2,bottom:r.bottom-12,scroll:body.scrollTop}})()');await send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[{x:area.x,y:area.y}]});await send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[{x:area.x,y:area.bottom}]});await sleep(300);assert(await ev('document.querySelector("#experienceDialog .dialog-body").scrollTop')>area.scroll,'Touch dragging near edge must auto-scroll');assert(await ev('document.getElementById("experienceOrderSave").getBoundingClientRect().bottom<=innerHeight'));await send('Input.dispatchTouchEvent',{type:'touchCancel',touchPoints:[]});await ev('document.getElementById("experienceDialog").close()');
 // Exercise the actual hardware harness against this local fixture: a native-frame
 // rejection must be reported promptly and permit only its own exact temporary cleanup.
 rejectFrame=true;const tokenFile=path.join(out,'harness-fixture-device.json');fs.writeFileSync(tokenFile,JSON.stringify({deviceId:'fixture',token:'fixture-only'}),{mode:0o600});
 const groupIdsBefore=state.groups.map(g=>g.id),harnessStarted=Date.now();
 const harness=spawn(process.execPath,['tools/experience_hardware_browser.mjs'],{env:{...process.env,PARENTCAST_URL:'http://127.0.0.1:'+port,PARENTCAST_DEVICE_FILE:tokenFile,EXPERIENCE_BROWSER_OUT:path.join(out,'harness')},stdio:['ignore','pipe','pipe']});let harnessOutput='';harness.stdout.on('data',chunk=>harnessOutput+=chunk);harness.stderr.on('data',chunk=>harnessOutput+=chunk);const harnessCode=await new Promise(resolve=>harness.on('exit',resolve));
 assert.equal(harnessCode,1,harnessOutput);assert.match(harnessOutput,/HTTP 409 FRAME_UNAVAILABLE/,harnessOutput);assert.match(harnessOutput,/Own temporary changes safely removed after failure/,harnessOutput);assert(Date.now()-harnessStarted<20000,'Definitive frame rejection must not wait 45 seconds');assert.deepEqual(state.groups.map(g=>g.id),groupIdsBefore);
 rejectFrame=503;const uncertainStarted=Date.now();const uncertainHarness=spawn(process.execPath,['tools/experience_hardware_browser.mjs'],{env:{...process.env,PARENTCAST_URL:'http://127.0.0.1:'+port,PARENTCAST_DEVICE_FILE:tokenFile,EXPERIENCE_BROWSER_OUT:path.join(out,'harness-uncertain')},stdio:['ignore','pipe','pipe']});let uncertainOutput='';uncertainHarness.stdout.on('data',chunk=>uncertainOutput+=chunk);uncertainHarness.stderr.on('data',chunk=>uncertainOutput+=chunk);assert.equal(await new Promise(resolve=>uncertainHarness.on('exit',resolve)),1);assert.match(uncertainOutput,/HTTP 503 COVER_STORAGE_ERROR/);assert.match(uncertainOutput,/Automatic cleanup skipped/);assert(Date.now()-uncertainStarted<20000,'A server failure must be reported without the 45-second wait');assert.equal(state.groups.length,groupIdsBefore.length+1,'Uncertain server failure must not enable cleanup');state.groups=state.groups.filter(g=>groupIdsBefore.includes(g.id));state.programme.groups=state.groups;changed();rejectFrame=false;
 assert.equal(requests.filter(r=>r.path==='/api/playback'||r.path==='/api/queue/select').length,0,'Editing the library must not start playback');
 items[3].ready=false;items[3].preparationStatus='STORAGE_UNAVAILABLE';changed();
 await ev('refreshState()');await wait('state.queueVersion==='+state.queueVersion);
 await ev('showFamilyPage("library");libraryGroupId=null;programmeViewKey=null;renderQueue()');
 await click('[data-open-group="g2"]');
 assert.equal(await ev('document.querySelector(\'[data-group-action="play"]\').disabled'),true);
 assert.equal(await ev('document.querySelector(\'[data-group-action="play-online"]\').disabled'),false);
 await click('[data-group-action="play-online"]');
 await wait('state.programme.onlinePlaylist===true');
 const playlistStart=requests.filter(r=>r.path==='/api/queue/select');
 assert.equal(playlistStart.length,1);assert.equal(playlistStart[0].body.queueItemId,items[3].queueItemId);
 assert.equal(playlistStart[0].body.groupId,'g2');assert.equal(playlistStart[0].body.onlinePlaylist,true);
 await ev('showFamilyPage("remote");const repeatTestSelect=document.getElementById("repeatMode");repeatTestSelect.value="PLAYLIST";repeatTestSelect.dispatchEvent(new Event("change"))');
 await wait('state.programme.repeatMode==="PLAYLIST"');
 assert.match(await ev('document.getElementById("queueSummary").textContent'),/Онлайн.*Повтор плейлиста/);
 const beforeOnlineQueue=[state.currentIndex,state.status,state.intent,state.playbackGeneration];
 await ev('showFamilyPage("library");libraryGroupId="g2";programmeViewKey=null;renderQueue()');
 await click('[data-group-action="queue-online"]');
 await wait('state.programme.onlineQueue?.some(e=>e.groupId==="g2")');
 await ev('showFamilyPage("remote")');
 assert.match(await ev('document.getElementById("onlineQueueItems").textContent'),/Второй плейлист/);
 await click('#onlineQueueItems button');
 await wait('state.programme.onlineQueue.length===0');
 await ev('showFamilyPage("add");document.getElementById("playlistUrl").value="https://youtu.be/video000099"');
 await click('#playlistPreviewButton');await wait('videoPreview?.status==="COMPLETE"');
 await click('#singleOptions summary');
 await click('#singleQueueOnline');await wait('familyPage==="remote"&&!videoPreviewBusy');
 assert.equal(state.programme.onlineQueue[0].videoId,clip.videoId);
 await ev('showFamilyPage("add");document.getElementById("playlistUrl").value="https://youtube.com/playlist?list=PLfixture"');
 await click('#playlistPreviewButton');await wait('preview?.status==="COMPLETE"');
 await click('#playlistSelectAllButton');
 await ev('byId("playlistOrderMode").value="episode";byId("playlistOrderMode").dispatchEvent(new Event("change"))');
 await click('#importReviewButton');await click('#playlistQueueOnline');
 await wait('familyPage==="remote"&&state.programme.onlineQueue.length===2');
 assert.deepEqual(state.programme.onlineQueue,[{videoId:clip.videoId,groupId:null},{videoId:null,groupId:'import-online'}]);
 assert.deepEqual([state.currentIndex,state.status,state.intent,state.playbackGeneration],beforeOnlineQueue);
 state.status='PLAYING';state.positionMs=12300;state.programme.stopAfterCurrent=false;state.programme.playNextVideoId=null;
 await ev('refreshState()');await wait('state.status==="PLAYING"');
 const playingBeforeOrder=[state.currentIndex,state.positionMs,state.intent,state.status,state.playbackGeneration];
 const beforeDrag=structuredClone(state.programme.onlineQueue);
 const orderCoordinates=()=>ev('[...document.querySelectorAll("#experienceOrderList .order-row")].map(row=>{const r=row.querySelector(".order-handle").getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})');
 await send('Emulation.setTouchEmulationEnabled',{enabled:false});
 await send('Emulation.setDeviceMetricsOverride',{width:1280,height:1000,deviceScaleFactor:1,mobile:false});
 await click('#editOnlineQueueOrder');
 assert.match(await ev('document.getElementById("experienceOrderList").textContent'),/Плейлист/);
 const [mouseStart,mouseEnd]=await orderCoordinates();
 await send('Input.dispatchMouseEvent',{type:'mousePressed',...mouseStart,button:'left',clickCount:1});
 await send('Input.dispatchMouseEvent',{type:'mouseMoved',...mouseEnd,button:'left',buttons:1});
 await send('Input.dispatchMouseEvent',{type:'mouseReleased',...mouseEnd,button:'left',clickCount:1});
 assert.deepEqual(await ev('programmeEditor.ids'),['import-online',clip.videoId]);
 assert.deepEqual(state.programme.onlineQueue,beforeDrag);
 await click('#experienceOrderSave');await wait('!document.getElementById("experienceDialog").open');
 assert.deepEqual(state.programme.onlineQueue,beforeDrag.slice().reverse());
 await wait('state.programme.nextGroupId==="import-online"');
 assert.match(await ev('byId("nextVideoMeta").textContent'),/Импортированная программа.*Онлайн/);

 await send('Emulation.setDeviceMetricsOverride',{width:320,height:760,deviceScaleFactor:1,mobile:true});
 await send('Emulation.setTouchEmulationEnabled',{enabled:true,maxTouchPoints:1});
 await click('#editOnlineQueueOrder');
 const [touchFrom,touchTo]=await orderCoordinates();
 await send('Input.dispatchTouchEvent',{type:'touchStart',touchPoints:[touchFrom]});
 await send('Input.dispatchTouchEvent',{type:'touchMove',touchPoints:[touchTo]});
 await send('Input.dispatchTouchEvent',{type:'touchEnd',touchPoints:[]});
 assert.deepEqual(await ev('programmeEditor.ids'),[clip.videoId,'import-online']);
 assert.equal(await ev('document.documentElement.scrollWidth'),320);
 await click('#experienceOrderSave');await wait('!document.getElementById("experienceDialog").open');
 assert.deepEqual(state.programme.onlineQueue,beforeDrag);
 assert.deepEqual([state.currentIndex,state.positionMs,state.intent,state.status,state.playbackGeneration],playingBeforeOrder);
 assert.equal(requests.filter(r=>r.body.action==='REORDER_ONLINE').length,2);
 assert.equal(requests.filter(r=>r.path==='/api/queue/select').length,1);

 await click('#editOnlineQueueOrder');await ev('moveEditor("import-online",0)');
 state.programme.onlineQueue.shift();changed();
 await ev('refreshState()');await wait('state.queueVersion==='+state.queueVersion);
 assert.equal(await ev('byId("experienceOrderSave").disabled'),true);
 await click('#experienceOrderSave');
 assert.equal(requests.filter(r=>r.body.action==='REORDER_ONLINE').length,2);
 await ev('byId("experienceDialog").close()');
 await ev('showFamilyPage("remote");const limitTest=byId("repeatLimit");limitTest.value="3";limitTest.dispatchEvent(new Event("change"))');
 await wait('state.programme.repeatLimit===3');
 assert.equal(await ev('byId("repeatRemaining").textContent'),'Осталось повторов 3');
 await ev('const volumeTest=byId("playbackVolume");volumeTest.value="37";volumeTest.dispatchEvent(new Event("change"))');
 await wait('state.volumePercent===37&&!byId("playbackVolume").disabled');
 assert.equal(await ev('byId("playbackVolumeValue").textContent'),'37%');
 assert.equal(await ev('byId("resumePlayback").dataset.playback'),'PAUSE_RESUME');
 assert.deepEqual([state.currentIndex,state.positionMs,state.intent,state.status,state.playbackGeneration],playingBeforeOrder);
 await ev('showFamilyPage("add");byId("playlistUrl").value="https://youtu.be/video000099"');
 await ev('byId("playlistUrl").dispatchEvent(new KeyboardEvent("keydown",{key:"Enter",bubbles:true,cancelable:true}))');
 await wait('videoPreview?.status==="COMPLETE"&&!byId("singlePlayNext").disabled');
 assert.deepEqual(await ev('[...document.querySelectorAll(".single-primary button")].map(button=>button.textContent)'),['Смотреть сейчас','Поставить следующим']);
 assert.equal(await ev('byId("singleOptions").open'),false);
 await ev('byId("singlePlayNext").click();byId("singlePlayNext").click()');
 await wait('familyPage==="remote"&&programmeData()?.playNextVideoId==="video000099"');
 const scheduled=requests.filter(r=>r.path==='/api/video/apply'&&r.body.action==='PLAY_NEXT_ONLINE');
 assert.equal(scheduled.length,1);
 assert.equal(scheduled[0].body.storageId,undefined);
 assert.equal(scheduled[0].body.qualityId,undefined);
 assert.deepEqual([state.currentIndex,state.positionMs,state.intent,state.status,state.playbackGeneration],playingBeforeOrder);
 await ev('showFamilyPage("iptv")');
 await wait('byId("iptvChannels").textContent.includes("Пока нет разрешённых")');
 assert.equal(await ev('byId("iptvManagement").hidden'),true);
 await click('#iptvManageView');
 await wait('byId("iptvChannels").querySelectorAll(".iptv-channel").length===2');
 assert.deepEqual(await ev('[...byId("iptvChannels").querySelectorAll("h3")].map(n=>n.textContent)'),['Русский детский','English Kids']);
 await click('#iptvChannels .iptv-channel:first-child .iptv-approval-choice input');
 await ev('byId("iptvSearch").value="English";byId("iptvSearch").dispatchEvent(new Event("input"))');
 assert.equal(await ev('byId("iptvChannels").querySelectorAll(".iptv-channel").length'),1);
 await click('#iptvChannels .iptv-stream:nth-last-child(1) .iptv-approval-choice input');
 assert.match(await ev('byId("iptvApprovalCount").textContent'),/Каналов выбрано 2/);
 assert.equal(requests.filter(r=>r.path==='/api/iptv/approve-selected').length,0);
 await click('#iptvApproveSelected');
 await wait('byId("iptvApprovalMessage").textContent.includes("2 из 2")');
 const bulkApproval=requests.filter(r=>r.path==='/api/iptv/approve-selected');
 assert.equal(bulkApproval.length,1);
 assert.deepEqual(bulkApproval[0].body.streams.map(s=>s.streamId),['russian-sd','english-sd']);
 assert.equal(tvCatalog.channels[0].streams[0].approved,false);
 assert.equal(requests.filter(r=>r.path==='/api/iptv/play').length,0);
 await click('#iptvWatchView');
 assert.equal(await ev('byId("iptvManagement").hidden'),true);
 assert.deepEqual(await ev('[...byId("iptvChannels").querySelectorAll(".iptv-watch-card h3")].map(n=>n.textContent)'),['Русский детский','English Kids']);
 assert.equal(await ev('byId("iptvChannels").querySelectorAll(".iptv-url").length'),0);
 tvCatalog.channels[0].favorite=true;
 await ev('refreshIptvCatalog()');await wait('iptvCatalog.channels[0].favorite');
 await ev('byId("iptvFilter").value="favorites";byId("iptvFilter").dispatchEvent(new Event("change"))');
 assert.deepEqual(await ev('[...byId("iptvChannels").querySelectorAll(".iptv-watch-card h3")].map(n=>n.textContent)'),['English Kids']);
 await click('.iptv-watch-card .iptv-watch-actions button');
 await wait('byId("iptvMessage").textContent.includes("Включаем прямой эфир")');
 assert.equal(requests.filter(r=>r.path==='/api/iptv/play').at(-1).body.streamId,'english-sd');
 await ev('showFamilyPage("remote")');
 await ev('state.live={};renderExperience()');assert.equal(await ev('document.getElementById("repeatMode").closest(".playback-extras").hidden'),true);
 assert.equal(await ev('byId("playbackVolume").closest("label").hidden'),false);
 assert.deepEqual(errors,[]);console.log('PASS: real Chrome desktop and mobile 320/390/430, accessible playback controls, preview and schedule-next, online queue editing, approved IPTV browsing and bulk approvals. Synthetic API only.');await send('Browser.close');
}finally{ws?.close();if(chrome.exitCode===null)chrome.kill('SIGTERM');await new Promise(r=>server.close(r));}
