'use strict';
// Reuse the existing conditional finance projection, not a second tariff engine.
// A controller's projection is a structurally validated, fenced estimate; neither
// its used amount nor any projected charge is independently verified utility usage.
// Only bounded aggregate numbers reach the provider. Missing values stay absent.
const {validProjection}=require('./finance-projection');
const number=(v,lo,hi)=>typeof v==='number'&&Number.isFinite(v)&&v>=lo&&v<=hi;
const round=v=>Math.round(v*1000)/1000;
const ranges=Object.freeze({
  financeQualifiedDays:[7,14],financeEstimatedUsedKwh:[0,100000],
  financeLowKwh:[0,100000],financeTypicalKwh:[0,100000],financeHighKwh:[0,100000],
  financeLowEnergyPkr:[0,1e9],financeTypicalEnergyPkr:[0,1e9],financeHighEnergyPkr:[0,1e9],
  financeLowBasePkr:[0,1e9],financeTypicalBasePkr:[0,1e9],financeHighBasePkr:[0,1e9],
  financeDaysUntilReading:[1,62]
});
function financeContext({financeProjection,generation,now}){
  try{
    const s=financeProjection?.read()?.snapshot;
    if(!s||s.schema!==1||s.model!=='CONDITIONAL_BASE_ONLY'||s.currency!=='PKR'||s.generation!==generation||
      !Number.isSafeInteger(now)||!Number.isSafeInteger(s.issuedAt)||s.issuedAt>now||
      !number(now-s.issuedAt,0,119999)||!number(s.ageMs,0,119999)||!validProjection(s.projection))return {};
    const p=s.projection;
    const out={financeQualifiedDays:p.qualifiedDays,financeEstimatedUsedKwh:round(p.usedHundredths/100)};
    for(const [k,label] of [['low','Low'],['typical','Typical'],['high','High']]){
      const v=p[k];out['finance'+label+'Kwh']=round(v.unitsHundredths/100);
      out['finance'+label+'EnergyPkr']=round(v.energyChargePaisa/100);
      if(v.modelledBasePaisa!==null)out['finance'+label+'BasePkr']=round(v.modelledBasePaisa/100);
    }
    const today=new Date(now+5*3600000).toISOString().slice(0,10);
    const reading=s.fence?.reading;
    if(typeof reading==='string'&&/^\d{4}-\d{2}-\d{2}$/.test(reading)){
      const end=Date.parse(reading),start=Date.parse(today),days=(end-start)/86400000;
      if(Number.isSafeInteger(days)&&days>=1&&days<=62&&new Date(end).toISOString().slice(0,10)===reading)
        out.financeDaysUntilReading=days;
    }
    return out;
  }catch(_){return {};}
}
// Snapshot equality is intentionally based on sanitized numbers, not private
// fence identifiers. Any correction, withdrawal or expiry that changes those
// numbers withholds the paid response from validation until a fresh request.
function sameFinance(a,b){return JSON.stringify(a)===JSON.stringify(b);}
module.exports={financeContext,ranges,sameFinance};
