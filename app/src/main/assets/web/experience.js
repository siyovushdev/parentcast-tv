"use strict";
// Programme edits are explicit versioned transactions. Draft order never changes playback.
let programmeEditor=null,experienceBusy=false,selectionGroup=null,selectionVersion=null,selectionMode=false;
const selectedProgrammeVideos=new Set(),customCovers=new Map();let coverEpoch=0;
let childSettingsVersion=null,childSettingsDirty=false,childSettingsKey=null;
const exNode=(tag,cls,text)=>familyElement(tag,cls,text);
function exButton(text,action,cls="secondary"){const b=exNode("button",cls,text);b.type="button";b.addEventListener("click",()=>run(async()=>action()));return b;}
function programmeData(){return state?.programme;}
function programmeVideo(id){return programmeData()?.videos?.find(v=>v.videoId===id);}
function programmeItem(id){return state?.items?.find(v=>v.videoId===id);}
function videoResumeMs(item){if(state.items[state.currentIndex]?.videoId===item.videoId)return state.finished?0:state.positionMs||0;const p=programmeVideo(item.videoId);return p?.status==="WATCHED"?0:p?.positionMs||0;}
function exMessage(text){byId("experienceMessage").textContent=text;}
function experienceError(error){
    return ({
        CURRENT_VIDEO_IN_USE:"Сначала остановите текущий ролик. Файл удалён не будет.",
        UNDO_CURRENT_VIDEO_IN_USE:"Отмена затронет текущий ролик. Сначала остановите просмотр.",
        UNDO_UNAVAILABLE:"Эту правку уже нельзя отменить. Проверьте программу.",
        PLAY_NEXT_IN_PROGRESS:"Дождитесь окончания ролика, поставленного следующим, затем выберите новый.",
        NO_CURRENT_VIDEO_FOR_NEXT:"Сначала выберите, что смотреть на ТВ. После этого можно поставить видео следующим.",
        ONLINE_QUEUE_FULL:"В очереди онлайн уже 100 позиций. Уберите одну, чтобы добавить новую.",
        QUEUE_VERSION_CONFLICT:"Программа изменилась в другом окне. Проверьте свежий список и повторите выбор.",
        VERSION_CONFLICT:"Программа изменилась в другом окне. Проверьте свежий список и повторите выбор.",
        STORAGE_UNAVAILABLE:"Носитель отключён. Подключите его и повторите.",
        STORAGE_CHANGED:"Хранилище изменилось. Выберите его заново.",
        PREVIEW_TIMEOUT:"Источник не ответил вовремя. Проверьте интернет на приставке и повторите предпросмотр.",
        PREVIEW_EXPIRED:"Предпросмотр истёк. Получите его заново перед добавлением видео.",
        PREVIEW_LIMIT:"Уже получаем несколько предпросмотров. Дождитесь завершения или отмените ненужные.",
        VIDEO_PREVIEW_FAILED:"Не удалось получить данные видео. Проверьте ссылку и интернет на приставке, затем повторите предпросмотр.",
        VIDEO_OPERATION_FAILED:"Не удалось завершить действие с видео. Проверьте состояние программы перед повтором.",
        RANGE_UNSUPPORTED:"Источник не поддерживает надёжную докачку. Добавьте видео без загрузки, затем используйте полную подготовку плейлиста.",
        RANGE_IDENTITY_UNCONFIRMED:"Не удалось проверить данные для докачки. Добавьте видео без загрузки, затем используйте полную подготовку плейлиста.",
        STREAM_PARTIAL_CONFLICT:"Есть незавершённая загрузка другого режима. Завершите её или явно удалите незавершённый файл этого ролика перед новой попыткой.",
        STREAM_SELECTION_CONFLICT:"Этот ролик уже сохраняется в другом качестве или хранилище. Продолжите прежний вариант; данные не перезаписаны.",
        NO_SPACE:"Недостаточно места. Выберите другое хранилище или освободите место в настройках.",
        QUALITY_UNAVAILABLE:"Это качество больше недоступно. Получите предпросмотр заново.",
        REPRESENTATION_CHANGED:"Источник изменил файл потока. Для новой загрузки сначала явно удалите незавершённый файл этого ролика в «Загрузках», затем повторите предпросмотр. Автоматической перезаписи нет.",
        FRAME_UNAVAILABLE:"Не удалось получить кадр. Выберите другую позицию или загрузите свою картинку.",
        COVER_STORAGE_ERROR:"Не удалось сохранить обложку на приставке. Проверьте свободное место в памяти приставки и повторите.",
        COVER_STORAGE_FULL:"Хранилище обложек заполнено. Можно выбрать обычную обложку видео.",
        COVER_TOO_LARGE:"Картинка слишком большая. Выберите файл не больше 4 МиБ.",
        COVER_INCOMPLETE:"Картинка передалась не полностью. Выберите её и загрузите снова.",
        UNSUPPORTED_IMAGE:"Не удалось прочитать картинку. Выберите JPEG, PNG или WebP до 4 МиБ; попробуйте изображение меньшего размера.",
        COVER_NOT_FOUND:"Эта обложка недоступна. Выберите или загрузите её заново.",
        BAD_COVER_ID:"Не удалось распознать обложку. Выберите её заново.",
    })[error?.message]||apiErrorText(error);
}
async function programmeCommand(action,values={},version=state?.queueVersion){
    if(experienceBusy)throw Error("Дождитесь завершения предыдущего действия");
    experienceBusy=true;renderExperience();
    try{const result=await perform("programme-"+commandKey(),"/api/programme",{action,...values,queueVersion:version,idempotencyKey:commandKey()});byId("commandMessage").textContent="";exMessage("Изменение сохранено.");return result;}
    catch(error){if(error.status>=400&&error.status<500)byId("commandMessage").textContent="";exMessage(experienceError(error));throw error;}
    finally{experienceBusy=false;renderExperience();}
}
function experienceDialog(title){
    const previous=byId("experienceDialog");if(programmeEditor){cancelAnimationFrame(programmeEditor.drag?.raf);programmeEditor=null;}if(previous.open)previous.close();
    const dialog=exNode("dialog","experience-dialog");dialog.id="experienceDialog";dialog.setAttribute("aria-labelledby","experienceDialogTitle");previous.replaceWith(dialog);
    const head=exNode("div","dialog-head"),heading=exNode("h2","",title);heading.id="experienceDialogTitle";
    head.append(heading,exButton("Закрыть",()=>dialog.close()));
    const body=exNode("div","dialog-body"),footer=exNode("div","dialog-footer"),message=exNode("p","message small");message.setAttribute("role","status");
    dialog.append(head,body,message,footer);dialog.showModal();return {dialog,body,footer,message};
}
function addLabel(parent,text,input){const label=exNode("label","",text);label.append(input);parent.append(label);return input;}
function textInput(value="",max=120){const input=exNode("input");input.value=value;input.maxLength=max;return input;}
function readProgrammeIds(groupId){return groupId?(programmeData()?.groups||state.groups||[]).find(g=>g.id===groupId)?.videoIds||[]:programmeData()?.looseVideoIds||programmeCatalogue().find(g=>g.id==="ungrouped")?.videoIds||[];}

