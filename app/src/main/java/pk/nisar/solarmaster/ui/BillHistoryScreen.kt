package pk.nisar.solarmaster.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.BillCameraFiles
import pk.nisar.solarmaster.core.IescoBillQr
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.android.gms.code.scanner.GmsBarcodeScannerOptions
import com.google.android.gms.code.scanner.GmsBarcodeScanning
import pk.nisar.solarmaster.data.BillScanException
import pk.nisar.solarmaster.data.BillScanner
import pk.nisar.solarmaster.data.LocalBillScan
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.DeviceLinkRepository
import pk.nisar.solarmaster.data.ProductAnalysis
import pk.nisar.solarmaster.data.SharedFinanceRepository
import pk.nisar.solarmaster.data.FinanceReceipt
import pk.nisar.solarmaster.core.finance.*
import pk.nisar.solarmaster.ui.quality.BillFinanceOverview
import pk.nisar.solarmaster.ui.quality.financePkr
import pk.nisar.solarmaster.data.db.*

private data class ReviewedBillRoute(val key:BillIdentityKey,val association:Int?,val route:BillRoute)

@Composable
fun BillHistoryScreen(meter: Int, back: ()->Unit) {
    if(Demo.on) {
        Screen("Bills","Demo · no private bills or scanning",action={TextButton(onClick=back){Text("Back")}}) {
            Text("Bill scanning and saving are unavailable in demo mode.",color=C.dim)
        }
        return
    }
    val rows by remember(meter) { BillRepository.history(meter) }.collectAsState(initial=null)
    var editing by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf<BillRecord?>(null) }
    val name=Store.meterName(meter)
    Screen("$name bills","Confirmed readings and actual billed amounts",action={TextButton(onClick=back){Text("Back")}}) {
        Button(onClick={selected=null; editing=true},modifier=Modifier.fillMaxWidth()) { Text("Add or scan a bill") }
        val history=rows
        val financeLink by DeviceLinkRepository.state.collectAsState()
        val financeVersion by Store.version.collectAsState()
        // Linked screens read the same server-validated estimate. Neither
        // master nor viewer invokes the local tariff engine from the UI.
        val member=DeviceLinkRepository.member
        val configured=DeviceLinkRepository.configured
        var receipt by remember(meter,member){mutableStateOf<FinanceReceipt?>(null)}
        var tick by remember{mutableIntStateOf(0)}
        LaunchedEffect(member,configured,meter,financeLink.status?.generation,financeLink.status?.you){
            receipt=null
            if(!member || !configured)return@LaunchedEffect
            while(true){
                receipt=withContext(Dispatchers.IO){SharedFinanceRepository.pull()}
                delay(30_000)
            }
        }
        LaunchedEffect(member){
            if(!member)return@LaunchedEffect
            while(true){delay(1000);tick++}
        }
        val shared=remember(receipt,financeLink,financeVersion,tick,member,meter){
            receipt?.current()?.takeIf{member && it.fence.meter==meter}
        }
        val financeAllowed=ProductAnalysis.allowed() && BillIdentityRepository.standalone()
        if(financeAllowed) {
            val review=remember(meter,history,financeLink,financeVersion) {
                history?.let { records -> BillFinancialHistory.review(meter,
                    MeterAccounting.date(System.currentTimeMillis()),
                    records.map { RecordedBill(it.meter,it.revision,it.details) }) }
            }
            val examples=remember { IescoReferenceExamples.examples() }
            BillFinanceOverview(review,projection=null,reference=examples)
        } else BillFinanceOverview(null,null,sharedPending=true,sharedProjection=shared)
        if(member && configured){
            val master=remember(financeLink,financeVersion,tick){
                DeviceLinkRepository.mayRunAutonomous()
            }
            LinkedBillingSetupCard(meter,history?.firstOrNull(),master)
        }
        if(history==null) Text("Loading bill history…",color=C.dim)
        else if(history.isEmpty()) Text("No confirmed bills for $name.",color=C.dim)
        else history.forEach { bill ->
            val d=bill.details
            GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)) {
                Text("Reading ${d.readingDate}",color=C.dim,fontSize=T.cap)
                Text(financePkr(d.amount),color=C.text,fontSize=T.title,fontWeight=FontWeight.SemiBold)
                Text("${BillInput.display(d.units)} kWh · actual billed energy",color=C.text,fontSize=T.body)
                Text("${d.classification} · Revision ${bill.revision}",color=C.dim,fontSize=T.cap)
                Text(when(bill.provenance) {
                    "confirmed_pdf_ocr" -> "Confirmed PDF scan"
                    "confirmed_image_ocr" -> "Confirmed photo scan"
                    "confirmed_text" -> "Confirmed text import"
                    else -> "Confirmed entry"
                },color=C.dim,fontSize=T.cap)
                // CP1-07: what became of this bill on the installation: never shown as confirmed before the server acknowledged it.
                if(member){
                    var status by remember(bill.id,tick){mutableStateOf<pk.nisar.solarmaster.data.BillAuthority.Status?>(null)}
                    LaunchedEffect(bill.id,tick/30){status=withContext(Dispatchers.IO){runCatching{DeviceLinkRepository.billStatus(bill.id, bill.meter)}.getOrNull()}}
                    val scope=rememberCoroutineScope()
                    when(status){
                        pk.nisar.solarmaster.data.BillAuthority.Status.CONFIRMED->Text("Recorded for every phone",color=C.dim,fontSize=T.cap)
                        pk.nisar.solarmaster.data.BillAuthority.Status.PENDING->Text("Waiting to be recorded on the installation",color=C.warn,fontSize=T.cap)
                        pk.nisar.solarmaster.data.BillAuthority.Status.REJECTED->Text("The installation did not accept this bill. Review it.",color=C.warn,fontSize=T.cap)
                        pk.nisar.solarmaster.data.BillAuthority.Status.NEEDS_REVIEW->{
                            Text("Confirmed under an earlier controller or before this phone joined. It is not shared until you review it here.",color=C.warn,fontSize=T.cap)
                            if(DeviceLinkRepository.mayDecide())TextButton(onClick={scope.launch(Dispatchers.IO){pk.nisar.solarmaster.data.BillAuthority.adopt(bill.id, bill.meter);tick++}}){
                                Text("I have checked this bill: share it")
                            }
                        }
                        else->Unit
                    }
                }
                TextButton(onClick={selected=bill;editing=true}) { Text("Review bill") }
            }
        }
    }
    if(editing) BillEditor(meter,selected){editing=false;selected=null}
}

