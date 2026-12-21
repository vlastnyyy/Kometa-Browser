package ru.kometa.browser

import org.json.JSONArray

object Scripts {
    // Мост между страницей и приложением.
    private val SHIM = """
window.ipc=window.ipc||{postMessage:function(m){if(window.Android)Android.post(m)}};
"""

    // Следим, играет ли на странице звук: такие вкладки не выгружаются из памяти.
    private val PAGE = """
(function(){
  if(window.top!==window||!window.Android)return;
  var playing=false;
  setInterval(function(){
    var p=[].slice.call(document.querySelectorAll('audio,video')).some(function(m){return !m.paused&&!m.ended&&m.readyState>2&&!m.muted});
    if(!p&&navigator.mediaSession&&navigator.mediaSession.playbackState==='playing')p=true;
    if(p!==playing){playing=p;Android.post(JSON.stringify({cmd:'audio',on:p}))}
  },3000);
})();
"""

    // Озвучка YouTube на русском: читаем субтитры, переводим, говорим голосом телефона.
    private val YT = """
(function(){
  if(window.top!==window||!/(^|\.)youtube\.com${'$'}/.test(location.hostname))return;
  if(!window.Android)return;
  const send=o=>Android.post(JSON.stringify(o));
  const S={on:false,rid:1,cb:{},buf:'',last:'',changed:0,q:[],busy:false,vol:null,timer:0,style:null,t0:0,seen:false,hide:0,audio:null,warn:'',ccTry:0};
  window.__kmTr=(id,res)=>{const c=S.cb[id];if(c){delete S.cb[id];c(res)}};
  window.__kmTts=(id,res)=>{const c=S.cb[id];if(c){delete S.cb[id];c(res)}};
  window.__kmSpoken=id=>{const c=S.cb['s'+id];if(c){delete S.cb['s'+id];c()}};
  function call(cmd,text,ms){return new Promise(r=>{const id=S.rid++;S.cb[id]=r;send({cmd:cmd,id:id,text:text});setTimeout(()=>{if(S.cb[id]){delete S.cb[id];r(null)}},ms)})}
  const vid=()=>document.querySelector('video');
  function toast(m){if(S.warn!==m){S.warn=m;Android.toast(m);setTimeout(()=>{if(S.warn===m)S.warn=''},6000)}}
  function say(t){const o=document.getElementById('km-sub');if(!o)return;o.textContent=t;o.style.opacity=1;clearTimeout(S.hide);S.hide=setTimeout(()=>{o.style.opacity=0},7000)}
  function chunks(t){const out=[];let s=t.trim();while(s.length>170){let i=s.lastIndexOf(' ',170);if(i<60)i=170;out.push(s.slice(0,i));s=s.slice(i).trim()}if(s)out.push(s);return out}
  function speakNative(text,rate){return new Promise(res=>{const id=S.rid++;S.cb['s'+id]=res;Android.speak(String(id),text,rate);setTimeout(()=>{if(S.cb['s'+id]){delete S.cb['s'+id];res()}},20000)})}
  async function speakOnline(text,rate){
    const b64=await call('tts',text,12000);
    if(!b64)return false;
    await new Promise(res=>{
      try{
        const bin=atob(b64),arr=new Uint8Array(bin.length);
        for(let i=0;i<bin.length;i++)arr[i]=bin.charCodeAt(i);
        const url=URL.createObjectURL(new Blob([arr],{type:'audio/mpeg'}));
        const a=new Audio(url);a.playbackRate=rate;S.audio=a;
        a.onended=()=>{URL.revokeObjectURL(url);res()};
        a.onerror=()=>{URL.revokeObjectURL(url);res()};
        a.play().catch(()=>res());
      }catch(e){res()}
    });
    return true;
  }
  async function pump(){
    if(S.busy||!S.q.length||!S.on)return;
    const v=vid();if(v&&v.paused)return;
    S.busy=true;
    const text=S.q.shift();
    const rate=S.q.length>2?1.5:(S.q.length>0?1.25:1.05);
    say(text);
    const native=Android.hasRu();
    for(const part of chunks(text)){
      if(!S.on)break;
      if(native){await speakNative(part,rate)}
      else if(!(await speakOnline(part,Math.min(rate,1.4)))){toast('Не удалось озвучить: нет русского голоса в телефоне и нет доступа к онлайн-голосу');break}
    }
    S.busy=false;pump();
  }
  async function flush(){
    const t=S.buf.trim();S.buf='';
    if(t.length<2)return;
    const r=await call('tr',t,10000);
    if(r===null){toast('Не удалось перевести: нет доступа к переводчику');return}
    if(r===''){toast('Видео уже на русском, озвучка не нужна');return}
    S.q.push(r);if(S.q.length>4)S.q.splice(0,S.q.length-4);pump();
  }
  const capText=()=>[].slice.call(document.querySelectorAll('.ytp-caption-segment,.caption-visual-line')).map(x=>x.textContent).join(' ').replace(/\s+/g,' ').trim();
  function loop(){
    if(!S.on)return;
    const T=capText();
    if(!T&&!S.seen){
      const b=document.querySelector('.ytp-subtitles-button');
      if(b&&b.offsetParent!==null&&b.getAttribute('aria-pressed')==='false'&&Date.now()-S.ccTry>2500){S.ccTry=Date.now();b.click()}
      const v=vid();
      if(Date.now()-S.t0>9000&&v&&!v.paused)toast('Жду субтитры. Включите субтитры (CC) в плеере. Если у видео их нет, озвучка невозможна');
    }
    if(T)S.seen=true;
    if(T&&T!==S.last){
      const lw=S.last.split(' '),tw=T.split(' ');
      let k=Math.min(lw.length,tw.length);
      for(;k>0;k--){if(lw.slice(-k).join(' ')===tw.slice(0,k).join(' '))break}
      const delta=k>0?tw.slice(k).join(' '):T;
      if(!S.last.includes(T)&&delta){S.buf+=(S.buf?' ':'')+delta;S.changed=Date.now()}
      S.last=T;
    }
    const words=S.buf.trim().split(/\s+/).filter(Boolean).length;
    if(S.buf&&(/[.!?…]${'$'}/.test(S.buf.trim())||words>=14||Date.now()-S.changed>1100))flush();
  }
  function reset(){if(S.audio){try{S.audio.pause()}catch(e){}S.audio=null}S.q=[];S.buf='';S.last='';S.busy=false}
  function paint(){const b=document.getElementById('km-dub');if(b){b.style.background=S.on?'linear-gradient(90deg,#ff7ac8,#c3b1ff)':'#0009';b.style.color=S.on?'#1a1030':'#fff'}}
  function toggle(){
    S.on=!S.on;
    const v=vid();
    if(S.on){
      S.t0=Date.now();S.seen=false;
      if(v){S.vol=v.volume;v.volume=Math.min(v.volume,0.18)}
      S.style=document.createElement('style');
      S.style.textContent='.ytp-caption-window-container{opacity:0!important}';
      document.head.appendChild(S.style);
      toast('Озвучка включена. Жду субтитры...');
      S.timer=setInterval(loop,250);
    }else{
      clearInterval(S.timer);reset();
      if(v&&S.vol!=null)v.volume=S.vol;
      if(S.style){S.style.remove();S.style=null}
      const o=document.getElementById('km-sub');if(o)o.style.opacity=0;
      toast('Озвучка выключена');
    }
    paint();
    return S.on;
  }
  window.__kmToggle=toggle;
  function mount(){
    const p=document.querySelector('.html5-video-player')||document.getElementById('movie_player');
    if(!p)return;
    if(!document.getElementById('km-dub')){
      const b=document.createElement('button');
      b.id='km-dub';b.textContent='RU';
      b.style.cssText='position:absolute;top:10px;right:56px;z-index:70;padding:6px 12px;border:0;border-radius:14px;font:700 13px system-ui;color:#fff;background:#0009';
      b.onclick=e=>{e.stopPropagation();toggle()};
      p.appendChild(b);paint();
    }
    if(!document.getElementById('km-sub')){
      const o=document.createElement('div');o.id='km-sub';
      o.style.cssText='position:absolute;left:50%;bottom:56px;transform:translateX(-50%);max-width:86%;padding:5px 12px;border-radius:8px;background:#000c;color:#fff;font:500 15px system-ui;text-align:center;opacity:0;transition:opacity .3s;pointer-events:none;z-index:60';
      p.appendChild(o);
    }
  }
  setInterval(mount,1500);
  document.addEventListener('seeking',()=>{if(S.on)reset()},true);
  document.addEventListener('pause',()=>{if(S.on&&S.audio)S.audio.pause()},true);
  document.addEventListener('play',()=>{if(S.on){if(S.audio)S.audio.play().catch(()=>{});pump()}},true);
})();
"""

    private val EXT_HEAD = """(function(){try{const P="""
    private val EXT_MID = """;const ok=P.length===0||P.some(function(p){return new RegExp('^'+p.replace(/[.+?^\x24{}()|[\]\\]/g,'\\$&').replace(/\*/g,'.*')+'${'$'}').test(location.href)});if(!ok)return;
"""
    private const val EXT_TAIL = "\n}catch(e){console.error('[kometa ext]',e)}})();\n"

    // Оборачивает пользовательский скрипт: запускается только на сайтах из строк // @match
    fun userBlock(code: String): String {
        val matches = code.lines().mapNotNull {
            val l = it.trim()
            if (l.startsWith("// @match")) l.removePrefix("// @match").trim() else null
        }
        return EXT_HEAD + JSONArray(matches).toString() + EXT_MID + code + EXT_TAIL
    }

    fun all(user: String): String = SHIM + PAGE + YT + user
}