function openProgrammeEditor(groupId){
    if(!programmeData()){exMessage("Получаем программу. Обновите страницу после подключения к приставке.");return;}
    const group=programmeData().groups.find(g=>g.id===groupId);
    openOrderEditor({kind:group?"videos":"loose",groupId:group?.id,title:group?.name||"Отдельные видео",ids:readProgrammeIds(group?.id),version:state.queueVersion});
}
function openGroupOrder(){if(programmeData())openOrderEditor({kind:"groups",title:"Порядок плейлистов",ids:programmeData().groups.map(g=>g.id),version:state.queueVersion});}
function openImportOrder(){
    if(!preview)return;ensurePreviewOrder();const indices=previewOrder.filter(index=>selectedIndices.has(index));
    if(!indices.length){byId("playlistMessage").textContent="Сначала отметьте видео для программы.";return;}
    openOrderEditor({kind:"import",title:"Порядок выбранных видео",ids:indices,previewId:preview.previewId});
}
function openOnlineQueueOrder(){
    const pending=programmeData()?.onlineQueue || [];
    if(pending.length<2 || experienceBusy || state.live)return;
    const entries=new Map(pending.map(entry=>[entry.groupId || entry.videoId,entry]));
    openOrderEditor({kind:"online",title:"Порядок онлайн-очереди",ids:[...entries.keys()],entries,version:state.queueVersion});
}
function orderItem(id,editor=programmeEditor){
    if(editor.kind==="online"){
        const {title,group}=onlineQueueRow(editor.entries.get(id),programmeData());
        return {title,meta:group?"Плейлист":"Видео"};
    }
    if(editor.kind==="groups"){const group=programmeData()?.groups.find(g=>g.id===id);return {title:group?.name||id,videoId:group?.coverVideoId||group?.videoIds[0],meta:`${group?.videoIds.length||0} видео`};}
    const item=editor.kind==="import"?preview?.entries.find(e=>e.index===id):programmeItem(id);
    return {title:item?.title||"Название ещё не получено",videoId:item?.videoId,meta:formatDuration(item?.durationSeconds),ready:item?videoReady(item):false};
}
function editorStale(){return !!programmeEditor&&(programmeEditor.kind==="import"?preview?.previewId!==programmeEditor.previewId:state.queueVersion!==programmeEditor.version);}
function openOrderEditor(spec){
    const ui=experienceDialog(spec.title);ui.dialog.classList.add("order-dialog");
    const editor=programmeEditor={...spec,ids:spec.ids.slice(),original:spec.ids.slice(),undo:[],ui,rows:new Map(),drag:null,busy:false};
    const tip=exNode("p","muted small","Перетаскивайте за ⠿. На клавиатуре: ↑ ↓, Home и End. Порядок просмотра изменится только после сохранения.");
    const toolbar=exNode("div","editor-toolbar");
    if(spec.kind!=="online"){
        const sort=exNode("select");sort.id="experienceOrderSort";sort.setAttribute("aria-label","Сортировка списка");
        for(const [value,name] of [["source","Исходный порядок"],["episode","По номеру серии"],["title","По названию А–Я"],["reverse","Обратный порядок"],...(spec.kind==="import"||spec.kind==="groups"?[]:[["ready","Сначала скачанные"]])]){const option=exNode("option","",name);option.value=value;sort.append(option);}
        toolbar.append(sort,exButton("Применить сортировку",()=>sortExperienceOrder(sort.value)));
    }
    const undo=exButton("Отменить перестановку",()=>undoEditor());undo.id="experienceOrderUndo";toolbar.append(undo);
    const list=exNode("div","order-list");list.id="experienceOrderList";list.setAttribute("aria-label","Предпросмотр порядка");
    const next=exNode("p","notice small");next.id="experienceOrderNext";ui.body.append(tip,toolbar,next,list);
    const save=exButton(spec.kind==="import"?"Применить к предпросмотру":"Сохранить порядок",saveExperienceOrder,"");save.id="experienceOrderSave";
    ui.footer.append(save,exButton("Отмена",()=>ui.dialog.close()));
    for(const id of editor.ids){const item=orderItem(id,editor),row=exNode("div","order-row");row.dataset.orderKey=String(id);
        const handle=exButton("⠿",()=>{});handle.className="order-handle secondary";handle.setAttribute("aria-label","Переместить: "+item.title);handle.setAttribute("aria-describedby","experienceOrderNext");
        const number=exNode("span","order-number"),text=exNode("div","order-row-title");text.append(exNode("strong","",item.title),exNode("small","muted",item.meta));
        const actions=exNode("div","order-row-actions");actions.append(exButton("↑",()=>moveEditor(id,editor.ids.indexOf(id)-1)),exButton("↓",()=>moveEditor(id,editor.ids.indexOf(id)+1)));
        const more=exNode("details","row-menu"),menu=exNode("div","row-menu-body");more.append(exNode("summary","","Ещё"),menu);
        const position=textInput(String(editor.ids.indexOf(id)+1));position.type="number";position.min=1;position.max=editor.ids.length;position.setAttribute("aria-label","Новая позиция: "+item.title);
        menu.append(exButton("В начало",()=>moveEditor(id,0)),exButton("В конец",()=>moveEditor(id,editor.ids.length-1)),position,exButton("На позицию",()=>{if(Number.isInteger(Number(position.value)))moveEditor(id,Number(position.value)-1);}));actions.append(more);
        row.append(handle,number,text,actions);list.append(row);editor.rows.set(id,row);
        handle.addEventListener("keydown",event=>{const position=editor.ids.indexOf(id);const target={ArrowUp:position-1,ArrowDown:position+1,Home:0,End:editor.ids.length-1}[event.key];if(target!==undefined){event.preventDefault();moveEditor(id,target);}});
        handle.addEventListener("pointerdown",event=>startOrderPointer(event,id,handle));
        handle.addEventListener("pointermove",moveOrderPointer);handle.addEventListener("pointerup",endOrderPointer);handle.addEventListener("pointercancel",cancelOrderPointer);
    }
    ui.dialog.addEventListener("close",()=>{if(programmeEditor===editor){cancelAnimationFrame(editor.drag?.raf);programmeEditor=null;}},{once:true});
    paintEditor();
}
function rememberEditor(){programmeEditor.undo.push(programmeEditor.ids.slice());if(programmeEditor.undo.length>30)programmeEditor.undo.shift();}
function moveEditor(id,to,remember=true){const editor=programmeEditor;if(!editor||editorStale()||editor.busy)return;const from=editor.ids.indexOf(id);to=Math.max(0,Math.min(editor.ids.length-1,to));if(from<0||from===to)return;if(remember)rememberEditor();editor.ids.splice(to,0,editor.ids.splice(from,1)[0]);paintEditor();}
function undoEditor(){if(programmeEditor?.undo.length&&!editorStale()){programmeEditor.ids=programmeEditor.undo.pop();paintEditor();}}
function sortExperienceOrder(mode){const e=programmeEditor;if(!e||editorStale()||e.busy)return;rememberEditor();if(mode==="source")e.ids=e.original.slice();else if(mode==="reverse")e.ids.reverse();else e.ids.sort((a,b)=>{const first=orderItem(a),second=orderItem(b);if(mode==="ready")return Number(second.ready)-Number(first.ready);if(mode==="episode")return (episodeNumber(first.title)??Infinity)-(episodeNumber(second.title)??Infinity)||0;return first.title.localeCompare(second.title,"ru",{numeric:true});});paintEditor();}
function paintEditor(){
    const e=programmeEditor;if(!e||!e.ui.dialog.open)return;const list=byId("experienceOrderList"),focused=document.activeElement;if(!list)return;
    e.ids.forEach((id,index)=>{const row=e.rows.get(id);row.querySelector(".order-number").textContent=index+1;row.querySelector("input").value=index+1;row.querySelector(".order-handle").setAttribute("aria-label",`Позиция ${index+1} из ${e.ids.length}: ${orderItem(id).title}`);if(list.children[index]!==row)list.insertBefore(row,list.children[index]||null);});
    if(focused?.isConnected&&document.activeElement!==focused)focused.focus({preventScroll:true});
    if(e.drag&&!e.drag.handle.hasPointerCapture(e.drag.pointerId))e.drag.handle.setPointerCapture(e.drag.pointerId);
    const stale=editorStale();e.ui.message.textContent=stale?"Программа изменилась. Ваш черновик сохранён на экране; закройте редактор и откройте свежий список.":`${e.ids.length} элементов · изменения ещё не сохранены`;
    byId("experienceOrderSave").disabled=stale||e.busy;byId("experienceOrderUndo").disabled=!e.undo.length||stale||e.busy;
    if(e.kind==="online"){
        byId("experienceOrderNext").textContent="Первым в очереди будет «"+orderItem(e.ids[0]).title+"»";
    }else{
        const currentId=state.items[state.currentIndex]?.videoId,index=e.ids.indexOf(currentId);const nextId=index>=0?e.ids[index+1]:e.ids[0];
        byId("experienceOrderNext").textContent=(index>=0?"После текущего: ":"Первым будет: ")+(nextId!==undefined?orderItem(nextId).title:"остановка в конце плейлиста");
    }
}
function startOrderPointer(event,id,handle){const e=programmeEditor;if(!e||editorStale()||e.busy||event.button!==0)return;event.preventDefault();e.drag={id,pointerId:event.pointerId,handle,original:e.ids.slice(),y:event.clientY,raf:null};handle.setPointerCapture(event.pointerId);e.rows.get(id).classList.add("dragging");const scroll=()=>{if(!programmeEditor?.drag)return;const body=e.ui.body,rect=body.getBoundingClientRect(),y=e.drag.y;const speed=y<rect.top+65?-12:y>rect.bottom-65?12:0;if(speed){body.scrollTop+=speed;reorderAtPoint(y);}e.drag.raf=requestAnimationFrame(scroll);};e.drag.raf=requestAnimationFrame(scroll);}
function reorderAtPoint(y){const e=programmeEditor;if(!e?.drag)return;const candidates=[...e.rows.entries()].filter(([id])=>id!==e.drag.id);let best=null,distance=Infinity;for(const [id,row] of candidates){const rect=row.getBoundingClientRect(),d=Math.abs(y-(rect.top+rect.height/2));if(d<distance){distance=d;best=id;}}if(best!==null){const rect=e.rows.get(best).getBoundingClientRect();if(y>=rect.top&&y<=rect.bottom)moveEditor(e.drag.id,e.ids.indexOf(best),false);}}
function moveOrderPointer(event){if(programmeEditor?.drag?.pointerId!==event.pointerId)return;event.preventDefault();programmeEditor.drag.y=event.clientY;reorderAtPoint(event.clientY);}
function finishOrderPointer(cancelled){const e=programmeEditor,drag=e?.drag;if(!drag)return;cancelAnimationFrame(drag.raf);e.rows.get(drag.id).classList.remove("dragging");e.drag=null;if(drag.handle.hasPointerCapture(drag.pointerId))drag.handle.releasePointerCapture(drag.pointerId);if(cancelled)e.ids=drag.original;else if(JSON.stringify(drag.original)!==JSON.stringify(e.ids))e.undo.push(drag.original);paintEditor();}
function endOrderPointer(event){if(programmeEditor?.drag?.pointerId===event.pointerId)finishOrderPointer(false);}
function cancelOrderPointer(event){if(programmeEditor?.drag?.pointerId===event.pointerId)finishOrderPointer(true);}
async function saveExperienceOrder(){
    const e=programmeEditor;if(!e||editorStale()||e.busy)return;e.busy=true;paintEditor();
    try{if(e.kind==="import"){const chosen=new Set(e.ids);previewOrder=e.ids.concat(previewOrder.filter(id=>!chosen.has(id)));byId("playlistOrderMode").value="manual";renderPreview();syncImportFlow();}
        else if(e.kind==="loose")await programmeCommand("REORDER_LOOSE",{videoIds:e.ids},e.version);
        else if(e.kind==="online")await programmeCommand("REORDER_ONLINE",{entries:e.ids.map(id=>e.entries.get(id))},e.version);
        else await perform("programme-order-"+commandKey(),"/api/queue/group-order",{...(e.kind==="groups"?{groupIds:e.ids}:{groupId:e.groupId,videoIds:e.ids}),queueVersion:e.version,idempotencyKey:commandKey()});
        e.ui.dialog.close();exMessage("Порядок сохранён. Текущий просмотр продолжается.");programmeViewKey=null;renderQueue();
    }catch(error){e.ui.message.textContent=experienceError(error);}finally{e.busy=false;if(programmeEditor===e){byId("experienceOrderSave").disabled=editorStale();}}
}

