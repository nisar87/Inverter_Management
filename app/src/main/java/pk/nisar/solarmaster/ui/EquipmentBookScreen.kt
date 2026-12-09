package pk.nisar.solarmaster.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*
import java.time.LocalDate

private data class AssetForm(val kind:EquipmentKind,val old:EquipmentAssetRow?=null,val replacement:Boolean=false)
private data class RecordForm(val asset:EquipmentAssetRow,val issue:EquipmentRecord?=null)

@Composable
internal fun EquipmentBookScreen(back:()->Unit) {
    val scope=rememberCoroutineScope()
    val link by DeviceLinkRepository.state.collectAsState()
    val version by Store.version.collectAsState()
    val available=remember(link,version){EquipmentBookRepository.available()} && !Demo.on
    var snapshot by remember{mutableStateOf<EquipmentBookSnapshot?>(null)}
    var today by remember{mutableStateOf(MeterAccounting.date(System.currentTimeMillis()))}
    var busy by remember{mutableStateOf(false)}
    var message by remember{mutableStateOf<String?>(null)}
    var assetForm by remember{mutableStateOf<AssetForm?>(null)}
    var recordForm by remember{mutableStateOf<RecordForm?>(null)}
    var showRetired by remember{mutableStateOf(false)}
    var historyId by remember{mutableStateOf<String?>(null)}
    suspend fun read() {
        snapshot=if(EquipmentBookRepository.available())withContext(Dispatchers.IO){EquipmentBookRepository.read()} else null
    }
    LaunchedEffect(available) {
        message=null;snapshot=null;assetForm=null;recordForm=null
        if(available) {
            busy=true
            try{read()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){message="Equipment history is unavailable."}
            finally{busy=false}
        }
    }
    LaunchedEffect(Unit) {
        while(true){today=MeterAccounting.date(System.currentTimeMillis());delay(60_000)}
    }
    fun save(block:()->Unit,after:()->Unit) {
        if(busy || !available)return
        busy=true;message=null
        scope.launch {
            var committed=false
            try{
                withContext(Dispatchers.IO){block()}
                committed=true
                after()
                read()
            }catch(e:CancellationException){throw e}
            catch(e:Exception){
                message=if(committed)"Record saved, but the refreshed history could not be loaded."
                    else e.message ?: "Could not save. Review the details."
                if(committed)snapshot=null
            }finally{busy=false}
        }
    }
    fun reload() {
        if(!busy && available) {
            busy=true
            scope.launch {
                try{read();message=null}
                catch(e:CancellationException){throw e}
                catch(e:Exception){snapshot=null;message="Equipment history is unavailable."}
                finally{busy=false}
            }
        }
    }
    BackHandler(enabled=true){if(!busy)back()}
    Screen("Equipment service book","Purchase, warranty and actual service records",action={
        TextButton(onClick=back,enabled=!busy){Text("Back")}
    }) {
        if(!available) {
            Text(if(Demo.on)"Equipment records are disabled in demo mode."
                else "Waiting for the shared equipment registry. Paired phones must not create conflicting local records.",
                color=C.dim,fontSize=T.cap)
        } else {
            if(busy)LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
            message?.let{Text(it,color=C.warn,fontSize=T.cap)}
            val book=snapshot
            if(book==null) {
                if(!busy)OutlinedButton(onClick={reload()}){Text("Reload equipment history")}
            }else{
                val active=book.assets.filter{it.active}
                val open=active.sumOf{book.openIssues(it.assetId).size}
                val warranty=active.count{EquipmentBookPolicy.warranty(it.details,today) in
                    setOf(WarrantyWindow.ENDS_TODAY,WarrantyWindow.ENDS_SOON)}
                GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
                    Text("Your installation",color=C.text,fontSize=20.sp,fontWeight=FontWeight.SemiBold)
                    RowItem("Registered equipment","${active.size} / ${EquipmentKind.values().size}")
                    RowItem("Unresolved issues","$open")
                    RowItem("Recorded warranties ending soon","$warranty")
                    Text("Enter only known details. Warranty dates are reminders, not a guarantee of coverage. This book never alters inverter or battery settings.",color=C.dim,fontSize=T.cap)
                }
                EquipmentKind.values().forEach{kind->
                    val asset=active.singleOrNull{it.kind==kind.name}
                    GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
                        Text(kind.title,color=C.text,fontWeight=FontWeight.SemiBold,fontSize=18.sp)
                        if(asset==null){
                            Text("Not registered",color=C.dim,fontSize=T.cap)
                            OutlinedButton(onClick={assetForm=AssetForm(kind)},enabled=!busy){Text("Register equipment")}
                        }else{
                            Text(asset.details.label,color=C.text,fontSize=18.sp)
                            EquipmentAssetDetails(asset,today)
                            val issues=book.openIssues(asset.assetId)
                            if(issues.isNotEmpty()){
                                Text("${issues.size} unresolved issue(s)",color=C.warn,fontWeight=FontWeight.Medium)
                                issues.forEach{issue->
                                    HorizontalDivider(Modifier.padding(vertical=4.dp))
                                    Text("${issue.date} · ${issue.note}",color=C.text,fontSize=T.cap)
                                    TextButton(onClick={recordForm=RecordForm(asset,issue)},enabled=!busy){Text("Record resolution")}
                                }
                            }else Text("No unresolved issues recorded",color=C.dim,fontSize=T.cap)
                            Button(onClick={recordForm=RecordForm(asset)},enabled=!busy,modifier=Modifier.fillMaxWidth()){
                                Text("Record service or issue")
                            }
                            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                TextButton(onClick={assetForm=AssetForm(kind,asset)},enabled=!busy){Text("Edit details")}
                                TextButton(onClick={assetForm=AssetForm(kind,asset,true)},enabled=!busy){Text("Record replacement")}
                            }
                            EquipmentRecordList(asset,book,historyId==asset.assetId){historyId=if(historyId==asset.assetId)null else asset.assetId}
                        }
                    }
                }
                val retired=book.assets.filterNot{it.active}
                if(retired.isNotEmpty()){
                    Section("Retired equipment")
                    TextButton(onClick={showRetired=!showRetired}){Text(if(showRetired)"Hide retired equipment" else "Show retired equipment (${retired.size})")}
                    if(showRetired)retired.forEach{asset->
                        GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)){
                            Text(asset.details.label,color=C.text,fontWeight=FontWeight.SemiBold)
                            Text("Retired ${asset.retiredOn ?: "date unknown"}",color=C.dim,fontSize=T.cap)
                            EquipmentAssetDetails(asset,today)
                            val issues=book.openIssues(asset.assetId)
                            if(issues.isNotEmpty()){
                                Text("${issues.size} unresolved at retirement",color=C.warn,fontSize=T.cap)
                                issues.forEach{Text("${it.date} · ${it.note}",color=C.text,fontSize=T.cap)}
                            }
                            EquipmentRecordList(asset,book,historyId==asset.assetId){historyId=if(historyId==asset.assetId)null else asset.assetId}
                        }
                    }
                }
                OutlinedButton(onClick={reload()},enabled=!busy){Text("Refresh records")}
            }
        }
    }
    if(available)assetForm?.let{form->
        AssetDetailsDialog(form,today,busy,{assetForm=null},message){details->
            save({
                val old=form.old
                when {
                    old==null -> EquipmentBookRepository.register(form.kind,details)
                    form.replacement -> EquipmentBookRepository.replace(old.assetId,old.revision,details)
                    else -> EquipmentBookRepository.amend(old.assetId,old.revision,details)
                }
            },{assetForm=null})
        }
    }
    if(available)recordForm?.let{form->
        EquipmentRecordDialog(form,today,busy,{recordForm=null},message){kind,date,note,cost->
            save({EquipmentBookRepository.record(form.asset.assetId,form.asset.revision,kind,date,note,cost,form.issue?.id)},
                {recordForm=null})
        }
    }
}

