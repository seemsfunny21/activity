function createCore(){
 const bounds={steps:[0,1000000],heart_rate:[1,300],resting_heart_rate:[1,300],spo2:[0,100],sleep:[0,1440],active_calories:[0,30000],cycling_distance:[0,2000]};
 const totals=new Set(["steps","sleep","active_calories","cycling_distance"]);
 const dateFmt=new Intl.DateTimeFormat("en-CA",{timeZone:"Europe/Athens",year:"numeric",month:"2-digit",day:"2-digit"});
 function day(t){const p=Object.fromEntries(dateFmt.formatToParts(new Date(t)).map(x=>[x.type,x.value]));return `${p.year}-${p.month}-${p.day}`;}
 function time(s){if(typeof s!=="string"||! /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?(?:Z|[+-]\d{2}:\d{2})$/.test(s)||!Number.isFinite(Date.parse(s)))throw Error("Invalid timestamp");return new Date(s).toISOString();}
 function normalize(r){
  if(!r||typeof r!=="object"||typeof r.source!=="string"||!r.source.trim()||r.source.length>120||!Object.hasOwn(bounds,r.type)||typeof r.value!=="number"||!Number.isFinite(r.value))throw Error("Invalid record");
  const [lo,hi]=bounds[r.type]; if(r.value<lo||r.value>hi||(r.type==="steps"&&!Number.isInteger(r.value)))throw Error("Invalid measurement");
  const start=time(r.start),end=time(r.end);if(end<start|| (totals.has(r.type)&&end===start))throw Error("Invalid interval");
  if(r.type==="sleep"&&r.value>(Date.parse(end)-Date.parse(start))/60000+0.001)throw Error("Invalid sleep duration");
  if(r.id!==undefined&&(typeof r.id!=="string"||!r.id.trim()||r.id.length>200))throw Error("Invalid record ID");
  return {source:r.source.trim(),type:r.type,start,end,value:r.value,...(r.id===undefined?{}:{id:r.id})};
 }
 function key(r){return JSON.stringify([r.source,r.type,r.id===undefined?["interval",r.start,r.end]:["id",r.id]]);}
 function merge(old, incoming){if(!Array.isArray(old)||!Array.isArray(incoming)||incoming.length>250000)throw Error("Invalid record array");const map=new Map();for(const r of [...old,...incoming]){const n=normalize(r);map.set(key(n),n);}return [...map.values()];}
 function parse(text){const p=JSON.parse(text);if(!p||p.version!==1||!Array.isArray(p.records))throw Error("Unsupported JSON format");return merge([],p.records);}
 function select(records,source,from,to){return records.filter(r=>r.source===source&&day(r.type==="sleep"?r.end:r.start)>=from&&day(r.type==="sleep"?r.end:r.start)<=to);}
 function summarize(records){const out={};for(const type of Object.keys(bounds)){const rs=records.filter(r=>r.type===type).sort((a,b)=>a.start.localeCompare(b.start));if(!rs.length){out[type]={value:null,count:0};continue;}let end="";let overlap=false;for(const r of rs){if(r.start<end)overlap=true;if(r.end>end)end=r.end;}const sum=rs.reduce((s,r)=>s+r.value,0);out[type]={value:totals.has(type)?(overlap?null:sum):sum/rs.length,count:rs.length,overlap:totals.has(type)&&overlap,min:rs.reduce((m,r)=>Math.min(m,r.value),Infinity),max:rs.reduce((m,r)=>Math.max(m,r.value),-Infinity)};}return out;}
 function csv(records){const q=x=>'"'+String(x??"").replace(/^[\s]*[=+\-@]/,"'$&").replaceAll('"','""')+'"';return ["source,type,start,end,value,id",...records.map(r=>[r.source,r.type,r.start,r.end,r.value,r.id].map(q).join(","))].join("\r\n");}
 function rideSummary(records,source,start,end){start=time(start);end=time(end);if(start>=end)throw Error("Invalid ride interval");const samples=records.filter(r=>r.source===source&&r.type==="heart_rate"&&r.start>=start&&r.start<=end);const result=summarize(samples).heart_rate;return {count:result.count,mean:result.value,min:result.min??null,max:result.max??null};}
 return {normalize,merge,parse,select,summarize,day,csv,rideSummary};
}
const ActivityCore = createCore();
if (typeof module !== 'undefined') module.exports = ActivityCore;