function enhanceLibrary(group,container){
    if(!programmeData())return;
    if(!group){selectionMode=false;const actions=exNode("div","library-management");actions.append(exButton("Порядок плейлистов",openGroupOrder),exButton("Новый плейлист",()=>editGroup(null)));container.prepend(actions);
        const favorites=programmeData().groups.filter(g=>g.favorite);if(favorites.length){const access=exNode("section","favorite-access"),links=exNode("div","favorite-links");access.setAttribute("aria-label","Быстрый доступ к избранным плейлистам");access.append(exNode("p","eyebrow","Избранное · быстрый доступ"),links);for(const favorite of favorites)links.append(exButton("★ "+favorite.name,()=>{libraryGroupId=favorite.id;programmeViewKey=null;renderQueue();}));access.append(exNode("p","muted small","Основной список ниже остаётся в вашем порядке."));container.insertBefore(access,actions.nextSibling);}return;}
    if(group.id!==selectionGroup){selectedProgrammeVideos.clear();selectionGroup=group.id;selectionVersion=state.queueVersion;selectionMode=false;}
    const toolbar=exNode("div","selection-toolbar"),count=exNode("span","small");count.id="programmeSelectionCount";
    toolbar.append(exButton("Выбрать видео",()=>{const boxes=container.querySelectorAll(".programme-select");const enable=!selectionMode;selectionMode=enable;boxes.forEach(e=>e.hidden=!enable);byId("programmeSelectionActions").hidden=!enable;if(!enable)selectedProgrammeVideos.clear();updateSelectionToolbar();}),count);
    if(group.id!=="ungrouped"){const legacyMore=container.querySelector(".library-detail-controls>details");if(legacyMore)legacyMore.hidden=true;}
    if(group.id!=="ungrouped")toolbar.append(exButton("Настроить плейлист",()=>editGroup(group.id)));
    const actions=exNode("div","selection-actions");actions.id="programmeSelectionActions";actions.hidden=!selectionMode;
    actions.append(exButton("Выбрать все",()=>{selectionVersion=state.queueVersion;group.videoIds.forEach(id=>selectedProgrammeVideos.add(id));updateSelectionToolbar();}),exButton("Снять выбор",()=>{selectedProgrammeVideos.clear();updateSelectionToolbar();}),exButton("Перенести / копировать",membershipDialog),exButton("Новый плейлист",()=>editGroup(null)),exButton("Скачать выбранные",downloadSelected),exButton("Убрать из программы",removeSelected,"danger"));
    toolbar.append(actions);container.insertBefore(toolbar,container.querySelector(".queue-item"));updateSelectionToolbar();
}
function enhanceVideoRow(row,item,groupId){
    row.dataset.programmeVideo=item.videoId;
    const select=exNode("label","programme-select");select.hidden=!selectionMode;const box=exNode("input");box.type="checkbox";box.checked=selectedProgrammeVideos.has(item.videoId);box.setAttribute("aria-label","Выбрать: "+(item.title||item.videoId));select.append(box);row.prepend(select);
    box.addEventListener("change",()=>{if(!selectedProgrammeVideos.size)selectionVersion=state.queueVersion;box.checked?selectedProgrammeVideos.add(item.videoId):selectedProgrammeVideos.delete(item.videoId);updateSelectionToolbar();});
    const progress=exNode("div","watch-progress"),fill=exNode("span");progress.append(fill);const caption=exNode("small","muted watch-progress-label");row.children[1].append(progress,caption);
    const menu=exNode("details","row-menu video-menu"),body=exNode("div","row-menu-body");menu.append(exNode("summary","","•••"),body);
    if(!item.local)body.append(exButton("В очередь онлайн",()=>enqueueOnline({videoId:item.videoId})));
    body.append(exButton("Показать следующим",()=>programmeCommand("PLAY_NEXT",{videoId:item.videoId})),exButton("Избранное ★",()=>programmeCommand("FAVORITE_VIDEO",{videoId:item.videoId,value:!programmeVideo(item.videoId)?.favorite})),exButton("Закладки",()=>bookmarkDialog(item.videoId)),exButton("Выбрать это видео",()=>{selectedProgrammeVideos.add(item.videoId);selectionVersion=state.queueVersion;selectionMode=true;row.closest("#queue").querySelectorAll(".programme-select").forEach(n=>n.hidden=false);byId("programmeSelectionActions").hidden=false;updateSelectionToolbar();}));row.append(menu);
    if(!programmeData()){select.remove();menu.remove();}updateVideoProgress(row,item);
}
function updateVideoProgress(row,item){const progress=programmeVideo(item.videoId),current=state.items[state.currentIndex]?.videoId===item.videoId,position=current?state.positionMs:progress?.positionMs||0,duration=current?state.durationMs:progress?.durationMs||item.durationSeconds*1000;const fill=row.querySelector(".watch-progress span"),label=row.querySelector(".watch-progress-label");if(fill)fill.style.width=Math.max(0,Math.min(100,100*position/(duration||Infinity)))+"%";if(label)label.textContent=`${progress?.favorite?"★ · ":""}${progress?.status==="WATCHED"?"Просмотрено":position>0?"Продолжить с "+resumeTime(position):"Ещё не смотрели"}${progress?.bookmarks?.length?" · закладок: "+progress.bookmarks.length:""}`;}
function updateExperienceRows(){document.querySelectorAll("[data-programme-video]").forEach(row=>{const item=programmeItem(row.dataset.programmeVideo);if(item){updateVideoProgress(row,item);const button=row.querySelector('button[data-group-action="watch-video"]');if(button&&videoCanWatch(item)){const position=videoResumeMs(item);button.textContent=position>0?"Продолжить с "+resumeTime(position):"Смотреть";}}});}
function updateSelectionToolbar(){const stale=selectionVersion!==state?.queueVersion&&selectedProgrammeVideos.size>0;const count=byId("programmeSelectionCount");if(count)count.textContent=selectedProgrammeVideos.size?`Выбрано ${selectedProgrammeVideos.size}${stale?" · программа изменилась, выберите заново":""}`:"";document.querySelectorAll("[data-programme-video]").forEach(row=>{const box=row.querySelector(".programme-select input");if(box)box.checked=selectedProgrammeVideos.has(row.dataset.programmeVideo);});byId("programmeSelectionActions")?.querySelectorAll("button").forEach((button,index)=>button.disabled=index>1&&(!selectedProgrammeVideos.size||stale||experienceBusy));}
function selectedProgrammeSnapshot(){if(selectedProgrammeVideos.size>500){exMessage("За один раз можно выбрать не больше 500 видео.");return null;}if(!selectedProgrammeVideos.size||selectionVersion!==state.queueVersion){exMessage("Программа изменилась. Снимите выбор и отметьте видео заново.");return null;}return {videoIds:Array.from(selectedProgrammeVideos),version:selectionVersion,fromGroupId:selectionGroup==="ungrouped"?null:selectionGroup};}
function membershipDialog(){const snapshot=selectedProgrammeSnapshot();if(!snapshot)return;const ui=experienceDialog("Перенести или копировать"),destination=exNode("select");const loose=exNode("option","","Отдельные видео");loose.value="";destination.append(loose);for(const g of programmeData().groups){if(g.id===snapshot.fromGroupId)continue;const o=exNode("option","",g.name);o.value=g.id;destination.append(o);}addLabel(ui.body,"Куда поместить выбранные видео",destination);ui.body.append(exNode("p","muted small","Копирование добавляет видео в другой плейлист. Файл на носителе остаётся один. Перенос убирает выбранные видео из исходного плейлиста."));for(const mode of ["MOVE","COPY"])ui.footer.append(exButton(mode==="MOVE"?"Перенести":"Копировать",async()=>{try{await programmeCommand("MEMBERSHIP",{videoIds:snapshot.videoIds,fromGroupId:snapshot.fromGroupId,toGroupId:destination.value||null,mode},snapshot.version);selectedProgrammeVideos.clear();selectionMode=false;ui.dialog.close();programmeViewKey=null;renderQueue();}catch(error){ui.message.textContent=experienceError(error);}},mode==="MOVE"?"":"secondary"));destination.addEventListener("change",()=>ui.footer.lastChild.disabled=!destination.value);ui.footer.lastChild.disabled=true;}
async function removeSelected(){const snapshot=selectedProgrammeSnapshot();if(!snapshot||!confirm(`Убрать ${snapshot.videoIds.length} видео из всей программы? Скачанные файлы останутся.`))return;await programmeCommand("REMOVE_VIDEOS",{videoIds:snapshot.videoIds},snapshot.version);selectedProgrammeVideos.clear();selectionMode=false;programmeViewKey=null;renderQueue();}
async function downloadSelected(){const snapshot=selectedProgrammeSnapshot();if(!snapshot)return;if(typeof prepareSelectedVideos!=="function"){exMessage("Не удалось открыть подготовку. Обновите страницу.");return;}await prepareSelectedVideos(snapshot.videoIds,snapshot.version);}
function editGroup(groupId){
    const group=programmeData()?.groups.find(g=>g.id===groupId),version=state.queueVersion,ui=experienceDialog(group?"Настройки плейлиста":"Новый плейлист"),name=addLabel(ui.body,"Название",textInput(group?.name||"",120));
    const selected=new Set(selectedProgrammeVideos);if(!group){const choices=exNode("div","new-group-choices");for(const item of state.items){const label=exNode("label","checkbox-label"),checkbox=exNode("input");checkbox.type="checkbox";checkbox.checked=selected.has(item.videoId);checkbox.addEventListener("change",()=>checkbox.checked?selected.add(item.videoId):selected.delete(item.videoId));label.append(checkbox,document.createTextNode(item.title||item.videoId));choices.append(label);}ui.body.append(exNode("p","muted small","Отметьте хотя бы одно видео. Общий файл не дублируется; текущий просмотр не изменится."),choices);}
    const favorite=exNode("input");favorite.type="checkbox";favorite.checked=!!group?.favorite;const favLabel=exNode("label","checkbox-label");favLabel.append(favorite,document.createTextNode("Избранный плейлист"));if(group)ui.body.append(favLabel);
    ui.footer.append(exButton("Сохранить",async()=>{if(!name.value.trim()){ui.message.textContent="Введите название";return;}if(!group&&selected.size>500){ui.message.textContent="В одном плейлисте не больше 500 видео";return;}if(!group&&!selected.size){ui.message.textContent="Отметьте хотя бы одно видео";return;}try{await programmeCommand(group?"UPDATE_GROUP":"CREATE_GROUP",group?{groupId,name:name.value.trim(),favorite:favorite.checked}:{name:name.value.trim(),videoIds:[...selected]},version);ui.dialog.close();}catch(error){ui.message.textContent=experienceError(error);}},""));
    if(group){const tools=exNode("div","controls");tools.append(exButton("Изменить обложку",()=>coverDialog(groupId)),exButton("Изменить порядок видео",()=>openProgrammeEditor(groupId)),exButton("Убрать плейлист",async()=>{ui.dialog.close();await programmeAction({dataset:{groupAction:"remove",groupId}});},"danger"));ui.body.append(tools,exNode("p","muted small","Обложка и название меняют только оформление вашего плейлиста."));}
}
function appendCustomCover(box,id,title){if(!/^[a-f0-9]{64}$/.test(id))return;const epoch=coverEpoch;const image=exNode("img","custom-cover");image.alt=title||"Обложка плейлиста";image.addEventListener("error",()=>{image.hidden=true;if(!box.querySelector(".thumbnail-placeholder"))box.append(exNode("span","thumbnail-placeholder","Обложка недоступна"));});box.append(image);if(customCovers.has(id)){image.src=customCovers.get(id);return;}api("/api/covers/"+id,"GET").then(result=>{if(epoch===coverEpoch&&device&&typeof result.image==="string"&&result.image.length<=220000&&/^data:image\/jpeg;base64,[A-Za-z0-9+/=]+$/.test(result.image)){customCovers.set(id,result.image);while(customCovers.size>80)customCovers.delete(customCovers.keys().next().value);if(box.isConnected)image.src=result.image;}}).catch(()=>{if(box.isConnected){image.remove();box.append(exNode("span","thumbnail-placeholder","Обложка временно недоступна"));}});}
function coverDialog(groupId){
    const group=programmeData().groups.find(g=>g.id===groupId);if(!group)return;const version=state.queueVersion,ui=experienceDialog("Обложка · "+group.name),video=exNode("select");for(const id of group.videoIds){const option=exNode("option","",programmeItem(id)?.title||id);option.value=id;video.append(option);}addLabel(ui.body,"Видео плейлиста",video);
    const time=addLabel(ui.body,"Кадр: позиция в секундах",textInput("0"));time.type="number";time.min=0;time.step=1;
    let busy=false;const attach=async values=>{await programmeCommand("UPDATE_GROUP",{groupId,...values},version);ui.dialog.close();};
    const operation=async callback=>{if(busy)return;busy=true;ui.footer.querySelectorAll("button").forEach(b=>b.disabled=true);ui.message.textContent="Готовим обложку…";try{await callback();}catch(error){ui.message.textContent=experienceError(error);}finally{busy=false;ui.footer.querySelectorAll("button").forEach(b=>b.disabled=false);}};
    const imageInput=exNode("input");imageInput.type="file";imageInput.accept="image/jpeg,image/png,image/webp";addLabel(ui.body,"Или своя картинка (JPEG, PNG, WebP, до 4 МиБ)",imageInput);
    ui.footer.append(exButton("Обложка видео",()=>operation(()=>attach({coverVideoId:video.value}))),exButton("Кадр из файла",()=>operation(async()=>{const position=Number(time.value);if(!videoReady(programmeItem(video.value)||{}))throw Error("Сначала скачайте выбранное видео");if(!Number.isFinite(position)||position<0)throw Error("Укажите позицию кадра");const result=await api("/api/covers/frame","POST",{videoId:video.value,positionMs:Math.round(position*1000),idempotencyKey:commandKey()});await attach({coverImageId:result.coverImageId});})),exButton("Загрузить картинку",()=>operation(async()=>{const file=imageInput.files[0];if(!file||file.size>4194304||!["image/jpeg","image/png","image/webp"].includes(file.type))throw Error("Выберите JPEG, PNG или WebP не больше 4 МиБ");const response=await fetch("/api/covers",{method:"POST",credentials:"omit",cache:"no-store",headers:{Authorization:"Bearer "+device.token,"X-ParentCast-Client":"m1","Content-Type":"application/octet-stream"},body:file});const result=await response.json();if(!response.ok)throw Error(result.error||"Не удалось сохранить обложку");await attach({coverImageId:result.coverImageId});})),exButton("По умолчанию",()=>operation(()=>attach({coverVideoId:null,coverImageId:null}))));
    if(!group.videoIds.length){ui.footer.children[0].disabled=true;ui.footer.children[1].disabled=true;}
}
function bookmarkDialog(videoId){const item=programmeItem(videoId);if(!item)return;const ui=experienceDialog("Закладки · "+(item.title||"Видео")),version=state.queueVersion,progress=programmeVideo(videoId),current=state.items[state.currentIndex]?.videoId===videoId;const name=addLabel(ui.body,"Название закладки",textInput("",80)),position=addLabel(ui.body,"Позиция в секундах",textInput(String(Math.round((current?timelinePosition():progress?.positionMs||0)/1000))));position.type="number";position.min=0;const list=exNode("div","bookmark-list");ui.body.append(list);for(const bookmark of progress?.bookmarks||[]){const row=exNode("div","bookmark-row");row.append(exNode("span","",`${resumeTime(bookmark.positionMs)} · ${bookmark.name}`),exButton("Перейти",async()=>{if(!current){ui.message.textContent="Сначала выберите этот ролик для просмотра.";return;}ui.dialog.close();await seekTimeline(bookmark.positionMs);}),exButton("Удалить",async()=>{try{await programmeCommand("BOOKMARK_DELETE",{videoId,bookmarkId:bookmark.id},version);bookmarkDialog(videoId);}catch(error){ui.message.textContent=experienceError(error);}}));list.append(row);}ui.footer.append(exButton("Сохранить закладку",async()=>{const value=Number(position.value);if(!Number.isFinite(value)||value<0){ui.message.textContent="Укажите позицию";return;}try{await programmeCommand("BOOKMARK_ADD",{videoId,name:name.value.trim()||resumeTime(value*1000),positionMs:Math.round(value*1000)},version);bookmarkDialog(videoId);}catch(error){ui.message.textContent=experienceError(error);}},""));}

