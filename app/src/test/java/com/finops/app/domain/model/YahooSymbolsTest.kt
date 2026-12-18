package com.finops.app.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YahooSymbolsTest {
    @Test
    fun `places hors US prennent le suffixe Yahoo`() {
        assertEquals("CW8.PA", YahooSymbols.toYahoo(Symbol("CW8", "EPA")))
        assertEquals("SAP.DE", YahooSymbols.toYahoo(Symbol("SAP", "ETR")))
        assertEquals("VOD.L", YahooSymbols.toYahoo(Symbol("VOD", "LON")))
    }

    @Test
    fun `places US sans suffixe, classe d'action avec tiret`() {
        assertEquals("AAPL", YahooSymbols.toYahoo(Symbol("AAPL", "NASDAQ")))
        assertEquals("BRK-B", YahooSymbols.toYahoo(Symbol("BRK.B", "NYSE")))
        assertEquals("SPY", YahooSymbols.toYahoo(Symbol("SPY", "NYSEARCA")))
    }

    @Test
    fun `place inconnue non geree`() {
        assertNull(YahooSymbols.toYahoo(Symbol("RELIANCE", "NSE")))
    }

    @Test
    fun `retour au format de l'application`() {
        assertEquals(Symbol("MC", "EPA"), YahooSymbols.fromYahoo("MC.PA", "PAR"))
        assertEquals(Symbol("ABI", "EBR"), YahooSymbols.fromYahoo("ABI.BR", "XBRU"))
        assertEquals(Symbol("AAPL", "NASDAQ"), YahooSymbols.fromYahoo("AAPL", "NMS"))
        assertEquals(Symbol("BRK.B", "NYSE"), YahooSymbols.fromYahoo("BRK-B", "NYQ"))
        assertEquals(Symbol("SPY", "NYSEARCA"), YahooSymbols.fromYahoo("SPY", "PCX"))
    }

    @Test
    fun `OTC et places non gerees ignorees`() {
        assertNull(YahooSymbols.fromYahoo("LVMUY", "PNK"))
        assertNull(YahooSymbols.fromYahoo("NESTLEIND.NS", "NSI"))
    }

    @Test
    fun `aller-retour sur toutes les places`() {
        listOf("EPA", "AMS", "ETR", "FRA", "EBR", "ELI", "BIT", "BME", "SWX", "LON", "TSE", "STO", "CPH", "HEL", "VIE").forEach {
            val s = Symbol("ABC", it)
            assertEquals(s, YahooSymbols.fromYahoo(YahooSymbols.toYahoo(s)!!, null))
        }
    }

    @Test
    fun `pays de cotation`() {
        assertEquals("FR", YahooSymbols.listingCountry(Symbol("CW8", "EPA")))
        assertEquals("US", YahooSymbols.listingCountry(Symbol("AAPL", "NASDAQ")))
        assertNull(YahooSymbols.listingCountry(Symbol("X", "NSE")))
    }
}
