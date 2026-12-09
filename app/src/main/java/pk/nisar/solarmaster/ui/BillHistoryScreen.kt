package pk.nisar.solarmaster.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.BillScanException
import pk.nisar.solarmaster.data.BillScanner
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*

@Composable
fun BillHistoryScreen(meter: Int, back: ()->Unit) {
    if(Demo.on) {
        Screen("Bills","Demo · no private bills or scanning",action={TextButton(onClick=back){Text("Back")}}) {
            Text("Bill scanning and saving are unavailable in demo mode.",color=C.dim)
        }
        return
    }
    val rows by remember(meter) { BillRepository.history(meter) }.collectAsState(initial=null)
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<BillRecord?>(null) }
    val name=Store.meterName(meter)
    Screen("$name bills","Confirmed readings and actual billed amounts",action={TextButton(onClick=back){Text("Back")}}) {
        Button(onClick={selected=null; editing=true},modifier=Modifier.fillMaxWidth()) { Text("Add or scan a bill") }
        val history=rows
        if (history==null) Text("Loading bill history…",color=C.dim)
        else if (history.isEmpty()) Text("No confirmed bills for $name.",color=C.dim)
        else history.forEach { bill ->
            val d=bill.details
            GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)) {
                Text(d.readingDate,color=C.text)
                Text("${BillInput.display(d.units)} kWh · Rs ${BillInput.display(d.amount)}",color=C.text)
                Text("${d.classification} · Revision ${bill.revision}",color=C.dim)
                val source=when(bill.provenance) {
                    "confirmed_pdf_ocr" -> "Confirmed PDF scan"
                    "confirmed_image_ocr" -> "Confirmed photo scan"
                    "confirmed_text" -> "Confirmed text import"
                    else -> "Confirmed entry"
                }
                Text(source,color=C.dim,fontSize=T.cap)
                TextButton(onClick={selected=bill;editing=true}) { Text("Review bill") }
            }
        }
    }
    if (editing) BillEditor(meter,selected) { editing=false }
}