function renderChildSettings(){const p=programmeData();if(!p)return;const key=JSON.stringify([p.childScreen,p.groups.map(g=>[g.id,g.name])]);if(childSettingsKey===key)return;if(childSettingsDirty){byId("childSettingsMessage").textContent=childSettingsVersion!==state.queueVersion?"Программа изменилась. Нажмите «Отменить» и выберите разрешённые плейлисты заново.":"Изменения ещё не сохранены";return;}childSettingsKey=key;childSettingsVersion=state.queueVersion;byId("childScreenEnabled").checked=!!p.childScreen?.enabled;const list=byId("childAllowedGroups");list.replaceChildren();for(const group of p.groups){const label=exNode("label","checkbox-label"),box=exNode("input");box.type="checkbox";box.value=group.id;box.checked=p.childScreen?.groupIds.includes(group.id)||false;label.append(box,document.createTextNode(group.name));list.append(label);}byId("childSettingsMessage").textContent="Новые плейлисты не разрешаются автоматически. Пустой список — детям ничего не доступно.";}
async function saveChildSettings(){if(childSettingsVersion!==state.queueVersion){byId("childSettingsMessage").textContent="Программа изменилась. Отмените черновик и проверьте список.";return;}try{await programmeCommand("CHILD_SCREEN",{enabled:byId("childScreenEnabled").checked,groupIds:[...byId("childAllowedGroups").querySelectorAll("input:checked")].map(e=>e.value)},childSettingsVersion);childSettingsDirty=false;childSettingsKey=null;renderChildSettings();byId("childSettingsMessage").textContent="Детский экран настроен. Это семейный режим, а не системная блокировка приставки.";}catch(error){byId("childSettingsMessage").textContent=experienceError(error);}}

