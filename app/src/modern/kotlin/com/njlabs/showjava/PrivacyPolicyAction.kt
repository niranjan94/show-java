package com.njlabs.showjava

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

@Composable
internal fun PrivacyPolicyAction() {
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.privacy_policy)
    TextButton(onClick = { open = true }) { Text(title) }
    if (!open) return

    val context = LocalContext.current
    val unavailable = stringResource(R.string.privacy_policy_unavailable)
    val policy by produceState<String?>(null, context, unavailable) {
        value = withContext(Dispatchers.IO) {
            try {
                context.assets.open("privacy-policy.txt").bufferedReader().use { reader ->
                    reader.readText().substringAfter('\n').trimStart()
                }
            } catch (_: IOException) {
                unavailable
            }
        }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = {
            policy?.let {
                Text(it, modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()))
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.privacy_policy_close)) }
        },
    )
}