@Composable
private fun BillEditor(meter: Int, old: BillRecord?, dismiss: ()->Unit) {
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    val fields=remember { mutableStateMapOf<String,String>().apply {
        old?.details?.let { d ->
            put("Reading date",d.readingDate)
            val amounts=listOf(d.units,d.amount,d.previous,d.current,d.fpa,d.taxes,d.fees,d.subsidy)
            BillInput.labels.drop(1).zip(amounts).forEach { (label,value) -> if(value!=null) put(label,BillInput.display(value)) }
        }
    } }
    var status by remember { mutableStateOf(old?.details?.classification ?: "Unknown") }
    var paste by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var provenance by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var scanWarnings by remember { mutableStateOf<List<String>>(emptyList()) }
    var ambiguous by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var checked by remember { mutableStateOf(false) }
    var optional by remember { mutableStateOf(old!=null) }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && !busy && !Demo.on && old==null) {
            busy=true
            checked=false
            fields.clear()
            status="Unknown"
            provenance=null
            ambiguous=emptySet()
            scanWarnings=emptyList()
            message="Reading the bill on this phone…"
            scope.launch {
                try {
                    val scan=runInterruptible(Dispatchers.IO) { BillScanner.scan(context,uri) }
                    if(!Demo.on) {
                        if(scan.draft.recognizedIesco) {
                            // A new scan replaces the draft, so earlier OCR values cannot fill gaps in it.
                            fields.clear()
                            fields.putAll(scan.draft.fields)
                            status=scan.draft.classification ?: "Unknown"
                            provenance=scan.source.provenance
                            ambiguous=scan.draft.ambiguous
                            scanWarnings=scan.draft.warnings
                            optional=(fields.keys+ambiguous).any{it in BillInput.labels.drop(3)}
                            message="Read ${scan.draft.fields.size} fields. Verify against the original bill."
                        } else {
                            fields.clear()
                            status="Unknown"
                            provenance=null
                            ambiguous=emptySet()
                            scanWarnings=scan.draft.warnings
                            message="Layout not recognized. Enter the printed values manually."
                        }
                    }
                } catch(e:CancellationException) { throw e }
                catch(e:BillScanException) { message=e.message ?: "Scan unavailable." }
                catch(e:Exception) { message="Scan unavailable. Try a clearer file or manual entry." }
                finally { busy=false }
            }
        }
    }
    AlertDialog(onDismissRequest={ if (!busy) dismiss() },title={ Text("Review bill · ${Store.meterName(meter)}") },text={
        Column(Modifier.heightIn(max=520.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("Check the printed meter and values. Saving a historical bill does not change the active meter or its allowance.",fontSize=T.cap)
            if (old==null) {
                OutlinedButton(onClick={picker.launch(arrayOf("application/pdf","image/*"))},
                    enabled=!busy && !Demo.on,modifier=Modifier.fillMaxWidth()) { Text("Scan PDF or photo") }
                Text("English-labelled IESCO bill · one page · on-device OCR. No image is uploaded by Solar Master; the OCR SDK may send diagnostic metrics.",color=C.dim,fontSize=T.cap)
                TextButton(onClick={paste=!paste},enabled=!busy) { Text("Import labelled text instead") }
            }
            if (busy) LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
            if (paste) {
                OutlinedTextField(text,{text=it.take(65536)},label={Text("Paste labelled bill lines")},enabled=!busy)
                TextButton(onClick={
                    val values=BillInput.extract(text)
                    fields.clear(); fields.putAll(values)
                    provenance=if(values.isEmpty()) null else "confirmed_text"
                    checked=false; status="Unknown"; ambiguous=emptySet(); scanWarnings=emptyList()
                    message=if(values.isEmpty()) "No recognized fields. Enter the printed values below." else "Review the imported values."
                    text="";paste=false
                },enabled=!busy) { Text("Read fields locally") }
            }
            if (message.isNotEmpty()) Text(message,color=C.warn,fontSize=T.cap)
            scanWarnings.forEach { Text(it,color=C.warn,fontSize=T.cap) }

            @Composable fun Field(label: String,index:Int) {
                val hint=when(index){0->" (YYYY-MM-DD)";1->" (kWh)";2->" (PKR)";else->" (optional)"}
                val value=fields[label].orEmpty()
                OutlinedTextField(value,{fields[label]=it.take(32);checked=false},singleLine=true,
                    modifier=Modifier.fillMaxWidth(),enabled=!busy && !(old!=null && index==0),
                    label={Text(label+hint)},isError=label in ambiguous && value.isBlank(),
                    supportingText=if(label in ambiguous && value.isBlank()) ({Text("Conflicting scan values; enter printed figure.")}) else null)
            }
            BillInput.labels.take(3).forEachIndexed { i,label -> Field(label,i) }
            Text("Classification on this bill",color=C.text,fontWeight=FontWeight.SemiBold)
            listOf("Unknown","Protected","Unprotected").forEach { value ->
                Row(verticalAlignment=Alignment.CenterVertically) {
                    RadioButton(selected=status==value,onClick={status=value;checked=false},enabled=!busy)
                    Text(value,color=C.text)
                }
            }
            TextButton(onClick={optional=!optional}) { Text(if(optional) "Hide readings and charge details" else "Readings and charge details") }
            if(optional) BillInput.labels.drop(3).forEachIndexed { i,label->Field(label,i+3) }
            Row(verticalAlignment=Alignment.CenterVertically) {
                Checkbox(checked=checked,onCheckedChange={checked=it},enabled=!busy)
                Text("I checked the physical meter and all values against the printed bill.",fontSize=T.cap)
            }
        }
    },confirmButton={ TextButton(enabled=!busy && checked && !Demo.on,onClick={
        val input=fields.toMap()
        val classification=status
        val source=provenance
        busy=true
        scope.launch {
            try {
                val details=BillInput.review(input,classification,MeterAccounting.date(System.currentTimeMillis()))
                withContext(Dispatchers.IO) {
                    check(!Demo.on) { "Demo mode cannot save bills." }
                    BillRepository.save(meter,details,old?.id,source!=null,importProvenance=source)
                    MeterRepository.refresh()
                }
                dismiss()
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { message=e.message ?: "Could not save bill."; checked=false }
            finally { busy=false }
        }
    }) { Text("Confirm and save") } },dismissButton={TextButton(enabled=!busy,onClick=dismiss){Text("Cancel")}})
}