function renderProgrammeHistory(){const box=byId("programmeHistory"),ids=programmeData()?.history||[];box.hidden=!ids.length;const list=box.lastChild,key=JSON.stringify(ids.map(id=>{const p=programmeVideo(id);return [id,p?.status,p?.positionMs,p?.lastPlayedAtMs];}));if(list.dataset.key===key)return;list.dataset.key=key;list.replaceChildren();for(const id of ids.slice(0,12)){const item=programmeItem(id),p=programmeVideo(id);if(!item)continue;const row=exNode("div","history-row");row.append(exNode("strong","",item.title||"Видео"),exNode("small","muted",p?.status==="WATCHED"?"Просмотрено":"На паузе · "+resumeTime(p?.positionMs||0)));const button=exButton("Открыть в медиатеке",()=>{libraryGroupId=(programmeData().groups.find(g=>g.videoIds.includes(id))?.id)||"ungrouped";programmeViewKey=null;renderQueue();byId("queue").scrollIntoView({block:"start"});});row.append(button);list.append(row);}}

async function enqueueOnline(entry) {
    await programmeCommand("QUEUE_ONLINE", entry);
    exMessage("Добавлено в очередь онлайн.");
}

function onlineQueueRow(entry,programme) {
    const group=programme?.groups.find(g=>g.id===entry.groupId);
    return {entry,title:group?.name || programmeItem(entry.videoId)?.title || (entry.groupId?"Плейлист":"Видео"),group:!!entry.groupId};
}

function renderOnlineQueue(programme) {
    const box=byId("onlineQueue"), list=byId("onlineQueueItems");
    if (!box || !list) return;
    const queued=programme?.onlineQueue || [];
    box.hidden=!queued.length || !!state.live;
    const edit=byId("editOnlineQueueOrder");
    edit.hidden=queued.length<2;edit.disabled=experienceBusy;
    const rows=queued.map(entry=>onlineQueueRow(entry,programme));
    const key=JSON.stringify([rows, experienceBusy]);
    if(list.dataset.key===key)return;
    list.dataset.key=key;
    list.replaceChildren();
    for(const {entry,title,group} of rows){
        const row=exNode("li","history-row");
        const remove=exButton("Убрать",()=>programmeCommand("REMOVE_ONLINE",entry));
        remove.setAttribute("aria-label","Убрать из очереди онлайн: "+title);remove.disabled=experienceBusy;
        row.append(exNode("span","",(group?"Плейлист · ":"")+title),remove);
        list.append(row);
    }
}

