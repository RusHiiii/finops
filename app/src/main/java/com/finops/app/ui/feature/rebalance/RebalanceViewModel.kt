package com.finops.app.ui.feature.rebalance

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.finops.app.common.runSuspendCatching
import com.finops.app.domain.calculator.RebalanceCalculator
import com.finops.app.domain.calculator.RebalanceMode
import com.finops.app.domain.calculator.RebalancePlan
import com.finops.app.domain.model.CurrencyCode
import com.finops.app.domain.model.DisplayCurrency
import com.finops.app.domain.usecase.ObserveAllocationTargetsUseCase
import com.finops.app.domain.usecase.ObserveDisplayCurrencyUseCase
import com.finops.app.domain.usecase.ObservePortfolioDetailUseCase
import com.finops.app.domain.usecase.PortfolioDetail
import com.finops.app.domain.usecase.SaveAllocationTargetsUseCase
import com.finops.app.ui.common.toDecimalOrNull
import com.finops.app.ui.common.userMessage
import com.finops.app.ui.navigation.RouteArgs
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Saisie de l'écran : poids cibles (texte, en %), somme à investir (devise d'affichage), mode. */
data class RebalanceForm(
    /** null tant que les cibles enregistrées ne sont pas chargées. */
    val targets: Map<Long, String>? = null,
    val cash: String = "",
    val mode: RebalanceMode = RebalanceMode.BUY_ONLY,
    val dirty: Boolean = false,
    val message: String? = null,
)

data class RebalanceUiState(
    val loading: Boolean = true,
    val detail: PortfolioDetail? = null,
    val form: RebalanceForm = RebalanceForm(),
    val displayCurrency: CurrencyCode = CurrencyCode.EUR,
    /** Poids actuels en fraction, par actif. */
    val currentWeights: Map<Long, Double> = emptyMap(),
    /** null si les cibles sont incomplètes ou ne font pas 100 %. */
    val plan: RebalancePlan? = null,
) {
    val totalPercent: Int get() = form.targets.orEmpty().values.sumOf { it.toIntOrNull() ?: 0 }
    val targetsValid: Boolean
        get() = form.targets != null &&
            form.targets.values.all { it.isBlank() || it.toIntOrNull() in 0..100 } &&
            totalPercent == 100
}

@HiltViewModel
class RebalanceViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    observeDetail: ObservePortfolioDetailUseCase,
    private val observeTargets: ObserveAllocationTargetsUseCase,
    private val saveTargets: SaveAllocationTargetsUseCase,
    observeDisplayCurrency: ObserveDisplayCurrencyUseCase,
) : ViewModel() {
    val portfolioId: Long = checkNotNull(savedStateHandle[RouteArgs.PORTFOLIO_ID])

    private val form = MutableStateFlow(RebalanceForm())

    val uiState: StateFlow<RebalanceUiState> = combine(observeDetail(portfolioId), observeDisplayCurrency(), form) { detail, display, f ->
        val weights = detail?.let { currentWeights(it) }.orEmpty()
        val state = RebalanceUiState(
            loading = false,
            detail = detail,
            form = f,
            displayCurrency = display.currency,
            currentWeights = weights,
        )
        state.copy(plan = if (detail != null && state.targetsValid) plan(detail, f, display) else null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RebalanceUiState())

    init {
        // Cibles enregistrées ; à défaut, répartition actuelle.
        viewModelScope.launch {
            val detail = observeDetail(portfolioId).first() ?: return@launch
            val saved = observeTargets(portfolioId).first()
            val initial = if (saved.isEmpty()) currentAsText(detail) else detail.holdings.associate { h -> h.asset.id to (saved[h.asset.id] ?: 0.0).toPercentText() }
            form.update { it.copy(targets = initial) }
        }
    }

    /** Pourcentages entiers uniquement. */
    fun setTarget(assetId: Long, text: String) {
        val digits = text.filter { it.isDigit() }.take(3)
        form.update { it.copy(targets = it.targets.orEmpty() + (assetId to digits), dirty = true) }
    }

    fun setCash(text: String) = form.update { it.copy(cash = text) }

    fun setMode(mode: RebalanceMode) = form.update { it.copy(mode = mode) }

    /** Cibles = répartition actuelle. */
    fun useCurrentAllocation() {
        val detail = uiState.value.detail ?: return
        form.update { it.copy(targets = currentAsText(detail), dirty = true) }
    }

    fun save() {
        val targets = form.value.targets ?: return
        viewModelScope.launch {
            runSuspendCatching { saveTargets(portfolioId, targets.mapValues { (_, v) -> (v.toIntOrNull() ?: 0).toDouble() }) }
                .onSuccess { form.update { it.copy(dirty = false, message = "Répartition cible enregistrée") } }
                .onFailure { e -> form.update { it.copy(message = e.userMessage()) } }
        }
    }

    fun onMessageShown() = form.update { it.copy(message = null) }

    private fun plan(detail: PortfolioDetail, f: RebalanceForm, display: DisplayCurrency): RebalancePlan? {
        val cashInput = f.cash.toDecimalOrNull()?.takeIf { it > 0 } ?: 0.0
        val cashEur = when (display.currency) {
            CurrencyCode.EUR -> cashInput
            CurrencyCode.USD -> display.usdToEur?.let { cashInput * it } ?: return null
        }
        val targets = f.targets.orEmpty().mapValues { (_, v) -> (v.toIntOrNull() ?: 0) / 100.0 }
        return RebalanceCalculator.plan(detail.holdings, targets, cashEur, f.mode, detail.usdToEur)
    }

    private fun currentWeights(detail: PortfolioDetail): Map<Long, Double> =
        detail.allocation.byAsset.associate { s -> s.key to s.weight }
            .let { byKey -> detail.holdings.associate { h -> h.asset.id to (byKey[h.asset.symbol.toString()] ?: 0.0) } }

    private fun currentAsText(detail: PortfolioDetail) =
        balanced(currentWeights(detail).mapValues { (_, w) -> w * 100 })

    private companion object {
        /** Arrondi au % entier (méthode des plus forts restes), pour un total de 100 % pile. */
        fun balanced(percents: Map<Long, Double>): Map<Long, String> {
            if (percents.isEmpty()) return emptyMap()
            val floors = percents.mapValues { (_, v) -> kotlin.math.floor(v).toInt() }.toMutableMap()
            val missing = 100 - floors.values.sum()
            percents.entries.sortedByDescending { (k, v) -> v - floors.getValue(k) }
                .take(missing.coerceAtLeast(0))
                .forEach { (k, _) -> floors[k] = floors.getValue(k) + 1 }
            return floors.mapValues { (_, v) -> v.toString() }
        }

        fun Double.toPercentText(): String = Math.round(this).toString()
    }
}