@Composable
private fun EquipmentAssetDetails(asset:EquipmentAssetRow,today:LocalDate){
    val d=asset.details
    RowItem("Installed",d.installedOn ?: "Not recorded")
    RowItem("Purchased",d.purchasedOn ?: "Not recorded")
    RowItem("Purchase amount",d.purchaseCost?.let{"Rs ${BillInput.display(it)}"} ?: "Not recorded")
    val warranty=EquipmentBookPolicy.warranty(d,today)
    RowItem("Recorded warranty end",d.warrantyUntil ?: "Not recorded",when(warranty){
        WarrantyWindow.UNKNOWN->"Add a date from the warranty document"
        WarrantyWindow.EXPIRED->"Recorded date has passed"
        WarrantyWindow.ENDS_TODAY->"Recorded date is today"
        WarrantyWindow.ENDS_SOON->"Within 30 days"
        WarrantyWindow.RECORDED_FUTURE_DATE->"Check the actual warranty terms"
    })
}

@Composable
private fun EquipmentRecordList(asset:EquipmentAssetRow,book:EquipmentBookSnapshot,expanded:Boolean,toggle:()->Unit){
    val rows=book.recordsFor(asset.assetId)
    TextButton(onClick=toggle){Text(if(expanded)"Hide history" else "Service history (${rows.size})")}
    if(expanded){
        if(rows.isEmpty())Text("No service records yet.",color=C.dim,fontSize=T.cap)
        rows.forEach{row->
            HorizontalDivider(Modifier.padding(vertical=4.dp))
            val title=runCatching{EquipmentRecordKind.valueOf(row.type).title}.getOrDefault(row.type)
            Text("${row.date} · $title",fontWeight=FontWeight.Medium,color=C.text,fontSize=T.cap)
            Text(row.note,color=C.text,fontSize=T.cap)
            row.cost?.let{Text("Recorded cost: Rs ${BillInput.display(it)}",color=C.dim,fontSize=T.cap)}
        }
    }
}