function renderExperience(){
    if(!state||!byId("experienceMessage"))return;const p=programmeData();byId("programmeUndo").hidden=!p?.undo?.available;byId("programmeUndo").disabled=experienceBusy;byId("programmeUndo").textContent=p?.undo?.available?"Отменить: "+(p.undo.label||"последнюю правку"):"Отменить правку";
    renderPlaybackVolume();
    updateSingleVideoActions();
    const live=!!state.live;
    renderOnlineQueue(p);
    byId("streamingProgressText").hidden=live;
    byId("offlineProgrammeDuration").hidden=live;
    byId("bufferedProgress").hidden=live;
    byId("bufferedLabel").hidden=live;
    document.querySelectorAll(".playback-extras").forEach(node=>{node.hidden=live;});
    if(live){
        byId("streamingProgressText").textContent="";
        byId("offlineProgrammeDuration").textContent="";
        byId("bufferedLabel").textContent="";
        byId("stopAfterCurrent").disabled=true;byId("currentBookmarks").disabled=true;
        byId("clearPlayNext").hidden=true;
        byId("nextVideoTitle").textContent="Прямой эфир";byId("nextVideoMeta").textContent="";
        byId("nowNext").textContent="Прежняя видеопозиция сохранена; возврат — отдельной кнопкой";
        updateExperienceRows();updateSelectionToolbar();renderChildSettings();renderProgrammeHistory();if(programmeEditor)paintEditor();
        return;
    }
    const current=state.items[state.currentIndex],group=(state.groups||[]).find(g=>g.id===state.activeGroupId),ids=group?.videoIds||p?.looseVideoIds||[];const ready=ids.map(programmeItem).filter(Boolean).filter(videoReady),known=ready.filter(e=>Number.isFinite(e.durationSeconds));byId("offlineProgrammeDuration").textContent=`Готово офлайн: ${ready.length} видео · ${formatDuration(known.reduce((sum,e)=>sum+e.durationSeconds,0))}${known.length<ready.length?" + длительность уточняется":""}`;
    const buffered=Number(state.bufferedPositionMs),duration=Number(state.durationMs);byId("bufferedProgress").max=Math.max(1,duration||1);byId("bufferedProgress").value=Number.isFinite(buffered)?Math.min(duration||buffered,buffered):0;byId("bufferedLabel").textContent=Number.isFinite(buffered)&&duration>0?"В буфере до "+resumeTime(buffered):"";
    byId("stopAfterCurrent").checked=!!p?.stopAfterCurrent;byId("stopAfterCurrent").disabled=experienceBusy||!p;byId("currentBookmarks").disabled=!current||!p;
    const repeat = byId("repeatMode");
    repeat.value = p?.repeatMode || "OFF";
    repeat.disabled = experienceBusy || !p || !current;
    repeat.querySelector('[value="PLAYLIST"]').disabled = !group && repeat.value !== "PLAYLIST";
    const limit=byId("repeatLimit");
    limit.closest("label").hidden=repeat.value==="OFF";
    limit.disabled=repeat.disabled || repeat.value==="OFF";
    if(document.activeElement!==limit)limit.value=p?.repeatLimit ?? "";
    byId("repeatRemaining").textContent=repeat.value!=="OFF" && Number.isInteger(p?.repeatsLeft)
        ? "Осталось повторов "+p.repeatsLeft : "";
    const planned=p?.playNextVideoId?programmeItem(p.playNextVideoId):null;
    const authoritativeNext=!!p&&Object.prototype.hasOwnProperty.call(p,"nextVideoId");
    const next=authoritativeNext?nextProgrammeItem():planned;
    if(p?.stopAfterCurrent){byId("nextVideoTitle").textContent="Остановка после текущего ролика";byId("nextVideoMeta").textContent="";byId("nowNext").textContent="Далее: остановка";}
    else if(planned&&next?.videoId===planned.videoId){byId("nextVideoTitle").textContent=next.title||"Название ещё не получено";byId("nextVideoMeta").textContent=[nextProgrammeGroup()?.name,"Выбрано родителем",formatDuration(next.durationSeconds)].filter(Boolean).join(" · ");byId("nowNext").textContent="Далее: "+(next.title||next.videoId);}
    byId("clearPlayNext").hidden=!planned;
    const streaming=state.streaming?.current;
    const saved=streaming?.percent===100&&!!current&&videoReady(current);
    const streamingLabel=saved?"Сохранено для офлайн-просмотра":state.intent==="PLAY"&&!state.localPlayback?"Просмотр с сохранением":state.prepared?.paused?"Сохранение на паузе":"Сохранение видео";
    byId("streamingProgressText").textContent=streaming?.mode==="ONLINE"?`Онлайн · без сохранения на карту${streaming.height?" · "+streaming.height+"p":""}. Запас видео виден на шкале буфера.`:streaming?`${streamingLabel} · ${streaming.height?streaming.height+"p":"качество выбрано"}${streaming.percent!=null?" · "+streaming.percent+"% данных":""}${streaming.downloadedBytes!=null?" · "+storageSize(streaming.downloadedBytes):""}${streaming.totalBytes!=null?" / "+storageSize(streaming.totalBytes):""}${streaming.error?" · "+experienceError(Error(streaming.error)):""}`:"";
    updateExperienceRows();updateSelectionToolbar();renderChildSettings();renderProgrammeHistory();if(programmeEditor)paintEditor();
}
function renderPlaybackVolume() {
    const slider=byId("playbackVolume");
    if(!slider)return;
    const percent=state?.volumePercent;
    slider.closest("label").hidden=!Number.isInteger(percent);
    if(!Number.isInteger(percent))return;
    if(!slider.disabled && document.activeElement!==slider)slider.value=percent;
    byId("playbackVolumeValue").textContent=slider.value+"%";
}

