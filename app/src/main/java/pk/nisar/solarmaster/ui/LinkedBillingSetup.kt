package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.core.finance.IescoTariff2026
import pk.nisar.solarmaster.data.LinkedBillingSetupRepository
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.BillRecord
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

/** Only shown by the current master, for the exact bill already in its
 * history. Sensitive draft fields use remember, never rememberSaveable.
 * No implied meter selection, switch request, or automatic tariff choice. */
@Composable
internal fun LinkedBillingSetupCard(meter:Int,bill:BillRecord?,master:Boolean){
    var open by remember(meter){mutableStateOf(false)}
    if(!master)return
    TextButton(onClick={open=true},enabled=bill!=null){
        Text("Set up or review bill forecast")
    }
    if(bill==null)Text("A confirmed bill is needed before linking this account.",color=C.dim,fontSize=T.cap)
    if(open && bill!=null)LinkedBillingSetupDialog(meter,bill){open=false}
}

@Composable
private fun LinkedBillingSetupDialog(meter:Int,bill:BillRecord,close:()->Unit){
    val scope=rememberCoroutineScope()
    var accountMode by remember{mutableStateOf(true)}
    val fields=remember{mutableStateMapOf<String,String>()}
    var month by remember{mutableStateOf("")}
    var next by remember{mutableStateOf("")}
    var load by remember{mutableStateOf("")}
    var phase by remember{mutableStateOf<Boolean?>(null)}
    var category by remember{mutableStateOf<BillingScenarioClass?>(null)}
    var normal by remember{mutableStateOf(false)}
    var residential by remember{mutableStateOf(false)}
    var tariff by remember{mutableStateOf(false)}
    var checked by remember{mutableStateOf(false)}
    var busy by remember{mutableStateOf(false)}
    var message by remember{mutableStateOf("")}
    var account by remember{mutableStateOf<SetupTicket<LinkedBillingSetupRepository.AccountReview>?>(null)}
    var period by remember{mutableStateOf<SetupTicket<LinkedBillingSetupRepository.PeriodReview>?>(null)}
    val key=BillIdentity.key(fields.toMap())
    val parsedMonth=runCatching{YearMonth.parse(month)}.getOrNull()
    val parsedNext=runCatching{LocalDate.parse(next)}.getOrNull()
    val parsedLoad=load.takeIf{it.matches(Regex("[0-9]{1,2}(\\.[0-9]{1,2})?"))}?.let{
        runCatching{BigDecimal(it).movePointRight(2).longValueExact()}.getOrNull()
    }
    val accountReview=account
    val periodReview=period
    val reviewing=accountReview!=null || periodReview!=null
    val ready=if(accountMode)key!=null else parsedMonth!=null && parsedNext!=null &&
        (load.isBlank() || parsedLoad!=null) && category!=null && normal && residential && tariff
    fun reset(){
        account=null;period=null;checked=false;message=""
    }
    AlertDialog(onDismissRequest={if(!busy)close()},
        title={Text("Bill forecast · "+Store.meterName(meter))},
        text={
            Column(Modifier.heightIn(max=500.dp).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(8.dp)){
                Text("Confirmed bill: "+bill.details.readingDate+" · "+BillInput.display(bill.details.units)+" kWh · PKR "+
                    BillInput.display(bill.details.amount),color=C.text,fontWeight=FontWeight.SemiBold)
                if(!reviewing){
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        TextButton(enabled=!busy && !accountMode,onClick={accountMode=true;reset()}){Text("Account")}
                        TextButton(enabled=!busy && accountMode,onClick={accountMode=false;reset()}){Text("Billing period")}
                    }
                    if(accountMode){
                        Text("One-time account match. Use the printed bill for this exact saved reading and the safely visible meter serial. Never open a meter enclosure.",
                            color=C.dim,fontSize=T.body)
                        BillIdentity.labels.forEach{label->
                            val raw=fields[label].orEmpty()
                            OutlinedTextField(raw,{fields[label]=it.take(48)},label={Text(label)},singleLine=true,
                                enabled=!busy,modifier=Modifier.fillMaxWidth(),
                                isError=raw.isNotBlank() && BillIdentity.normalize(label,raw)==null)
                        }
                        Text("The selected physical meter must already be confirmed and the shared ledger synchronized. This will not select or switch a meter.",
                            color=C.dim,fontSize=T.cap)
                    }else{
                        Text("Use the actual ordinary billing cycle, not a guessed date or calendar month. Confirm the account first.",
                            color=C.dim,fontSize=T.body)
                        OutlinedTextField(month,{month=it.take(7)},label={Text("Billed month (YYYY-MM)")},
                            singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(next,{next=it.take(10)},label={Text("Next confirmed reading date (YYYY-MM-DD)")},
                            singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(load,{load=it.take(5)},label={Text("Sanctioned load (kW, optional)")},
                            singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
                        Text("Supply phase",color=C.text,fontWeight=FontWeight.SemiBold)
                        listOf(null to "Unknown",true to "Single phase",false to "Other").forEach{(v,label)->
                            Row(verticalAlignment=Alignment.CenterVertically){
                                RadioButton(selected=phase==v,onClick={phase=v},enabled=!busy)
                                Text(label,color=C.text)
                            }
                        }
                        Text("Assumed tariff classification",color=C.text,fontWeight=FontWeight.SemiBold)
                        BillingScenarioClass.values().forEach{v->
                            Row(verticalAlignment=Alignment.CenterVertically){
                                RadioButton(selected=category==v,onClick={category=v},enabled=!busy)
                                Text(v.name.lowercase().replaceFirstChar{it.uppercase()},color=C.text)
                            }
                        }
                        Text("This is a scenario, not proof of eligibility. The 200 kWh threshold alone does not establish protected status.",
                            color=C.dim,fontSize=T.cap)
                        SetupCheck("Ordinary monthly billing treatment confirmed.",normal,{normal=it},!busy)
                        SetupCheck("A-1 non-ToU postpaid residential supply confirmed.",residential,{residential=it},!busy)
                        SetupCheck("I reviewed the applicable IESCO tariff: "+IescoTariff2026.VERSION+
                            ". This model is conditional and covers only supported 2026 dates.",tariff,{tariff=it},!busy)
                    }
                }else if(accountReview!=null){
                    Text(if(accountReview.review.binding==null)"Create the shared account association" else "Review the existing shared association",
                        color=C.text,fontWeight=FontWeight.SemiBold)
                    Text("Account ending "+accountReview.review.candidate.key.consumerSuffix+
                        " · meter serial ending "+accountReview.review.candidate.key.serialSuffix,color=C.dim,fontSize=T.body)
                    SetupCheck("I matched this exact saved bill, its printed identifiers and the physical meter. This is the same account and counter source, not a replacement.",checked,{checked=it},!busy)
                }else if(periodReview!=null){
                    val t=periodReview.review.terms
                    Text("Confirm "+t.previousReading+" – "+t.reading+" · billed month "+t.billingMonth,
                        color=C.text,fontWeight=FontWeight.SemiBold)
                    Text("Assumed "+t.assumedClass.name.lowercase()+" · sanctioned load "+
                        (t.sanctionedLoadHundredthsKw?.let{BillInput.display(it)+" kW"} ?: "not established"),color=C.dim,fontSize=T.body)
                    SetupCheck("These terms match my reviewed account and ordinary billing cycle. I understand the estimate excludes unknown invoice adjustments.",checked,{checked=it},!busy)
                }
                if(reviewing)Text("This review expires in two minutes. Changed evidence requires a new review.",color=C.dim,fontSize=T.cap)
                if(message.isNotBlank())Text(message,color=C.warn,fontSize=T.body)
                if(busy)LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
            }
        },
        confirmButton={
            TextButton(enabled=!busy && (if(reviewing)checked else ready),onClick={
                busy=true;message=""
                scope.launch{
                    try{
                        if(accountReview!=null){
                            val ok=withContext(Dispatchers.IO){
                                LinkedBillingSetupRepository.confirmAccount(accountReview,true)
                            }
                            reset()
                            if(ok){
                                fields.clear();accountMode=false
                                message="Account confirmed. Review the billing period. New associations need reconciled baselines and at least seven qualified days."
                            }else message="Association not confirmed. Reopen the review; check the current meter, ledger and account. No automatic replacement was made."
                        }else if(periodReview!=null){
                            val ok=withContext(Dispatchers.IO){LinkedBillingSetupRepository.confirmPeriod(periodReview,true)}
                            reset()
                            if(ok){close()}
                            else message="Billing terms not confirmed. Check the current bill and synchronized evidence, then review again."
                        }else if(accountMode){
                            val k=key ?:return@launch
                            account=withContext(Dispatchers.IO){LinkedBillingSetupRepository.beginAccount(meter,k,bill)}
                            checked=false
                            if(account==null)message="Account review unavailable. Check the active meter, matching bill, controller and synchronized ledger. Existing associations cannot be replaced here."
                        }else{
                            period=withContext(Dispatchers.IO){
                                LinkedBillingSetupRepository.beginPeriod(meter,bill,parsedMonth,parsedNext,category,
                                    parsedLoad,phase,normal,residential,tariff)
                            }
                            checked=false
                            if(period==null)message="Period review unavailable. Check the account proof, bill, dates, supply and tariff coverage."
                        }
                    }catch(e:kotlinx.coroutines.CancellationException){throw e}
                    catch(_:Exception){reset();message="Review could not be completed. Try again with fresh evidence."}
                    finally{busy=false}
                }
            }){Text(if(reviewing)"Confirm" else "Review")}
        },
        dismissButton={
            TextButton(enabled=!busy,onClick={
                if(reviewing){
                    scope.launch(Dispatchers.IO){
                        accountReview?.let(LinkedBillingSetupRepository::cancelAccount)
                        periodReview?.let(LinkedBillingSetupRepository::cancelPeriod)
                    }
                    reset()
                }else close()
            }){Text(if(reviewing)"Back" else "Close")}
        })
}

@Composable
private fun SetupCheck(label:String,checked:Boolean,change:(Boolean)->Unit,enabled:Boolean){
    Row(verticalAlignment=Alignment.CenterVertically){
        Checkbox(checked=checked,onCheckedChange=change,enabled=enabled)
        Text(label,color=C.text,fontSize=T.cap)
    }
}
