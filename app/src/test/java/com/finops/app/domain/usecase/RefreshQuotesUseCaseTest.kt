package com.finops.app.domain.usecase

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshQuotesUseCaseTest {
    private val now = 1_000_000_000L
    private val min = 60_000L

    @Test
    fun `cours de moins de 5 min - rafraichissement ignore`() {
        assertTrue(RefreshQuotesUseCase.isFresh(listOf(now - 1 * min, now - 4 * min), now))
    }

    @Test
    fun `un cours de 5 min ou plus - rafraichissement`() {
        assertFalse(RefreshQuotesUseCase.isFresh(listOf(now - 1 * min, now - 5 * min), now))
    }

    @Test
    fun `symbole jamais cote - rafraichissement`() {
        assertFalse(RefreshQuotesUseCase.isFresh(listOf(now - 1 * min, null), now))
    }

    @Test
    fun `aucun symbole - rafraichissement (taux de change)`() {
        assertFalse(RefreshQuotesUseCase.isFresh(emptyList(), now))
    }
}