function initializeExperience(){
    const message=exNode("p","message");message.id="experienceMessage";message.setAttribute("role","status");const undo=exButton("Отменить правку",async()=>{const snapshot=programmeData()?.undo;if(snapshot?.available)await programmeCommand("UNDO",{undoId:snapshot.id},state.queueVersion);});undo.id="programmeUndo";undo.hidden=true;document.querySelector(".command-notice").append(message,undo);
    const dialog=exNode("dialog");dialog.id="experienceDialog";dialog.setAttribute("aria-labelledby","experienceDialogTitle");document.body.append(dialog);
    const filter=byId("libraryFilter"),favorite=exNode("option","","Избранное");favorite.value="favorite";filter.append(favorite);
    const duration=exNode("p","muted small");duration.id="offlineProgrammeDuration";byId("playbackTimeline").before(duration);const streamText=exNode("p","notice small");streamText.id="streamingProgressText";byId("playbackTimeline").before(streamText);
    const volume=familyTemplate('<label class="playback-volume" hidden>Громкость <input id="playbackVolume" type="range" min="0" max="100" step="1"><output id="playbackVolumeValue" for="playbackVolume"></output></label>');
    byId("remoteActions").after(volume);
    const volumeSlider=byId("playbackVolume");
    volumeSlider.addEventListener("input",()=>byId("playbackVolumeValue").textContent=volumeSlider.value+"%");
    volumeSlider.addEventListener("change",()=>run(async()=>{
        volumeSlider.disabled=true;
        try {
            const key=commandKey(), percent=Number(volumeSlider.value);
            const result=await perform("volume-"+key,"/api/playback/volume",{percent,idempotencyKey:key});
            volumeSlider.value=result.volumePercent;
        }catch(error){
            volumeSlider.value=state.volumePercent;
            throw error;
        }finally{volumeSlider.disabled=false;renderPlaybackVolume();}
    }));
    const buffered=exNode("progress","buffered-progress");buffered.id="bufferedProgress";buffered.setAttribute("aria-label","Подготовлено в буфере до позиции");const bufferLabel=exNode("small","muted");bufferLabel.id="bufferedLabel";byId("playheadSlider").before(buffered);byId("playheadSlider").after(bufferLabel);
    const controls=exNode("div","controls playback-extras"),stopLabel=exNode("label","checkbox-label"),stop=exNode("input");stop.id="stopAfterCurrent";stop.type="checkbox";stop.addEventListener("change",()=>run(()=>programmeCommand("STOP_AFTER_CURRENT",{value:stop.checked})));stopLabel.append(stop,document.createTextNode("Остановиться после этого ролика"));const bookmarks=exButton("Закладки",()=>bookmarkDialog(state.items[state.currentIndex]?.videoId));bookmarks.id="currentBookmarks";controls.append(stopLabel,bookmarks);
    const options=exNode("details","playback-options");options.append(exNode("summary","","Настройки просмотра"),controls);byId("playbackTimeline").after(options);
    const repeat = exNode("select");
    repeat.id = "repeatMode";
    for (const [value, label] of [["OFF", "Выключен"], ["ONE", "Один ролик"], ["PLAYLIST", "Плейлист"]]) {
        const option = exNode("option", "", label);
        option.value = value;
        repeat.append(option);
    }
    repeat.addEventListener("change", () => run(() => programmeCommand("SET_REPEAT", {mode: repeat.value,
        limit: repeat.value==="OFF" ? null : programmeData()?.repeatLimit ?? null})));
    addLabel(controls, "Повтор", repeat);
    const repeatLimit=exNode("input");repeatLimit.id="repeatLimit";repeatLimit.type="number";
    repeatLimit.min="1";repeatLimit.max="100";repeatLimit.step="1";repeatLimit.placeholder="Бесконечно";
    repeatLimit.addEventListener("change",()=>{
        if(!repeatLimit.reportValidity())return;
        const limit=repeatLimit.value===""?null:repeatLimit.valueAsNumber;
        run(()=>programmeCommand("SET_REPEAT",{mode:repeat.value,limit}));
    });
    addLabel(controls,"Повторов после первого просмотра",repeatLimit);
    const repeatRemaining=exNode("small","muted");repeatRemaining.id="repeatRemaining";controls.append(repeatRemaining);
    const clearNext=exButton("Вернуть следующий по порядку",()=>programmeCommand("PLAY_NEXT",{videoId:null}));clearNext.id="clearPlayNext";clearNext.hidden=true;byId("nextVideoMeta").after(clearNext);
    const onlineQueue=exNode("details","card");onlineQueue.id="onlineQueue";onlineQueue.hidden=true;onlineQueue.open=true;
    const onlineItems=exNode("ol");onlineItems.id="onlineQueueItems";
    const editOnlineQueue=exButton("Изменить порядок",openOnlineQueueOrder);editOnlineQueue.id="editOnlineQueueOrder";editOnlineQueue.hidden=true;
    onlineQueue.append(exNode("summary","","Очередь онлайн"),editOnlineQueue,onlineItems);
    byId("nextVideoMeta").closest(".remote-card").after(onlineQueue);
    const child=exNode("details","card");child.append(exNode("summary","","Детский экран на телевизоре"));const childBody=exNode("div","detail-body"),enabled=exNode("input");enabled.id="childScreenEnabled";enabled.type="checkbox";const enabledLabel=exNode("label","checkbox-label");enabledLabel.append(enabled,document.createTextNode("Показывать детям разрешённые плейлисты"));const list=exNode("div");list.id="childAllowedGroups";const note=exNode("p","small muted");note.id="childSettingsMessage";childBody.append(enabledLabel,list,note);const actions=exNode("div","controls");actions.append(exButton("Сохранить",saveChildSettings,""),exButton("Отменить",()=>{childSettingsDirty=false;childSettingsKey=null;renderChildSettings();}));childBody.append(actions);child.append(childBody);document.querySelector('[data-page-panel="settings"]').prepend(child);child.addEventListener("change",()=>{if(!childSettingsDirty)childSettingsVersion=state.queueVersion;childSettingsDirty=true;renderChildSettings();});
    const manual=exButton("Открыть редактор порядка",openImportOrder);manual.id="importOrderEditor";byId("playlistOrderHint").after(manual);
    const history=exNode("details","card");history.id="programmeHistory";history.append(exNode("summary","","Недавно смотрели"),exNode("div","history-list"));document.querySelector('[data-page-panel="library"]').append(history);
    programmeViewKey=null;if(state){renderQueue();renderExperience();}
}
let videoPreview=null,videoPreviewEpoch=0,videoPreviewTimer=null,videoPreviewBusy=false,videoPreviewVersion=null,singleApplyReceipt=null;
function selectedStorageOptions(select){const prior=select.value||storageState?.selectedId;select.replaceChildren();for(const volume of storageState?.volumes||[]){const option=exNode("option","",volume.name+(volume.mounted?(volume.writable?" · ещё "+storageSize(storageAdditionalBytes(volume)):" · только чтение"):" · отключено"));option.value=volume.id;option.disabled=!volume.mounted||!volume.writable;select.append(option);}if([...select.options].some(o=>o.value===prior))select.value=prior;}
async function useStorage(id){if(!storageState)await refreshStorage();const volume=storageState?.volumes.find(v=>v.id===id);if(!volume?.mounted||!volume.writable)throw Error("STORAGE_UNAVAILABLE");if(storageState.selectedId!==id){const result=await perform("experience-storage-"+commandKey(),"/api/storage",{action:"SELECT",storageId:id,storageVersion:storageState.storageVersion,idempotencyKey:commandKey()});storageState=result;renderStorage();}return {storageId:id,storageVersion:storageState.storageVersion};}
async function prepareSelectedVideos(videoIds,version){await refreshStorage();const ui=experienceDialog("Скачать выбранные видео"),storage=exNode("select");selectedStorageOptions(storage);addLabel(ui.body,"Хранилище",storage);ui.body.append(exNode("p","muted small",`${videoIds.length} видео. Это приоритет загрузки; порядок просмотра и текущий ролик не изменятся.`));let busy=false;ui.footer.append(exButton("Начать подготовку",async()=>{if(busy)return;busy=true;ui.footer.firstChild.disabled=true;try{const target=await useStorage(storage.value);await perform("prepare-selected-"+commandKey(),"/api/prepared",{action:"ENABLE",videoIds,queueVersion:version,...target,idempotencyKey:commandKey()});ui.dialog.close();selectedProgrammeVideos.clear();selectionMode=false;programmeViewKey=null;renderQueue();showFamilyPage("downloads");exMessage("Выбранные видео поставлены на загрузку. Порядок просмотра сохранён.");}catch(error){ui.message.textContent=experienceError(error);}finally{busy=false;ui.footer.firstChild.disabled=false;}},""));}
function clearExperienceAuth(){coverEpoch++;customCovers.clear();selectedProgrammeVideos.clear();selectionMode=false;videoPreviewEpoch++;clearTimeout(videoPreviewTimer);videoPreview=null;singleApplyReceipt=null;byId("experienceDialog")?.close();document.querySelectorAll(".custom-cover").forEach(image=>image.removeAttribute("src"));}
function videoApplyMessage(result,payload){
    switch(result.stage){
        case "SCHEDULED_NEXT": return "Видео поставлено следующим в программе.";
        case "QUEUED_ONLINE": return "Видео добавлено в конец онлайн-очереди.";
        case "PLAYING": return payload.action==="WATCH_ONLINE"?"Онлайн-просмотр запущен.":"Просмотр запущен, видео сохраняется.";
        case "PREPARING": return "Видео поставлено на загрузку.";
        default: return payload.action==="ADD"?"Видео добавлено в программу.":"Видео добавлено, но выбранное действие не завершилось. "+experienceError(Error(result.error||"Проверьте сеть и хранилище"));
    }
}
function videoApplyFeedback(result,payload){exMessage(videoApplyMessage(result,payload));}
async function cancelVideoPreview(){const old=videoPreview;videoPreviewEpoch++;clearTimeout(videoPreviewTimer);videoPreview=null;videoPreviewBusy=false;if(old?.previewId&&old.status==="LOADING"){try{await api("/api/video/cancel","POST",{previewId:old.previewId,idempotencyKey:commandKey()});}catch(error){exMessage("Отмена предпросмотра не подтверждена: "+experienceError(error));}}}
async function beginVideoPreview(url){
    await cancelVideoPreview();byId("commandMessage").textContent="";exMessage("");const epoch=videoPreviewEpoch;videoPreviewBusy=true;singleApplyReceipt=null;videoPreviewVersion=state.queueVersion;videoPreview={status:"LOADING"};renderVideoPreview();
    try{const result=await api("/api/video/preview","POST",{url,idempotencyKey:commandKey()});if(epoch!==videoPreviewEpoch){if(result.preview?.previewId&&device)await api("/api/video/cancel","POST",{previewId:result.preview.previewId,idempotencyKey:commandKey()});return;}videoPreview=result.preview;await pollVideoPreview(epoch);}catch(error){if(epoch===videoPreviewEpoch){videoPreview={status:"ERROR",error:error.message};renderVideoPreview();}}finally{if(epoch===videoPreviewEpoch){videoPreviewBusy=false;updateSingleVideoActions();}}
}
async function pollVideoPreview(epoch){if(epoch!==videoPreviewEpoch||!videoPreview?.previewId)return;try{const result=await api("/api/video/preview/"+encodeURIComponent(videoPreview.previewId),"GET");if(epoch!==videoPreviewEpoch)return;videoPreview=result.preview;renderVideoPreview();if(videoPreview.status==="LOADING")videoPreviewTimer=setTimeout(()=>pollVideoPreview(epoch),1000);}catch(error){if(epoch===videoPreviewEpoch){if(error.status===404||error.status===410){videoPreview={status:"ERROR",error:"Предпросмотр истёк. Получите его заново."};renderVideoPreview();}else{byId("singlePreviewMessage").textContent="Не удалось получить предпросмотр. "+experienceError(error);videoPreviewTimer=setTimeout(()=>pollVideoPreview(epoch),2500);}}}}
function renderVideoPreview(){
    const p=videoPreview,body=byId("singlePreviewBody");if(!body)return;body.hidden=p?.status!=="COMPLETE";byId("singlePreviewMessage").textContent=p?.status==="LOADING"?"Получаем название и доступное качество. Просмотр не запускается.":p?.status==="ERROR"?"Не удалось получить видео: "+experienceError(Error(p.error||"Ошибка источника")):p?.status==="CANCELLED"?"Предпросмотр отменён.":"";byId("singlePreviewRetry").hidden=!p||p.status!=="ERROR";if(p?.status!=="COMPLETE")return;
    const cover=byId("singlePreviewCover");cover.replaceChildren();cover.className="";appendVideoThumbnail(cover,p.videoId,p.title);byId("singlePreviewTitle").textContent=p.title||"Название ещё не получено";byId("singlePreviewDuration").textContent=formatDuration(p.durationSeconds);
    const quality=byId("singlePreviewQuality");quality.replaceChildren();for(const q of p.qualities||[]){const option=exNode("option","",`${q.height}p${q.sizeBytes!=null?" · около "+storageSize(q.sizeBytes):" · размер неизвестен"}`);option.value=q.id;quality.append(option);}const savedItem=programmeItem(p.videoId),savedReady=!!savedItem&&videoReady(savedItem);quality.disabled=!quality.options.length;quality.closest("label").hidden=false;const preferred=(p.qualities||[]).filter(q=>q.height<=480).at(-1);if(preferred)quality.value=preferred.id;byId("singleSavedFileHint").hidden=!savedReady;byId("singleSavedFileHint").textContent=savedReady?"Уже скачано. В режиме «Смотреть и сохранять» используется готовый файл; «Смотреть онлайн» откроет поток выбранного качества. Файл останется на приставке.":"";
    selectedStorageOptions(byId("singlePreviewStorage"));const target=byId("singlePreviewGroup");target.replaceChildren();for(const [id,name] of [["","Отдельное видео"],["__new","Новый плейлист"],...(programmeData()?.groups||state.groups||[]).map(g=>[g.id,g.name])]){const o=exNode("option","",name);o.value=id;target.append(o);}byId("singleNewGroupLabel").hidden=true;
    byId("singleOptions").open=false;updateSingleVideoActions();byId("singleApplyRetry").hidden=true;if(familyPage==="add")byId("singleVideoConfirm").scrollIntoView({block:"start"});
}
function updateSingleVideoActions(){
    if(videoPreview?.status!=="COMPLETE" || !state)return;
    const current=state.items[state.currentIndex];
    const nextReason=!current||state.finished?"Сначала выберите видео для просмотра.":current.videoId===videoPreview.videoId?"Это видео уже выбрано на ТВ.":state.live?"Видео будет следующим после возврата из эфира.":state.programme?.stopAfterCurrent?"Включена остановка после текущего видео.":"";
    byId("singleNextHint").textContent=nextReason;
    byId("singlePlayNext").disabled=videoPreviewBusy||!current||state.finished===true||current.videoId===videoPreview.videoId;
    const hasQuality=byId("singlePreviewQuality").options.length>0;
    for(const id of ["singleWatchOnline","singleWatchSave","singleDownloadLater"])byId(id).disabled=videoPreviewBusy||!hasQuality;
    for(const id of ["singleQueueOnline","singleAddOnly"])byId(id).disabled=videoPreviewBusy;
}
async function applySingleVideo(action, retry = false) {
    if (videoPreviewBusy || videoPreview?.status !== "COMPLETE" || !state) return;
    if (!retry && videoPreviewVersion !== state.queueVersion) {
        byId("singlePreviewMessage").textContent = "Программа изменилась. Проверьте выбор и нажмите ещё раз.";
        videoPreviewVersion = state.queueVersion;
        return;
    }
    const current = state.items[state.currentIndex];
    const starting = action === "WATCH_SAVE" || action === "WATCH_ONLINE";
    if (!retry && starting && (state.live || (current && state.intent !== "STOP"))) {
        if (!confirm(`Начать «${videoPreview.title}» сейчас? Текущий просмотр прервётся, позиция видео сохранится.`)) return;
    }
    const scheduledId = state.programme?.playNextVideoId;
    if (!retry && action === "PLAY_NEXT_ONLINE" && scheduledId && scheduledId !== videoPreview.videoId) {
        if (!confirm("Заменить видео, которое уже поставлено следующим?")) return;
    }
    videoPreviewBusy = true;
    updateSingleVideoActions();
    try {
        let payload = singleApplyReceipt;
        if (!retry) {
            const target = byId("singlePreviewGroup").value;
            const newName = byId("singleNewGroupName").value.trim();
            if (target === "__new" && !newName) throw Error("Введите название нового плейлиста");
            const savesFile = action === "WATCH_SAVE" || action === "DOWNLOAD_LATER";
            const qualityId = byId("singlePreviewQuality").value;
            const storage = savesFile ? await useStorage(byId("singlePreviewStorage").value) : {};
            payload = {previewId: videoPreview.previewId, action, queueVersion: videoPreviewVersion,
                ...storage, idempotencyKey: commandKey(), ...(starting || savesFile ? {qualityId} : {}),
                ...(target === "__new" ? {groupName: newName} : target ? {groupId: target} : {})};
            singleApplyReceipt = payload;
        }
        const result = await perform("single-experience-" + payload.idempotencyKey, "/api/video/apply", payload);
        const incomplete = result.stage === "SAVED" && payload.action !== "ADD";
        byId("singlePreviewMessage").textContent = videoApplyMessage(result, payload);
        byId("singleApplyRetry").hidden = !incomplete;
        if (!incomplete) {
            exMessage(byId("singlePreviewMessage").textContent);
            const remote = ["PLAYING", "QUEUED_ONLINE", "SCHEDULED_NEXT"].includes(result.stage);
            importSingleLink = "";
            importStep = 1;
            videoPreview = null;
            byId("playlistUrl").value = "";
            syncImportFlow();
            showFamilyPage(remote ? "remote" : result.stage === "PREPARING" ? "downloads" : "library");
        }
    } catch (error) {
        byId("singlePreviewMessage").textContent = experienceError(error);
    } finally {
        videoPreviewBusy = false;
        updateSingleVideoActions();
    }
}

