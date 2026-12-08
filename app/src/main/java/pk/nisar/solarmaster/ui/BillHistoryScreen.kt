package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.core.*
import pk.nisar.solarmaster.data.Store
import pk.nisar.solarmaster.data.db.*

@Composable
fun BillHistoryScreen(meter: Int, back: ()->Unit) {
    val rows by remember(meter) { BillRepository.history(meter) }.collectAsState(initial=null)
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<BillRecord?>(null) }
    val name=Store.meterName(meter)
    Screen("$name bills","Confirmed readings and actual billed amounts",action={TextButton(onClick=back){Text("Back")}}) {
        TextButton(onClick={selected=null; editing=true}) { Text("Record a bill") }
        val history=rows
        if (history==null) Text("Loading bill history…",color=C.dim)
        else if (history.isEmpty()) Text("No confirmed bills for $name.",color=C.dim)
        else history.forEach { bill ->
            val d=bill.details
            GCard(Modifier.fillMaxWidth().padding(bottom=8.dp)) {
                Text(d.readingDate,color=C.text)
                Text("${BillInput.display(d.units)} kWh · Rs ${BillInput.display(d.amount)}",color=C.text)
                Text("${d.classification} · Revision ${bill.revision}",color=C.dim)
                TextButton(onClick={selected=bill;editing=true}) { Text("Review bill") }
            }
        }
    }
    if (editing) BillEditor(meter,selected) { editing=false }
}

@Composable
private fun BillEditor(meter: Int, old: BillRecord?, dismiss: ()->Unit) {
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
    var imported by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest={ if (!busy) dismiss() },title={ Text("Review bill · ${Store.meterName(meter)}") },text={
        Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("Check the physical meter and printed figures. Saving a historical bill leaves current meter allowances unchanged.")
            if (old==null) TextButton(onClick={paste=!paste}) { Text("Import labelled bill text") }
            if (paste) {
                OutlinedTextField(text,{text=it.take(65536)},label={Text("Paste labelled lines, e.g. Billed units: 85")})
                TextButton(onClick={
                    val values=BillInput.extract(text)
                    if (values.isEmpty()) message="No recognized fields. Enter the printed values below."
                    else { fields.putAll(values); imported=true; message="Review the imported values before saving." }
                    text="";paste=false
                }) { Text("Read fields locally") }
            }
            BillInput.labels.forEachIndexed { index,label ->
                OutlinedTextField(fields[label].orEmpty(),{fields[label]=it.take(32)},singleLine=true,
                    enabled=!busy && !(old!=null && index==0),label={Text(label+when(index){
                        0 -> " (YYYY-MM-DD)"
                        1 -> " (kWh)"
                        2 -> " (PKR)"
                        else -> " (optional)"
                    })})
            }
            Text("Classification on this bill",color=C.dim)
            Row { listOf("Unknown","Protected","Unprotected").forEach { value ->
                TextButton(onClick={status=value}) { Text(if (status==value) "✓ $value" else value) }
            } }
            if (message.isNotEmpty()) Text(message,color=C.warn)
        }
    },confirmButton={ TextButton(enabled=!busy,onClick={
        val input=fields.toMap()
        busy=true
        scope.launch {
            try {
                val details=BillInput.review(input,status,MeterAccounting.date(System.currentTimeMillis()))
                withContext(Dispatchers.IO) { BillRepository.save(meter,details,old?.id,imported); MeterRepository.refresh() }
                dismiss()
            } catch(e:Exception) { message=e.message ?: "Could not save bill." }
            finally { busy=false }
        }
    }) { Text("Confirm and save") } },dismissButton={TextButton(enabled=!busy,onClick=dismiss){Text("Cancel")}})
}