/** With no selected meter this is the primary scan-either-bill flow. Existing bills can be corrected
 * only from their revision history. Never route a new bill by the screen from which scanning started. */
@Composable
internal fun BillEditor(meter:Int?, old:BillRecord?, dismiss:()->Unit) {
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    val fields=remember{mutableStateMapOf<String,String>().apply {
        old?.details?.let { d ->
            put("Reading date",d.readingDate)
            val amounts=listOf(d.units,d.amount,d.previous,d.current,d.fpa,d.taxes,d.fees,d.subsidy)
            BillInput.labels.drop(1).zip(amounts).forEach{(label,value)->if(value!=null)put(label,BillInput.display(value))}
        }
    }}
    var status by remember{mutableStateOf(old?.details?.classification ?: "Unknown")}
    var paste by remember{mutableStateOf(false)}
    var text by remember{mutableStateOf("")}
    var provenance by remember{mutableStateOf<String?>(null)}
    var message by remember{mutableStateOf("")}
    var scanWarnings by remember{mutableStateOf<List<String>>(emptyList())}
    var ambiguous by remember{mutableStateOf<Set<String>>(emptySet())}
    var busy by remember{mutableStateOf(false)}
    var checked by remember{mutableStateOf(false)}
    var optional by remember{mutableStateOf(old!=null)}
    val identityFields=remember{mutableStateMapOf<String,String>()}
    val identityKey=BillIdentity.key(identityFields.toMap())
    var association by remember{mutableStateOf<Int?>(null)}
    var associationChecked by remember{mutableStateOf(false)}
    var routeRefresh by remember{mutableIntStateOf(0)}
    var reviewed by remember{mutableStateOf<ReviewedBillRoute?>(null)}
    LaunchedEffect(identityKey,association,routeRefresh,old) {
        val key=identityKey
        val slot=association
        reviewed=if(old==null && key!=null) ReviewedBillRoute(key,slot,
            withContext(Dispatchers.IO){BillIdentityRepository.preview(key,slot)}) else null
    }
    val route=reviewed?.takeIf{it.key==identityKey && it.association==association}?.route
    var pendingCamera by rememberSaveable{mutableStateOf<String?>(null)}
    var captured by rememberSaveable{mutableStateOf<String?>(null)}
    var preview by remember{mutableStateOf<Bitmap?>(null)}
    var crop by remember{mutableStateOf(BillPhotoCrop())}
    LaunchedEffect(captured) {
        preview=null;crop=BillPhotoCrop()
        val name=captured
        if(name!=null) {
            val bmp=withContext(Dispatchers.IO){runCatching{
                val file=BillCameraFiles.file(context,name) ?: error("Photo unavailable")
                BillScanner.preview(file)
            }.getOrNull()}
            if(captured==name) {
                preview=bmp
                if(bmp==null){BillCameraFiles.delete(context,name);captured=null;message="Photo unavailable or too large. Please retake."}
            }
        }
    }
    fun clearPhoto() {
        BillCameraFiles.delete(context,captured);captured=null;preview=null
    }
    fun closeEditor() {
        clearPhoto();BillCameraFiles.delete(context,pendingCamera);pendingCamera=null;dismiss()
    }
    fun clearDraft() {
        checked=false;associationChecked=false;association=null;reviewed=null
        fields.clear();identityFields.clear()
        status="Unknown";provenance=null;ambiguous=emptySet();scanWarnings=emptyList()
        optional=false;paste=false;text=""
    }
    fun applyScan(scan:LocalBillScan) {
        if(Demo.on)return
        scanWarnings=scan.draft.warnings
        if(scan.draft.recognizedIesco) {
            fields.putAll(scan.draft.fields);identityFields.putAll(scan.draft.identity)
            status=scan.draft.classification ?: "Unknown"
            provenance=scan.source.provenance;ambiguous=scan.draft.ambiguous
            optional=(fields.keys+ambiguous).any{it in BillInput.labels.drop(3)}
            message="Bill read. Check the account identifiers and printed figures."
        } else message="Could not recognize the bill. Retake the photo or enter its printed values."
    }
    fun scanUri(uri:Uri,trim:BillPhotoCrop=BillPhotoCrop(),photoName:String?=null) {
        if(busy || Demo.on || old!=null)return
        busy=true;clearDraft();message="Reading the bill on this phone…"
        scope.launch {
            try{applyScan(runInterruptible(Dispatchers.IO){BillScanner.scan(context,uri,trim)})}
            catch(e:CancellationException){throw e}
            catch(e:BillScanException){message=e.message ?: "Scan unavailable."}
            catch(e:Exception){message="Scan unavailable. Retake or enter the printed values."}
            finally{
                if(photoName!=null){BillCameraFiles.delete(context,photoName);if(captured==photoName){captured=null;preview=null}}
                busy=false
            }
        }
    }
    val camera=rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()){success->
        val name=pendingCamera;pendingCamera=null
        if(name!=null) {
            if(success && !Demo.on && BillCameraFiles.file(context,name)?.length()?.let{it>0}==true) {
                clearPhoto();captured=name
            } else {BillCameraFiles.delete(context,name);message="No photo captured. You can try again."}
        }
    }
    fun takePhoto() {
        if(busy || pendingCamera!=null || Demo.on || old!=null)return
        clearPhoto();clearDraft();message=""
        try{
            val name=BillCameraFiles.create(context);pendingCamera=name
            camera.launch(BillCameraFiles.uri(context,name))
        }catch(e:Exception){
            BillCameraFiles.delete(context,pendingCamera);pendingCamera=null
            message="Camera unavailable. Choose a saved photo or PDF instead."
        }
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){uri->
        if(uri!=null && !busy && !Demo.on && old==null){clearPhoto();scanUri(uri)}
    }
    val activity=LocalContext.current
    fun scanQr() {
        if(busy || Demo.on || old!=null)return
        clearPhoto();clearDraft();message=""
        val options=GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(activity,options).startScan()
            .addOnSuccessListener{code->
                val draft=code.rawValue?.let(IescoBillQr::parse)
                if(draft==null){message="That QR is not an IESCO electricity bill QR.";return@addOnSuccessListener}
                fields.putAll(draft.fields);identityFields.putAll(draft.identity)
                fields.putIfAbsent("Reading date",MeterAccounting.date(System.currentTimeMillis()).toString())
                BillIdentity.normalize(BillIdentity.CONSUMER,identityFields[BillIdentity.CONSUMER].orEmpty())?.let{c->
                    val serial=Store.s("bill_serial_"+c,"")
                    if(serial.isNotBlank())identityFields[BillIdentity.SERIAL]=serial
                }
                status="Unknown";provenance="confirmed_text";ambiguous=draft.ambiguous;scanWarnings=draft.warnings
                message=if(identityFields[BillIdentity.SERIAL].isNullOrBlank())"Bill read. Type the meter number once from the meter or bill. The app remembers it." else "Bill read. Check the amount against the paper bill."
            }
            .addOnFailureListener{message="The scanner could not start. Check that Google Play services is up to date, then try again."}
    }
    val canRoute=route!=null && route.slot!=null && route.status in setOf(BillRouteStatus.MATCHED,BillRouteStatus.REGISTER) &&
        (!route.existingHistory || associationChecked)
    val maySave=BillIdentityRepository.mayRecord() && (old!=null || (identityKey!=null && canRoute))
    AlertDialog(onDismissRequest={if(!busy && pendingCamera==null)closeEditor()},
        title={Text(if(old!=null)"Review bill · ${Store.meterName(old.meter)}" else "Scan either electricity bill")},text={
        Column(Modifier.heightIn(max=520.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            if(old==null) {
                if(captured==null) {
                    Button(onClick={scanQr()},enabled=!busy && !Demo.on,modifier=Modifier.fillMaxWidth()){
                        Text("Scan bill QR")
                    }
                    Text("Point the camera at the QR code printed on the bill. Nothing is uploaded.",color=C.dim,fontSize=T.cap)
                } else {
                    val name=captured
                    val image=preview
                    if(name!=null && image!=null) BillPhotoReview(image,crop,{crop=it},
                        usePhoto={
                            try{scanUri(BillCameraFiles.uri(context,name),crop,name)}
                            catch(e:Exception){clearPhoto();message="Photo unavailable. Retake it."}
                        },retake={takePhoto()},cancel={clearPhoto()},enabled=!busy)
                    else LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                }
                                TextButton(onClick={paste=!paste},enabled=!busy && captured==null && pendingCamera==null){
                    Text("Paste bill text instead")
                }
            }
            if(busy)LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
            if(paste){
                OutlinedTextField(text,{text=it.take(65536)},label={Text("Paste labelled bill lines")},enabled=!busy)
                TextButton(onClick={
                    val values=BillInput.extract(text)
                    clearDraft();fields.putAll(values)
                    provenance=if(values.isEmpty())null else "confirmed_text"
                    message=if(values.isEmpty())"No recognized fields. Enter the printed values below." else "Review the imported values."
                },enabled=!busy){Text("Read fields locally")}
            }
            if(message.isNotEmpty())Text(message,color=C.warn,fontSize=T.cap)
            scanWarnings.forEach{Text(it,color=C.warn,fontSize=T.cap)}
            if(old==null && captured==null) {
                Text("Identify the meter",color=C.text,fontWeight=FontWeight.SemiBold)
                BillIdentity.labels.forEach{label->
                    val raw=identityFields[label].orEmpty()
                    OutlinedTextField(raw,{identityFields[label]=it.take(48);checked=false;associationChecked=false;association=null},
                        label={Text(label)},singleLine=true,modifier=Modifier.fillMaxWidth(),enabled=!busy,
                        isError=(raw.isNotBlank() && BillIdentity.normalize(label,raw)==null) || (raw.isBlank() && label in ambiguous))
                }
                val target=route?.slot?.let{Store.meterName(it)} ?: "meter account"
                when(route?.status){
                    BillRouteStatus.MATCHED -> Text("Recognized: $target · account ending ${identityKey?.consumerSuffix.orEmpty()}",color=C.batt,fontSize=T.cap)
                    BillRouteStatus.REGISTER -> {
                        Text("New account ending ${identityKey?.consumerSuffix.orEmpty()}. Register as $target.",color=C.text,fontSize=T.cap)
                        if(route.existingHistory)Row(verticalAlignment=Alignment.CenterVertically){
                            Checkbox(checked=associationChecked,onCheckedChange={associationChecked=it;checked=false},enabled=!busy)
                            Text("I verified the printed meter serial belongs to this existing meter's history.",fontSize=T.cap)
                        }else Text("This creates a bill account only, not an active-meter selection.",color=C.dim,fontSize=T.cap)
                    }
                    BillRouteStatus.NEEDS_ASSOCIATION -> {
                        Text("Existing meter history needs a one-time account match. Compare the printed meter serial with the safely visible physical serial. Never open a meter enclosure.",color=C.warn,fontSize=T.cap)
                        if(meter!=null)OutlinedButton(onClick={association=meter;checked=false;associationChecked=false},enabled=!busy){
                            Text("Associate with ${Store.meterName(meter)}")
                        }else Text("Open the matching meter's Bill history to confirm the association.",color=C.dim,fontSize=T.cap)
                    }
                    BillRouteStatus.CONFLICT -> {
                        Text("Identifiers conflict with a registered account or meter replacement. Verify the printed numbers; no automatic reassignment.",color=C.warn,fontSize=T.cap)
                        if(association!=null)TextButton(onClick={association=null;associationChecked=false;checked=false},enabled=!busy){Text("Clear proposed association")}
                    }
                    BillRouteStatus.FULL -> Text("Both meter accounts are registered. A different account cannot be assigned automatically.",color=C.warn,fontSize=T.cap)
                    BillRouteStatus.SHARED_PENDING -> Text("Only the controller phone can record bills for this installation. Open this bill on the controller phone; nothing was saved here.",color=C.warn,fontSize=T.cap)
                    BillRouteStatus.UNAVAILABLE -> Text("Account registry unavailable. Try again.",color=C.warn,fontSize=T.cap)
                    else -> Text(if(identityKey==null)"All three identifiers must be readable or corrected." else "Checking account identity…",color=C.dim,fontSize=T.cap)
                }
            }
            if(captured==null) {
                @Composable fun Field(label:String,index:Int){
                    val hint=when(index){0->" (YYYY-MM-DD)";1->" (kWh)";2->" (PKR)";else->" (optional)"}
                    val value=fields[label].orEmpty()
                    OutlinedTextField(value,{fields[label]=it.take(32);checked=false},singleLine=true,
                        modifier=Modifier.fillMaxWidth(),enabled=!busy && !(old!=null && index==0),
                        label={Text(label+hint)},isError=label in ambiguous && value.isBlank(),
                        supportingText=if(label in ambiguous && value.isBlank())({Text("Conflicting scan values; enter printed figure.")})else null)
                }
                BillInput.labels.take(3).forEachIndexed{i,label->Field(label,i)}
                Text("Classification on this bill",color=C.text,fontWeight=FontWeight.SemiBold)
                listOf("Unknown","Protected","Unprotected").forEach{value->
                    Row(verticalAlignment=Alignment.CenterVertically){
                        RadioButton(selected=status==value,onClick={status=value;checked=false},enabled=!busy)
                        Text(value,color=C.text)
                    }
                }
                TextButton(onClick={optional=!optional}){Text(if(optional)"Hide readings and charge details" else "Readings and charge details")}
                if(optional)BillInput.labels.drop(3).forEachIndexed{i,label->Field(label,i+3)}
                Text("Saving a bill does not select the active meter or reset its consumption allowance.",color=C.dim,fontSize=T.cap)
                Row(verticalAlignment=Alignment.CenterVertically){
                    Checkbox(checked=checked,onCheckedChange={checked=it},enabled=!busy)
                    Text("I checked the account identifiers and all values against the printed bill.",fontSize=T.cap)
                }
            }
        }
    },confirmButton={TextButton(enabled=!busy && checked && maySave && captured==null && pendingCamera==null && !Demo.on,onClick={
        val input=fields.toMap();val classification=status;val source=provenance
        val key=identityKey;val expected=route;val linkSlot=association;val physicalVerified=associationChecked
        busy=true
        scope.launch {
            try{
                val details=BillInput.review(input,classification,MeterAccounting.date(System.currentTimeMillis()))
                withContext(Dispatchers.IO){
                    check(!Demo.on){"Demo mode cannot save bills."}
                    if(old==null)BillIdentity.normalize(BillIdentity.CONSUMER,identityFields[BillIdentity.CONSUMER].orEmpty())?.let{c->
                        BillIdentity.normalize(BillIdentity.SERIAL,identityFields[BillIdentity.SERIAL].orEmpty())?.let{Store.set("bill_serial_"+c,identityFields[BillIdentity.SERIAL].orEmpty().trim())}
                    }
                    if(old!=null)BillRepository.save(old.meter,details,old.id,source!=null,importProvenance=source)
                    else BillIdentityRepository.save(requireNotNull(key),requireNotNull(expected),linkSlot,physicalVerified,details,source)
                    MeterRepository.refresh()
                }
                closeEditor()
            }catch(e:CancellationException){throw e}
            catch(e:Exception){message=e.message ?: "Could not save bill.";checked=false;routeRefresh++}
            finally{busy=false}
        }
    }){Text("Confirm and save")}},dismissButton={TextButton(enabled=!busy && pendingCamera==null,onClick={closeEditor()}){Text("Cancel")}})
}
