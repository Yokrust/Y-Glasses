package dev.yglasses.core.teleprompter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpanishTextTest {

    @Test
    fun `quita tildes, signos y mayusculas`() {
        assertEquals(listOf("la", "valvula", "esta", "abierta"), SpanishText.tokens("¡La VÁLVULA está abierta!"))
        assertEquals(listOf("nandu", "pinguino"), SpanishText.tokens("Ñandú, pingüino…"))
        assertEquals(listOf("y", "glasses"), SpanishText.tokens("Y-Glasses"))
    }

    @Test
    fun `numeros en letra`() {
        assertEquals(listOf("veinticinco", "newton"), SpanishText.tokens("25 newton"))
        assertEquals(listOf("veinticinco", "nm"), SpanishText.tokens("25Nm"))
        assertEquals(listOf("uno", "deten"), SpanishText.tokens("1. Detén"))
        assertEquals(listOf("ciento", "veinticinco"), SpanishText.numberWords(125))
        assertEquals(listOf("cien"), SpanishText.numberWords(100))
        assertEquals(listOf("treinta", "y", "dos"), SpanishText.numberWords(32))
        assertEquals(listOf("dos", "mil", "veintiseis"), SpanishText.numberWords(2026))
        assertEquals(listOf("mil", "quinientos"), SpanishText.numberWords(1500))
        assertEquals(listOf("uno", "millon", "doscientos", "mil"), SpanishText.numberWords(1_200_000))
        assertEquals(listOf("cero"), SpanishText.tokens("0"))
    }

    @Test
    fun `un una y uno son la misma palabra`() {
        assertEquals(SpanishText.tokens("una bandeja"), SpanishText.tokens("un bandeja"))
        assertEquals(listOf("uno", "filtro"), SpanishText.tokens("1 filtro"))
    }

    @Test
    fun `clave fonetica junta los errores tipicos`() {
        fun same(a: String, b: String) = assertEquals(
            SpanishText.phonetic(SpanishText.tokens(a).single()),
            SpanishText.phonetic(SpanishText.tokens(b).single()),
            "$a ~ $b",
        )
        same("válvula", "bálbula")
        same("hacer", "aser")
        same("llave", "yave")
        same("cero", "zero")
        same("quince", "kinse")
        same("general", "jeneral")
        same("carro", "caro")
        // "gue" sigue siendo g dura: no se confunde con "je".
        assertTrue(SpanishText.phonetic("guerra") != SpanishText.phonetic("jerra"))
    }

    @Test
    fun `parecido`() {
        assertEquals(1.0, SpanishText.similarity("tapa", "tapa"))
        assertEquals(0.0, SpanishText.similarity("", "tapa"))
        assertTrue(SpanishText.similarity("manometro", "manometros") > 0.85)
        assertTrue(SpanishText.similarity("torika", "torrika".let(SpanishText::phonetic)) > 0.8)
        assertTrue(SpanishText.similarity("tapa", "bomba") < 0.5)
    }
}
