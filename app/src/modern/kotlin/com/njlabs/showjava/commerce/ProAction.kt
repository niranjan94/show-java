package com.njlabs.showjava.commerce

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.njlabs.showjava.BuildConfig
import com.njlabs.showjava.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@Composable
fun ReconcileProPurchases() {
    val model: ProViewModel = viewModel()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { model.reconcile() }
}

@Composable
fun ProAction() {
    val model: ProViewModel = viewModel()
    val pro by model.state.collectAsStateWithLifecycle()
    val checking by model.checking.collectAsStateWithLifecycle()
    var showDialog by rememberSaveable { mutableStateOf(false) }

    TextButton(onClick = { showDialog = true }) {
        Text(stringResource(if (pro.active) R.string.pro_active else R.string.pro_title))
    }
    if (!showDialog) return

    val message = if (checking) R.string.pro_checking else when (pro.status) {
        ProStatus.DISABLED -> R.string.pro_disabled
        ProStatus.CHECKING -> R.string.pro_checking
        ProStatus.NO_PURCHASE -> R.string.pro_no_purchase
        ProStatus.PENDING -> R.string.pro_pending
        ProStatus.VERIFIED -> R.string.pro_active
        ProStatus.CHECK_FAILED -> R.string.pro_check_failed
        ProStatus.SAVE_FAILED -> R.string.pro_save_failed
        ProStatus.ACK_FAILED -> R.string.pro_ack_failed
    }
    AlertDialog(
        onDismissRequest = { showDialog = false },
        title = { Text(stringResource(R.string.pro_title)) },
        text = {
            Column(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (pro.active && message != R.string.pro_active) Text(stringResource(R.string.pro_active))
                Text(stringResource(message))
            }
        },
        confirmButton = {
            if (pro.status != ProStatus.DISABLED) {
                TextButton(onClick = model::reconcile, enabled = !checking) {
                    Text(stringResource(R.string.pro_restore))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { showDialog = false }) { Text(stringResource(R.string.pro_close)) }
        },
    )
}

internal class ProViewModel(application: Application) : AndroidViewModel(application) {
    private val configuration = ProConfiguration.parse(BuildConfig.PRO_PRODUCT_ID, BuildConfig.PRO_VERIFIER_URL)
    private val billing = configuration?.let { PlayProBilling(application, ::onPurchaseUpdate) }
    private val entitlement = if (configuration != null && billing != null) {
        val scope = "${application.packageName}\n${configuration.productId}\n${configuration.endpoint}"
        ProEntitlement(
            application.packageName,
            configuration.productId,
            billing,
            HttpsProVerifier(application.packageName, configuration),
            FileProEntitlementStore(application.noBackupFilesDir, scope),
        )
    } else null

    val state = entitlement?.state ?: MutableStateFlow(ProState(active = false, ProStatus.DISABLED)).asStateFlow()
    private val mutableChecking = MutableStateFlow(false)
    val checking = mutableChecking.asStateFlow()
    private var reconcileJob: Job? = null

    fun reconcile() {
        val entitlement = entitlement ?: return
        if (reconcileJob?.isActive == true) return
        reconcileJob = viewModelScope.launch {
            mutableChecking.value = true
            try {
                entitlement.reconcile()
            } finally {
                mutableChecking.value = false
            }
        }
    }

    private fun onPurchaseUpdate(purchases: List<ProPurchase>) {
        viewModelScope.launch { entitlement?.processUpdate(purchases) }
    }

    override fun onCleared() {
        billing?.close()
    }
}
