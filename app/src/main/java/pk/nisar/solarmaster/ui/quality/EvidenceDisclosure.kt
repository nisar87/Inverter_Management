package pk.nisar.solarmaster.ui.quality

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/** An accessible, explicitly expanded/collapsed evidence action.
 * Retains the caller's existing state and callback; no repository work. */
@Composable
internal fun EvidenceDisclosure(expanded:Boolean, showLabel:String, hideLabel:String, onToggle:()->Unit) {
    TextButton(onClick=onToggle, modifier=Modifier.heightIn(min=48.dp).semantics {
        stateDescription=if(expanded) "Expanded" else "Collapsed"
    }) { Text(if(expanded)hideLabel else showLabel) }
}
