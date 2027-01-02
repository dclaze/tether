const escape = value => String(value).replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;');
const colors = ['#62398a','#177562','#94436b','#235ba5','#aa570a'];
const style = 'body{margin:20px auto;padding:0 16px;max-width:56rem;color:#352046;font:17px/1.5 system-ui;overflow-wrap:anywhere}h1,h2,h3{line-height:1.15}pre{white-space:pre-wrap;background:#f4edfc;padding:14px;border-radius:12px}video,img,svg,audio{max-width:100%}table{border-collapse:collapse;width:100%;font-size:15px}th,td{padding:10px;text-align:left;border-bottom:1px solid #d9cbe5}th{background:#f4edfc}li{margin:.4em 0}';
function chart(source) {
  const {labels,values,type='bar'}=JSON.parse(source);
  if (!Array.isArray(labels)||!Array.isArray(values)||!values.length||values.length>512||
      values.length!==labels.length||!values.every(Number.isFinite)||!['bar','line','pie'].includes(type)) throw Error('Chart data');
  const sum=values.reduce((a,b)=>a+b,0);
  if(type==='pie'&&(Math.min(...values)<0||!(sum>0))) throw Error('Pie data');
  const hi=Math.max(0,...values),lo=Math.min(0,...values),step=320/values.length;
  const y=v=>12+164*(hi-v)/(hi-lo||1);
  let offset=0;
  const parts=values.map((v,i)=>{
    const color=colors[i%colors.length],x=step*(i+.5);
    if(type==='line')return x+','+y(v);
    if(type==='bar')return '<rect x="'+(x-step*.35)+'" y="'+Math.min(y(v),y(0))+'" width="'+(step*.7)+'" height="'+Math.abs(y(0)-y(v))+'" fill="'+color+'"/>';
    const n=100*v/sum;
    const arc='<circle cx="160" cy="94" r="59" fill="none" stroke="'+color+'" stroke-width="38" pathLength="100" stroke-dasharray="'+n+' '+(100-n)+'" stroke-dashoffset="'+(-offset)+'"/>';
    offset+=n;return arc;
  });
  return '<svg viewBox="0 0 320 190" width="100%" role="img" aria-label="Chart">'+
    (type==='line'?'<polyline fill="none" stroke="#62398a" stroke-width="3" points="'+parts.join(' ')+'"/>':parts.join(''))+
    '</svg><table>'+labels.map((l,i)=>'<tr><td style="border-left:6px solid '+colors[i%colors.length]+'">'+escape(l)+'</td><td>'+values[i]+'</td></tr>').join('')+'</table>';
}
function markdown(source) {
  let code=false;
  return source.split('\n').map(line=>{
    if(line.startsWith('```')){code=!code;return code?'<pre>':'</pre>'}
    if(code)return escape(line);
    const text=escape(line).replace(/\*\*([^*]+)\*\*/g,'<strong>$1</strong>').replace(/`([^`]+)`/g,'<code>$1</code>');
    const heading=text.match(/^(#{1,4}) (.*)$/);
    if(heading)return '<h'+heading[1].length+'>'+heading[2]+'</h'+heading[1].length+'>';
    if(/^[-*] /.test(text))return '<li>'+text.slice(2)+'</li>';
    return '<div>'+(text||'<br>')+'</div>';
  }).join('\n');
}
export function prepareSurface(input) {
  const {source,format}=input;
  if(format==='app'||format==='patch'){
    const data=JSON.parse(source);
    if(!data||typeof data!=='object'||Array.isArray(data)||!input.surface)throw Error('Object required');
    if(format==='app'&&(!input.title||!data['index.html']||!Object.values(data).every(x=>typeof x==='string')))throw Error('Missing app files');
    return input;
  }
  let html;
  switch(format){
    case 'html':case 'svg':html=source;break;
    case 'markdown':html=markdown(source);break;
    case 'chart':html=chart(source);break;
    case 'table':{
      const rows=JSON.parse(source);
      if(!Array.isArray(rows)||!rows.length||rows.length>2000||rows.some(r=>!Array.isArray(r)||r.length>64))throw Error('Row data');
      html='<table>'+rows.map((row,i)=>'<tr>'+row.map(x=>i?'<td>'+escape(x)+'</td>':'<th>'+escape(x)+'</th>').join('')+'</tr>').join('')+'</table>';break;
    }
    case 'image':case 'audio':case 'video':{
      if(!source.startsWith('data:'+format+'/')||!/^data:\w+\/[\w.+-]+;base64,[a-zA-Z0-9+/=]+$/.test(source))throw Error('Embedded media required');
      html=format==='image'?'<img alt="Preview" src="'+source+'">':'<'+format+' controls src="'+source+'"></'+format+'>';break;
    }
    case 'json':html='<pre>'+escape(JSON.stringify(JSON.parse(source),null,2))+'</pre>';break;
    case 'text':case 'code':html='<pre>'+escape(source)+'</pre>';break;
    default:throw Error('Unknown format');
  }
  const prefix='<meta name="viewport" content="width=device-width,initial-scale=1">';
  return {...input,format:'html',source:prefix+(format==='html'?'':'<style>'+style+'</style>')+html};
}
