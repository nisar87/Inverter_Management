package pk.nisar.solarmaster.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pk.nisar.solarmaster.data.AiRepository
import pk.nisar.solarmaster.data.DeviceLinkRepository

/** The AI card now lives on the phone alone: see [PhoneAiPanel]. */
@Composable
fun AiCard() {
    // The AI has one home now: Activity > Service > Learning.
}