function initializeVideoExperience() {
    const container = byId("singleVideoConfirm");
    container.replaceChildren(familyTemplate(`
        <h2>Видео по ссылке</h2>
        <p id="singlePreviewMessage" class="message" role="status"></p>
        <button id="singlePreviewRetry" type="button" class="secondary" hidden>Повторить предпросмотр</button>
        <div id="singlePreviewBody" hidden>
            <div class="video-preview-card">
                <div id="singlePreviewCover"></div>
                <div><h3 id="singlePreviewTitle"></h3><p id="singlePreviewDuration" class="muted"></p></div>
            </div>
            <div class="single-actions single-primary">
                <button id="singleWatchOnline" type="button">Смотреть сейчас</button>
                <button id="singlePlayNext" type="button" class="secondary">Поставить следующим</button>
            </div>
            <p id="singleNextHint" class="muted small"></p>
            <details id="singleOptions">
                <summary>Качество, скачивание и плейлист</summary>
                <p id="singleVideoLink" class="muted small"></p>
                <p id="singleSavedFileHint" class="notice small" hidden></p>
                <div class="quality-row">
                    <label>Качество<select id="singlePreviewQuality"></select></label>
                    <label>Хранилище для скачивания<select id="singlePreviewStorage"></select></label>
                </div>
                <label>Добавить в<select id="singlePreviewGroup"></select></label>
                <label id="singleNewGroupLabel" hidden>Название нового плейлиста<input id="singleNewGroupName" maxlength="120"></label>
                <div class="single-actions">
                    <button id="singleWatchSave" type="button" class="secondary">Смотреть и сохранять</button>
                    <button id="singleDownloadLater" type="button" class="secondary">Скачать на потом</button>
                    <button id="singleAddOnly" type="button" class="secondary">Только добавить в медиатеку</button>
                    <button id="singleQueueOnline" type="button" class="secondary">В конец онлайн-очереди</button>
                </div>
            </details>
        </div>
        <button id="singleApplyRetry" type="button" hidden>Повторить выбранное действие</button>
        <button id="singleVideoBack" type="button" class="secondary">Назад к ссылке</button>
    `));
    const actions = {singleWatchOnline:"WATCH_ONLINE", singlePlayNext:"PLAY_NEXT_ONLINE", singleQueueOnline:"QUEUE_ONLINE",
        singleWatchSave:"WATCH_SAVE", singleDownloadLater:"DOWNLOAD_LATER", singleAddOnly:"ADD"};
    for (const [id, action] of Object.entries(actions)) byId(id).addEventListener("click", () => run(() => applySingleVideo(action)));
    byId("singleApplyRetry").addEventListener("click", () => run(() => applySingleVideo(singleApplyReceipt?.action, true)));
    byId("singleVideoBack").addEventListener("click", () => run(async () => {
        await cancelVideoPreview();
        importSingleLink = "";
        importStep = 1;
        syncImportFlow();
        byId("playlistUrl").focus();
    }));
    byId("singlePreviewRetry").addEventListener("click", () => run(() => beginVideoPreview(importSingleLink)));
    byId("singlePreviewGroup").addEventListener("change", () => byId("singleNewGroupLabel").hidden = byId("singlePreviewGroup").value !== "__new");
}

initializeExperience();
initializeVideoExperience();