@Composable
private fun AssetDetailsDialog(form:AssetForm,today:LocalDate,busy:Boolean,dismiss:()->Unit,
                               error:String?,submit:(EquipmentDetails)->Unit){
    val previous=form.old?.details?.takeUnless{form.replacement}
    var label by remember(form){mutableStateOf(previous?.label ?: form.kind.title)}
    var purchase by remember(form){mutableStateOf(previous?.purchasedOn.orEmpty())}
    var installed by remember(form){mutableStateOf(previous?.installedOn ?: if(form.replacement)today.toString() else "")}
    var warranty by remember(form){mutableStateOf(previous?.warrantyUntil.orEmpty())}
    var price by remember(form){mutableStateOf(previous?.purchaseCost?.let(BillInput::display).orEmpty())}
    var confirmed by remember(form){mutableStateOf(false)}
    var localError by remember(form){mutableStateOf<String?>(null)}
    AlertDialog(onDismissRequest={if(!busy)dismiss()},title={Text(when{
        form.replacement->"Record actual replacement"
        form.old!=null->"Edit equipment details"
        else->"Register ${form.kind.title}"
    })},text={
        Column(Modifier.heightIn(max=490.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
            Text(if(form.replacement)"Use only after replacing the equipment. The previous asset and unresolved issues stay in history. This does not update your electrical settings or reset battery estimates."
                else "Leave unknown dates and amounts blank. Use the purchase or warranty documents.",color=C.dim,fontSize=T.cap)
            OutlinedTextField(label,{label=it.take(80);confirmed=false},label={Text("Equipment name")},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(purchase,{purchase=it.take(10);confirmed=false},label={Text("Purchased (YYYY-MM-DD)")},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(installed,{installed=it.take(10);confirmed=false},label={Text("Installed (YYYY-MM-DD)")},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(warranty,{warranty=it.take(10);confirmed=false},label={Text("Warranty end (YYYY-MM-DD)")},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(price,{price=it.take(24);confirmed=false},label={Text("Purchase price (PKR)")},singleLine=true,enabled=!busy,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth())
            Row(verticalAlignment=Alignment.CenterVertically){
                Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=!busy)
                Text(if(form.replacement)"The replacement has actually been completed." else "These details are correct to the best of my knowledge.",fontSize=T.cap)
            }
            (localError ?: error)?.let{Text(it,color=C.warn,fontSize=T.cap)}
        }
    },confirmButton={TextButton(enabled=confirmed && !busy,onClick={
        val result=runCatching{
            val p=if(price.isBlank())null else BillInput.hundredths(price) ?: kotlin.error("Enter a valid purchase price.")
            EquipmentDetails(label.trim(),purchase.trim().takeIf{it.isNotBlank()},installed.trim().takeIf{it.isNotBlank()},
                warranty.trim().takeIf{it.isNotBlank()},p).validate(today)
        }
        result.onSuccess{localError=null;submit(it)}.onFailure{localError=it.message ?: "Check the details.";confirmed=false}
    }){Text("Confirm and save")}},dismissButton={TextButton(onClick=dismiss,enabled=!busy){Text("Cancel")}})
}

@Composable
private fun EquipmentRecordDialog(form:RecordForm,today:LocalDate,busy:Boolean,dismiss:()->Unit,error:String?,
                                  submit:(EquipmentRecordKind,LocalDate,String,Long?)->Unit){
    var kind by remember(form){mutableStateOf(if(form.issue==null)EquipmentRecordKind.INSPECTION else EquipmentRecordKind.RESOLUTION)}
    var date by remember(form){mutableStateOf(today.toString())}
    var note by remember(form){mutableStateOf("")}
    var cost by remember(form){mutableStateOf("")}
    var confirmed by remember(form){mutableStateOf(false)}
    var localError by remember(form){mutableStateOf<String?>(null)}
    AlertDialog(onDismissRequest={if(!busy)dismiss()},title={Text(if(form.issue==null)"Record service or issue" else "Record issue resolution")},text={
        Column(Modifier.heightIn(max=490.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)){
            Text(form.asset.details.label,fontWeight=FontWeight.Medium)
            if(form.issue!=null){
                Text("Issue: ${form.issue.note}",color=C.warn,fontSize=T.cap)
                Text("Confirm only after the issue has actually been resolved.",color=C.dim,fontSize=T.cap)
            }else EquipmentRecordKind.values().filter{it!=EquipmentRecordKind.RESOLUTION}.forEach{k->
                Row(verticalAlignment=Alignment.CenterVertically){
                    RadioButton(selected=kind==k,onClick={kind=k;confirmed=false},enabled=!busy)
                    Text(k.title)
                }
            }
            OutlinedTextField(date,{date=it.take(10);confirmed=false},label={Text("Actual date (YYYY-MM-DD)")},singleLine=true,enabled=!busy,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(note,{note=it.take(500);confirmed=false},label={Text("What was observed or completed?")},minLines=3,maxLines=5,enabled=!busy,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(cost,{cost=it.take(24);confirmed=false},label={Text("Actual cost (PKR, optional)")},singleLine=true,enabled=!busy,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),modifier=Modifier.fillMaxWidth())
            Row(verticalAlignment=Alignment.CenterVertically){
                Checkbox(checked=confirmed,onCheckedChange={confirmed=it},enabled=!busy)
                Text("This is a real observation or completed action.",fontSize=T.cap)
            }
            (localError ?: error)?.let{Text(it,color=C.warn,fontSize=T.cap)}
        }
    },confirmButton={TextButton(enabled=confirmed && !busy,onClick={
        val result=runCatching{
            val d=EquipmentBookPolicy.actualDate(date.trim(),today) ?: kotlin.error("Enter the actual date.")
            val amount=if(cost.isBlank())null else BillInput.hundredths(cost) ?: kotlin.error("Enter a valid cost.")
            EquipmentRecord("draft",form.asset.assetId,kind,d.toString(),note.trim(),amount,form.issue?.id)
                .validate(form.asset.details,today)
            if(form.issue!=null)require(d>=EquipmentBookPolicy.date(form.issue.date)){"Resolution predates the issue."}
            d to amount
        }
        result.onSuccess{(d,amount)->localError=null;submit(kind,d,note.trim(),amount)}
            .onFailure{localError=it.message ?: "Check the record.";confirmed=false}
    }){Text("Confirm and save")}},dismissButton={TextButton(onClick=dismiss,enabled=!busy){Text("Cancel")}})
}
