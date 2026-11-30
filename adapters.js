function appleRecord(a) {
  const map = {HKQuantityTypeIdentifierStepCount:["steps","count"],HKQuantityTypeIdentifierHeartRate:["heart_rate","count/min"],HKQuantityTypeIdentifierRestingHeartRate:["resting_heart_rate","count/min"],HKQuantityTypeIdentifierOxygenSaturation:["spo2","%"],HKQuantityTypeIdentifierActiveEnergyBurned:["active_calories","kcal"],HKQuantityTypeIdentifierDistanceCycling:["cycling_distance","km"]};
  function date(s){const m=/^(\d{4}-\d{2}-\d{2}) (\d{2}:\d{2}:\d{2}) ([+-]\d{2})(\d{2})$/.exec(s||"");if(!m)throw Error("Invalid Apple date");return new Date(m[1]+"T"+m[2]+m[3]+":"+m[4]).toISOString();}
  const sleep=a.type==="HKCategoryTypeIdentifierSleepAnalysis";
  if(sleep&&!["HKCategoryValueSleepAnalysisAsleep","HKCategoryValueSleepAnalysisAsleepUnspecified","HKCategoryValueSleepAnalysisAsleepCore","HKCategoryValueSleepAnalysisAsleepDeep","HKCategoryValueSleepAnalysisAsleepREM"].includes(a.value))return null;
  if(!sleep&&!Object.hasOwn(map,a.type))return null;
  const start=date(a.startDate),end=date(a.endDate);let type,value;
  if(sleep){type="sleep";value=(Date.parse(end)-Date.parse(start))/60000;}
  else {const [t,u]=map[a.type];type=t;if(a.unit!==u&&!(t==="cycling_distance"&&a.unit==="m")&&!(t==="active_calories"&&a.unit==="kJ"))throw Error("Unsupported Apple unit");if(typeof a.value!=="string"||!a.value.trim())throw Error("Missing Apple value");value=Number(a.value);if(t==="spo2")value*=100;if(t==="cycling_distance"&&a.unit==="m")value/=1000;if(t==="active_calories"&&a.unit==="kJ")value/=4.184;}
  return {source:"Apple Health/"+(a.sourceName||"Unknown"),type,start,end,value};
}
function importAppleXml(text) {
  const doc=new DOMParser().parseFromString(text,"application/xml");
  if(doc.querySelector("parsererror")||doc.documentElement?.localName!=="HealthData")throw Error("Invalid Apple Health XML");
  const out=[];let skipped=0;for(const node of doc.getElementsByTagName("Record")){
    const a=Object.fromEntries(Array.from(node.attributes,x=>[x.name,x.value]));
    try {const r=appleRecord(a);if(r)out.push(ActivityCore.normalize(r));else skipped++;}catch{skipped++;}
    if(out.length>250000)throw Error("Too many records; select a smaller export");
  }
  return {records:ActivityCore.merge([],out),skipped};
}
if(typeof module!=="undefined")module.exports={appleRecord};
