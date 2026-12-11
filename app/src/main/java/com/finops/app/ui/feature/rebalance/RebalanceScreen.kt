package com.finops.app.ui.feature.rebalance

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.finops.app.domain.calculator.RebalanceLine
import com.finops.app.domain.calculator.RebalanceMode
import com.finops.app.domain.model.Holding
import com.finops.app.domain.model.TransactionSide
import com.finops.app.ui.common.formatPercent
import com.finops.app.ui.common.money
import com.finops.app.ui.designsystem.Caption
import com.finops.app.ui.designsystem.LoadingBox
import com.finops.app.ui.designsystem.MessageBox
import com.finops.app.ui.designsystem.SectionCard
import com.finops.app.ui.designsystem.gainLossColor
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RebalanceScreen(
    onBack: () -> Unit,
    onOrder: (portfolioId: Long, assetId: Long, side: TransactionSide, quantity: Int) -> Unit,
    vm: RebalanceViewModel = hiltViewModel(),
) {
    val state by vm.uiState.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.form.message) {
        state.form.message?.let { snackbar.showSnackbar(it); vm.onMessageShown() }
    }
    val d = state.detail

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = { Text("Rééquilibrer" + (d?.portfolio?.name?.let { " · $it" } ?: "")) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Retour") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                state.loading || (d != null && state.form.targets == null) -> LoadingBox()
                d == null -> MessageBox("Portefeuille introuvable")
                d.holdings.isEmpty() -> MessageBox("Aucune position ouverte à rééquilibrer")
                else -> LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item { TargetsCard(state, d.holdings, vm) }
                    item { SimulationCard(state, vm) }
                    state.plan?.let { plan ->
                        item {
                            SectionCard(title = "Ordres") {
                                if (plan.orders.isEmpty()) {
                                    Caption("Rien à faire : le portefeuille est déjà au plus près de la cible (parts entières).")
                                }
                                plan.orders.forEachIndexed { i, line ->
                                    if (i > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp))
                                    OrderRow(line) {
                                        val side = if (line.shares > 0) TransactionSide.BUY else TransactionSide.SELL
                                        onOrder(vm.portfolioId, line.asset.id, side, abs(line.shares))
                                    }
                                }
                                if (plan.orders.isNotEmpty()) {
                                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                                    Caption("Appuyez sur un ordre pour saisir la transaction une fois passée.")
                                }
                                if (plan.leftoverEur > 0.005) {
                                    Caption("Reste non investi : ${plan.leftoverEur.money("EUR")}", Modifier.padding(top = 4.dp))
                                }
                            }
                        }
                        item {
                            SectionCard(title = "Répartition après opération") {
                                plan.lines.forEach { l -> AfterRow(l) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TargetsCard(state: RebalanceUiState, holdings: List<Holding>, vm: RebalanceViewModel) {
    val targets = state.form.targets.orEmpty()
    SectionCard(title = "Répartition cible") {
        holdings.forEach { h ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(h.asset.symbol.ticker, style = MaterialTheme.typography.bodyLarge)
                    Caption("${h.asset.name} · actuel ${((state.currentWeights[h.asset.id] ?: 0.0) * 100).formatPercent()}")
                }
                Spacer(Modifier.width(12.dp))
                OutlinedTextField(
                    value = targets[h.asset.id].orEmpty(),
                    onValueChange = { vm.setTarget(h.asset.id, it) },
                    singleLine = true,
                    suffix = { Text("%") },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(textAlign = TextAlign.End),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.width(96.dp),
                )
            }
        }
        val total = state.totalPercent
        Text(
            "Total : $total %",
            color = if (state.targetsValid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (!state.targetsValid) Caption("Le total doit faire 100 %.", color = MaterialTheme.colorScheme.error)
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = vm::useCurrentAllocation, modifier = Modifier.weight(1f)) { Text("Actuelle") }
            Button(onClick = vm::save, enabled = state.targetsValid && state.form.dirty, modifier = Modifier.weight(1f)) { Text("Enregistrer") }
        }
    }
}

@Composable
private fun SimulationCard(state: RebalanceUiState, vm: RebalanceViewModel) {
    SectionCard(title = "Simulation") {
        OutlinedTextField(
            value = state.form.cash,
            onValueChange = vm::setCash,
            label = { Text("Somme à investir (facultatif)") },
            suffix = { Text(state.displayCurrency.name) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            modifier = Modifier.fillMaxWidth(),
        )
        val options = listOf(RebalanceMode.BUY_ONLY to "Achats uniquement", RebalanceMode.BUY_AND_SELL to "Achats et ventes")
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 12.dp)) {
            options.forEachIndexed { i, (mode, label) ->
                SegmentedButton(
                    selected = state.form.mode == mode,
                    onClick = { vm.setMode(mode) },
                    shape = SegmentedButtonDefaults.itemShape(i, options.size),
                ) { Text(label) }
            }
        }
        Caption(
            if (state.form.mode == RebalanceMode.BUY_ONLY) "La somme est placée sur les lignes les plus en retard sur leur cible. Aucune vente."
            else "Vend les lignes au-dessus de leur cible pour racheter celles en dessous.",
            Modifier.padding(top = 8.dp),
        )
        if (state.form.mode == RebalanceMode.BUY_ONLY && state.form.cash.isBlank()) {
            Caption("Indiquez une somme à investir pour obtenir des achats.", Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun OrderRow(line: RebalanceLine, onClick: () -> Unit) {
    val buy = line.shares > 0
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "${if (buy) "Acheter" else "Vendre"} ${abs(line.shares)} × ${line.asset.symbol.ticker}",
                style = MaterialTheme.typography.bodyLarge,
            )
            Caption(line.asset.name)
        }
        Text(
            "≈ ${abs(line.amountEur).money("EUR")}",
            color = gainLossColor(if (buy) 1.0 else -1.0),
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun AfterRow(line: RebalanceLine) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(line.asset.symbol.ticker, style = MaterialTheme.typography.bodyMedium)
            if (!line.tradable) Caption("Cours indisponible : ligne ignorée", color = MaterialTheme.colorScheme.error)
        }
        Text(
            "${(line.currentWeight * 100).formatPercent()} → ${(line.weightAfter * 100).formatPercent()}",
            style = MaterialTheme.typography.bodyMedium,
        )
        Caption("  cible ${Math.round(line.targetWeight * 100)} %")
    }
}
