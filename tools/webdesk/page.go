// page.go: webdesk 2.0 — self-contained mobile-first terminal & file browser
// served at "/" with zero CDN / external assets. Supports HiDPI rendering,
// font zoom, 2000-line touch scrollback, binary TIOCSWINSZ PTY resize,
// Copy/Paste buttons, real Ctrl+C/D/Z/L, and VT100 DSR/OSC responses so
// interactive CLIs (gh, vim, htop, fzf) work smoothly on Android phones.
package main

const terminalPage = `<!doctype html>
<html lang="ru"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no">
<title>Antigravity webdesk 2.0</title>
<style>
:root{--bg:#0d1117;--fg:#e6edf3;--ac:#58a6ff;--bar:#161b22;--bd:#30363d}
*{box-sizing:border-box}
html,body{margin:0;padding:0;height:100%;overflow:hidden;background:var(--bg);color:var(--fg);font:14px/1.4 -apple-system,Roboto,Ubuntu,monospace}
body{display:flex;flex-direction:column}
header{display:flex;gap:6px;align-items:center;padding:6px 10px;background:var(--bar);border-bottom:1px solid var(--bd);flex-wrap:nowrap;overflow-x:auto}
header b{color:var(--ac);font-weight:600;font-size:13px;white-space:nowrap}
header .sp{flex:1}
main{flex:1;display:flex;min-height:0;position:relative}
#term{flex:1;display:flex;min-height:0;background:var(--bg);position:relative;overflow:hidden}
canvas{display:block;width:100%;height:100%;touch-action:none}
#side{width:290px;max-width:85vw;background:var(--bar);border-left:1px solid var(--bd);display:none;flex-direction:column;font-size:12px}
#side.show{display:flex}
#side .hd{padding:6px 10px;border-bottom:1px solid var(--bd);display:flex;align-items:center;gap:6px}
#cwd{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1;color:#8b949e}
#files{flex:1;overflow:auto;padding:4px 0}
#files .row{display:flex;padding:6px 10px;gap:6px;cursor:pointer;align-items:center}
#files .row:hover{background:#21262d}
#files .dir{color:var(--ac)}
#files .sz{margin-left:auto;color:#8b949e;font-size:11px}
#files .dl{color:#8b949e;text-decoration:none;padding:0 6px}
footer{padding:4px 10px;border-top:1px solid var(--bd);color:#8b949e;font-size:11px;display:flex;gap:10px;align-items:center}
button.sel,label.sel{background:#21262d;color:var(--fg);border:1px solid var(--bd);border-radius:6px;padding:3px 8px;cursor:pointer;font-size:12px;white-space:nowrap}
#keys{display:flex;gap:4px;padding:5px 6px;background:var(--bar);border-bottom:1px solid var(--bd);overflow-x:auto;flex-wrap:nowrap}
#keys button{background:#21262d;border:1px solid var(--bd);color:var(--fg);border-radius:6px;padding:5px 10px;font-size:12px;cursor:pointer;flex:0 0 auto}
#keys button.on{border-color:var(--ac);color:var(--ac);background:#1b2638}
#kb{position:fixed;top:-100px;left:0;width:1px;height:1px;opacity:0;border:0;padding:0;background:transparent;color:transparent}
</style></head><body>
<header><b>Antigravity</b><span id="hint" style="color:#8b949e;font-size:12px">webdesk</span><span class="sp"></span>
<button class="sel" onclick="zoom(-1)">A-</button>
<button class="sel" onclick="zoom(1)">A+</button>
<button class="sel" onclick="doPaste()">Вставить</button>
<button class="sel" onclick="doCopy()">Копировать</button>
<button class="sel" id="bfiles" onclick="toggleSide()">Файлы</button>
<button class="sel" onclick="reconnect()">↻</button>
</header>
<div id="keys">
<button onclick="sendRaw('\x03')">^C</button>
<button onclick="sendRaw('\x04')">^D</button>
<button onclick="sendRaw('\x1a')">^Z</button>
<button onclick="sendRaw('\x0c')">^L</button>
<button id="kctrl" onclick="kCtrl()">Ctrl</button>
<button onclick="sendRaw('\t')">Tab</button>
<button onclick="sendRaw('\x1b')">Esc</button>
<button onclick="sendRaw('\x1b[A')">↑</button>
<button onclick="sendRaw('\x1b[B')">↓</button>
<button onclick="sendRaw('\x1b[D')">←</button>
<button onclick="sendRaw('\x1b[C')">→</button>
<button onclick="sendRaw('\x1b[H')">Home</button>
<button onclick="sendRaw('\x1b[F')">End</button>
</div>
<main><div id="term"><canvas id="cv"></canvas></div>
<textarea id="kb" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false"></textarea>
<div id="side"><div class="hd"><span id="cwd">~</span>
<label class="sel">Загрузить<input id="up" type="file" multiple hidden onchange="up(this)"></label></div>
<div id="files"></div></div></main>
<footer><span id="stat">подключение…</span><span id="dim"></span><span style="flex:1"></span><span id="ip"></span></footer>
<script>
const cv=document.getElementById('cv'),cx=cv.getContext('2d');
let fontSize=parseInt(localStorage.getItem('ag_fs')||'14',10)||14;
let CW=8.4,CH=18,cols=80,rows=24,px=0,py=0;
let grid=[],attrs=[],scrollback=[],viewOffset=0;
const MAX_SB=2000;
let savedPos={x:0,y:0},curAttr='',blink=true,ws=null,ctrlOn=false;

const COLORS={
  0:'#484f58',1:'#ff7b72',2:'#3fb950',3:'#d29922',4:'#58a6ff',5:'#bc8cff',6:'#39c5cf',7:'#e6edf3',
  8:'#6e7681',9:'#ffa198',10:'#56d364',11:'#e3b341',12:'#79c0ff',13:'#d2a8ff',14:'#56d4dd',15:'#ffffff'
};

function measureFont(){
  cx.font=fontSize+'px ui-monospace,SFMono-Regular,Menlo,Consolas,monospace';
  CW=Math.max(6,cx.measureText('M').width);
  CH=Math.round(fontSize*1.32);
}

function makeRow(c){return Array(c).fill(' ')}
function resize(){
  measureFont();
  const dpr=window.devicePixelRatio||1;
  const r=cv.parentElement.getBoundingClientRect();
  const w=Math.max(120,Math.floor(r.width));
  const h=Math.max(80,Math.floor(r.height));
  cv.width=Math.floor(w*dpr);
  cv.height=Math.floor(h*dpr);
  cx.setTransform(dpr,0,0,dpr,0,0);
  const nc=Math.max(20,Math.floor(w/CW));
  const nr=Math.max(6,Math.floor(h/CH));
  if(nc!==cols||nr!==rows||grid.length===0){
    const oldG=grid,oldA=attrs;
    cols=nc;rows=nr;
    grid=Array.from({length:rows},(_,y)=>{
      const row=makeRow(cols);
      if(oldG[y])for(let x=0;x<Math.min(cols,oldG[y].length);x++)row[x]=oldG[y][x];
      return row;
    });
    attrs=Array.from({length:rows},(_,y)=>{
      const row=makeRow(cols);
      if(oldA[y])for(let x=0;x<Math.min(cols,oldA[y].length);x++)row[x]=oldA[y][x];
      return row;
    });
    px=Math.min(px,cols-1);
    py=Math.min(py,rows-1);
    document.getElementById('dim').textContent=cols+'×'+rows;
    sendResize();
  }
  paint();
}
addEventListener('resize',resize);
if(window.visualViewport)window.visualViewport.addEventListener('resize',resize);

function zoom(d){
  fontSize=Math.max(10,Math.min(24,fontSize+d));
  localStorage.setItem('ag_fs',String(fontSize));
  resize();
}

function scrollUp(){
  scrollback.push({g:grid[0],a:attrs[0]});
  if(scrollback.length>MAX_SB)scrollback.shift();
  grid.shift();grid.push(makeRow(cols));
  attrs.shift();attrs.push(makeRow(cols));
}

function putc(ch){
  if(px>=cols){px=0;py++}
  while(py>=rows){scrollUp();py--}
  grid[py][px]=ch;attrs[py][px]=curAttr;px++;
}

function csi(args,fin){
  const clean=args.replace(/^\?/,'');
  const a=clean.split(';').map(x=>parseInt(x,10)||0);
  switch(fin){
  case 'A':py=Math.max(0,py-(a[0]||1));break;
  case 'B':py=Math.min(rows-1,py+(a[0]||1));break;
  case 'C':px=Math.min(cols-1,px+(a[0]||1));break;
  case 'D':px=Math.max(0,px-(a[0]||1));break;
  case 'G':px=Math.max(0,Math.min(cols-1,(a[0]||1)-1));break;
  case 'H':case 'f':
    py=Math.max(0,Math.min(rows-1,(a[0]||1)-1));
    px=Math.max(0,Math.min(cols-1,(a[1]||1)-1));
    break;
  case 'J':{
    const m=a[0]||0;
    if(m===0){for(let y=py;y<rows;y++)for(let x=(y===py?px:0);x<cols;x++){grid[y][x]=' ';attrs[y][x]=''}}
    else if(m===1){for(let y=0;y<=py;y++)for(let x=0;x<=(y===py?px:cols-1);x++){grid[y][x]=' ';attrs[y][x]=''}}
    else{for(let y=0;y<rows;y++)for(let x=0;x<cols;x++){grid[y][x]=' ';attrs[y][x]=''}}
  }break;
  case 'K':{
    const m=a[0]||0;
    if(m===0)for(let x=px;x<cols;x++){grid[py][x]=' ';attrs[py][x]=''}
    else if(m===1)for(let x=0;x<=px;x++){grid[py][x]=' ';attrs[py][x]=''}
    else for(let x=0;x<cols;x++){grid[py][x]=' ';attrs[py][x]=''}
  }break;
  case 'n':
    // DSR cursor position query: reply so interactive CLIs (gh, fzf, vim) don't hang
    if(a[0]===6)sendRaw('\x1b['+(py+1)+';'+(px+1)+'R');
    break;
  case 'm':{
    if(clean===''||clean==='0'){curAttr='';break}
    const ps=clean.split(';').map(x=>parseInt(x,10));
    for(let i=0;i<ps.length;i++){
      const p=ps[i];
      if(p===0)curAttr='';
      else if(p>=30&&p<=37)curAttr=COLORS[p-30];
      else if(p>=90&&p<=97)curAttr=COLORS[p-90+8];
      else if(p===39)curAttr='';
      else if(p===38&&ps[i+1]===2&&i+4<ps.length){curAttr='rgb('+ps[i+2]+','+ps[i+3]+','+ps[i+4]+')';i+=4}
    }
  }break;
  case 's':savedPos={x:px,y:py};break;
  case 'u':px=savedPos.x;py=savedPos.y;break;
  }
}

function feed(s){
  viewOffset=0;
  for(let i=0;i<s.length;i++){
    const ch=s[i];
    if(ch==='\x1b'){
      if(s[i+1]==='['){
        let j=i+2;
        while(j<s.length&&(s.charCodeAt(j)<0x40||s.charCodeAt(j)>0x7e))j++;
        if(j<s.length){csi(s.slice(i+2,j),s[j]);i=j}
        continue;
      }
      if(s[i+1]===']'){
        // OSC: skip until BEL (\x07) or ST (\x1b\\); reply to OSC 11 background query
        let j=i+2;
        while(j<s.length&&s[j]!=='\x07'&&!(s[j]==='\x1b'&&s[j+1]==='\\'))j++;
        const osc=s.slice(i+2,j);
        if(osc==='11;?')sendRaw('\x1b]11;rgb:0d0d/1111/1717\x07');
        i=(s[j]==='\x1b'&&s[j+1]==='\\')?j+1:j;
        continue;
      }
      i++;
    }else if(ch==='\r'){px=0}
    else if(ch==='\n'){py++;while(py>=rows){scrollUp();py--}}
    else if(ch==='\t'){const next=Math.min(cols-1,(Math.floor(px/8)+1)*8);while(px<next)putc(' ')}
    else if(ch==='\x08'){px=Math.max(0,px-1)}
    else if(ch>=' '){putc(ch)}
  }
  paint();
}

function paint(){
  const w=cv.width/(window.devicePixelRatio||1);
  const h=cv.height/(window.devicePixelRatio||1);
  cx.fillStyle='#0d1117';cx.fillRect(0,0,w,h);
  cx.font=fontSize+'px ui-monospace,SFMono-Regular,Menlo,Consolas,monospace';
  cx.textBaseline='top';
  const total=scrollback.length+rows;
  const start=Math.max(0,total-rows-viewOffset);
  for(let y=0;y<rows;y++){
    const idx=start+y;
    const rowG=idx<scrollback.length?scrollback[idx].g:grid[idx-scrollback.length];
    const rowA=idx<scrollback.length?scrollback[idx].a:attrs[idx-scrollback.length];
    if(!rowG)continue;
    for(let x=0;x<Math.min(cols,rowG.length);x++){
      const ch=rowG[x];if(ch===' '||!ch)continue;
      cx.fillStyle=rowA[x]||'#e6edf3';
      cx.fillText(ch,x*CW,y*CH+2);
    }
  }
  if(viewOffset===0&&blink){
    cx.fillStyle='#58a6ff';
    cx.fillRect(px*CW,py*CH+2,Math.max(2,CW-1),CH-3);
  }
}
setInterval(()=>{blink=!blink;paint()},530);

function sendRaw(s){
  if(!ws||ws.readyState!==1)return;
  viewOffset=0;
  ws.send(s);
}
function sendResize(){
  if(!ws||ws.readyState!==1)return;
  const b=new Uint8Array([(cols>>8)&255,cols&255,(rows>>8)&255,rows&255]);
  ws.send(b);
}

function kCtrl(){ctrlOn=!ctrlOn;document.getElementById('kctrl').classList.toggle('on',ctrlOn)}
function ctrlChar(ch){return String.fromCharCode(ch.toUpperCase().charCodeAt(0)-64)}

const kb=document.getElementById('kb');
function kbFocus(){kb.value='';kb.focus({preventScroll:true})}

// Touch scrollback + tap to focus keyboard
let touchY=null,moved=false;
cv.addEventListener('touchstart',e=>{if(e.touches.length===1){touchY=e.touches[0].clientY;moved=false}},{passive:true});
cv.addEventListener('touchmove',e=>{
  if(touchY===null||e.touches.length!==1)return;
  const dy=e.touches[0].clientY-touchY;
  if(Math.abs(dy)>CH){
    moved=true;
    const lines=Math.trunc(dy/CH);
    viewOffset=Math.max(0,Math.min(scrollback.length,viewOffset+lines));
    touchY=e.touches[0].clientY;
    paint();
  }
},{passive:true});
cv.addEventListener('touchend',()=>{if(!moved)kbFocus();touchY=null},{passive:true});
cv.addEventListener('click',()=>kbFocus());
cv.addEventListener('wheel',e=>{
  viewOffset=Math.max(0,Math.min(scrollback.length,viewOffset+(e.deltaY<0?3:-3)));
  paint();
},{passive:true});

// Single unified input handler (no double echo, no duplicate keydown)
kb.addEventListener('input',()=>{
  const v=kb.value;kb.value='';
  if(!v)return;
  let out='';
  for(const ch of v){
    if(ctrlOn&&/[a-z]/i.test(ch)){out+=ctrlChar(ch);kCtrl()}
    else if(ch==='\n'){out+='\r'}
    else{out+=ch}
  }
  if(out)sendRaw(out);
});
kb.addEventListener('keydown',e=>{
  if(e.ctrlKey&&!e.altKey&&e.key.length===1){sendRaw(ctrlChar(e.key));e.preventDefault();return}
  switch(e.key){
  case'Enter':sendRaw('\r');e.preventDefault();return;
  case'Backspace':sendRaw('\x7f');e.preventDefault();return;
  case'Tab':sendRaw('\t');e.preventDefault();return;
  case'Escape':sendRaw('\x1b');e.preventDefault();return;
  case'ArrowUp':sendRaw('\x1b[A');e.preventDefault();return;
  case'ArrowDown':sendRaw('\x1b[B');e.preventDefault();return;
  case'ArrowRight':sendRaw('\x1b[C');e.preventDefault();return;
  case'ArrowLeft':sendRaw('\x1b[D');e.preventDefault();return;
  case'Home':sendRaw('\x1b[H');e.preventDefault();return;
  case'End':sendRaw('\x1b[F');e.preventDefault();return;
  case'Delete':sendRaw('\x1b[3~');e.preventDefault();return;
  }
});

async function doPaste(){
  try{
    const txt=await navigator.clipboard.readText();
    if(txt)sendRaw(txt.replace(/\r?\n/g,'\r'));
  }catch(e){
    const txt=prompt('Вставьте текст:');
    if(txt)sendRaw(txt.replace(/\r?\n/g,'\r'));
  }
  kbFocus();
}
async function doCopy(){
  const lines=grid.map(r=>r.join('').replace(/\s+$/,'')).join('\n').trim();
  try{await navigator.clipboard.writeText(lines);document.getElementById('stat').textContent='экран скопирован ✓'}
  catch(e){prompt('Скопируйте текст:',lines)}
}

function wsOpen(){
  const proto=location.protocol==='https:'?'wss':'ws';
  ws=new WebSocket(proto+'://'+location.host+'/ws?token='+TOKEN);
  ws.binaryType='arraybuffer';
  ws.onopen=()=>{document.getElementById('stat').textContent='подключено ✓';sendResize()};
  ws.onmessage=e=>{const s=typeof e.data==='string'?e.data:new TextDecoder().decode(e.data);feed(s)};
  ws.onclose=()=>{document.getElementById('stat').textContent='отключено';ws=null};
  ws.onerror=()=>{document.getElementById('stat').textContent='ошибка'};
}
function reconnect(){if(ws)ws.close(1000);wsOpen()}

function toggleSide(){
  const s=document.getElementById('side');s.classList.toggle('show');
  if(s.classList.contains('show'))loadFiles(HOME);
  setTimeout(resize,50);
}
function loadFiles(p){
  fetch('/fs?token='+TOKEN+'&path='+encodeURIComponent(p))
    .then(r=>r.json()).then(d=>{
      document.getElementById('cwd').textContent=d.path;
      const entries=(d.entries||[]).sort((a,b)=>(b.dir-a.dir)||a.name.localeCompare(b.name));
      document.getElementById('files').innerHTML=
        (d.parent!==''?'<div class="row" onclick="loadFiles(\''+d.parent.replace(/'/g,"\\'")+'\')"><span class="dir">↩ ..</span></div>':'')+
        entries.map(e=>
          '<div class="row" onclick="'+(e.dir?'loadFiles(\''+(d.path+'/'+e.name).replace(/'/g,"\\'")+'\')':'')+'">'+
          (e.dir?'<span class="dir">▸ '+e.name+'</span>':'<span>'+e.name+'</span>')+
          '<span class="sz">'+(e.dir?'':fmt(e.size))+'</span>'+
          (e.dir?'':'<a class="dl" href="/download?token='+TOKEN+'&path='+encodeURIComponent(d.path+'/'+e.name)+'">⬇</a>')+'</div>'
        ).join('');
    });
}
function fmt(n){if(n>1048576)return(n/1048576).toFixed(1)+'M';if(n>1024)return(n/1024).toFixed(0)+'K';return n+'B'}
function up(inp){
  const fd=new FormData();
  [...inp.files].forEach(f=>fd.append(f.name,f));
  fetch('/upload?token='+TOKEN,{method:'POST',body:fd}).then(r=>r.json())
    .then(d=>{alert('Загружено: '+(d.saved||[]).join(', '));loadFiles(d.dir)});
  inp.value='';
}

const TOKEN=new URLSearchParams(location.search).get('token')||'';
const HOME=location.hash.slice(1)||'';
document.getElementById('ip').textContent=location.hostname;
resize();wsOpen();
</script></body></html>`
