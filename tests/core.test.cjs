const assert=require("node:assert/strict");
const c=require("../core.js"),{appleRecord}=require("../adapters.js");
const r={source:"GloryFit",type:"steps",start:"2026-11-30T06:00:00+02:00",end:"2026-11-30T07:00:00+02:00",value:500,id:"1"};
const a={sourceName:"Apple Watch",startDate:"2026-11-30 06:00:00 +0200",endDate:"2026-11-30 07:00:00 +0200"};
const tests=[
["ride interval isolation",()=>{const p=(source,start,value)=>c.normalize({source,type:"heart_rate",start,end:start,value});const a=[p("A","2026-11-30T10:00:00Z",100),p("A","2026-11-30T10:10:00Z",140),p("A","2026-11-30T11:10:00Z",170),p("B","2026-11-30T10:10:00Z",200)];const s=c.rideSummary(a,"A","2026-11-30T09:59:00Z","2026-11-30T10:15:00Z");assert.equal(s.count,2);assert.equal(s.mean,120);assert.equal(s.max,140);assert.equal(s.min,100);assert.equal(c.rideSummary(a,"C","2026-11-30T09:59:00Z","2026-11-30T10:15:00Z").mean,null);}],
["replay",()=>assert.equal(c.merge([r],[r]).length,1)],
["correction",()=>assert.equal(c.merge([r],[{...r,value:600}])[0].value,600)],
["source separation",()=>assert.equal(c.merge([r],[{...r,source:"Zepp"}]).length,2)],
["negative",()=>assert.throws(()=>c.normalize({...r,value:-1}))],
["unknown type",()=>assert.throws(()=>c.normalize({...r,type:"constructor"}))],
["timezone required",()=>assert.throws(()=>c.normalize({...r,start:"2026-11-30T06:00:00"}))],
["reverse interval",()=>assert.throws(()=>c.normalize({...r,end:"2026-11-29T06:00:00Z"}))],
["sleep wake day",()=>assert.equal(c.select(c.merge([],[{...r,type:"sleep",start:"2026-11-29T22:00:00+02:00",end:"2026-11-30T06:00:00+02:00",value:480}]),r.source,"2026-11-30","2026-11-30").length,1)],
["timezone boundary",()=>assert.equal(c.day("2026-11-29T22:30:00Z"),"2026-11-30")],
["DST summer",()=>assert.equal(c.day("2026-07-01T21:30:00Z"),"2026-07-02")],
["overlap flags",()=>assert.equal(c.summarize(c.merge([r],[{...r,id:"2"}])).steps.overlap,true)],
["source filtering",()=>assert.equal(c.summarize(c.select(c.merge([r],[{...r,source:"Zepp"}]),r.source,"2026-11-30","2026-11-30")).steps.value,500)],
["missing value",()=>assert.equal(c.summarize([]).heart_rate.value,null)],
["JSON roundtrip",()=>assert.equal(c.parse(JSON.stringify({version:1,records:[r]})).length,1)],
["CSV safe",()=>assert.ok(c.csv([{...r,source:"=cmd"}]).includes("'=cmd"))],
["unsupported version",()=>assert.throws(()=>c.parse('{"version":2,"records":[]}'))],
["Apple steps",()=>assert.equal(c.normalize(appleRecord({...a,type:"HKQuantityTypeIdentifierStepCount",unit:"count",value:"123"})).value,123)],
["Apple oxygen fraction",()=>assert.equal(appleRecord({...a,type:"HKQuantityTypeIdentifierOxygenSaturation",unit:"%",value:"0.98"}).value,98)],
["Apple cycling meters",()=>assert.equal(appleRecord({...a,type:"HKQuantityTypeIdentifierDistanceCycling",unit:"m",value:"1500"}).value,1.5)],
["Health Connect biking session distance",()=>{const ride=c.normalize({source:"Health Connect/com.strava",type:"cycling_distance",start:"2026-11-30T10:00:00Z",end:"2026-11-30T11:00:00Z",value:42.5,id:"ride:session-1"});assert.equal(ride.id,"ride:session-1");assert.equal(c.summarize([ride]).cycling_distance.value,42.5);}],
["Apple awake skipped",()=>assert.equal(appleRecord({...a,type:"HKCategoryTypeIdentifierSleepAnalysis",value:"HKCategoryValueSleepAnalysisAwake"}),null)],
["Apple sleep stage",()=>assert.equal(appleRecord({...a,type:"HKCategoryTypeIdentifierSleepAnalysis",value:"HKCategoryValueSleepAnalysisAsleepDeep"}).value,60)],
["Apple unknown unit",()=>assert.throws(()=>appleRecord({...a,type:"HKQuantityTypeIdentifierHeartRate",unit:"x",value:"72"}))],
["365 days",()=>{const a=[];for(let i=0;i<8760;i++){const t=new Date(Date.UTC(2025,0,1)+i*3600000).toISOString();a.push({source:"test",type:"heart_rate",start:t,end:t,value:65,id:String(i)});}assert.equal(c.summarize(c.merge([],a)).heart_rate.count,8760);}],
["sleep exceeding interval",()=>assert.throws(()=>c.normalize({...r,type:"sleep",value:61}))]
];
for(const [name,fn] of tests){fn();console.log("PASS",name);}
console.log(tests.length+" tests passed");
