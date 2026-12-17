package dev.yglasses.core.teleprompter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Precisión del seguimiento con transcripciones parciales REALES de Whisper `base`.
 *
 * Los datos (los JSON de `src/test/resources/teleprompter/`) los genera `server/tools/bench_partial.py`:
 * los guiones de ejemplo leídos con `say` (voces es_ES y es_MX), cortados en ventanas de 4 s cada
 * 0,8 s como hace el servidor, y la palabra por la que iba el lector en cada instante. Escenarios:
 * lectura normal, voz mexicana, párrafo saltado, trabarse y repetir, y ruido a 15 dB.
 *
 * El error de cada parcial es `posición estimada − posición real` en palabras (negativo = va
 * por detrás). La verdad se interpola dentro de cada párrafo, así que ±1–2 palabras es ruido de
 * la propia medida.
 */
class ReadingTrackerFixturesTest {

    private data class Result(
        val name: String,
        val partials: Int,
        val within3: Int,
        val within6: Int,
        val meanAbs: Double,
        val backwards: Int,
        val finalGap: Int,
    )

    private fun run(file: File): Result {
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        val s = root["script"]!!.jsonObject
        val script = Script(
            s["id"]!!.jsonPrimitive.content,
            s["title"]!!.jsonPrimitive.content,
            s["paragraphs"]!!.jsonArray.map {
                val p = it.jsonObject
                ScriptParagraph(p["text"]!!.jsonPrimitive.content, p["heading"]!!.jsonPrimitive.boolean)
            },
        )
        val tracker = ReadingTracker(script)
        val partials = root["partials"]!!.jsonArray.map { it.jsonObject }
        var within3 = 0
        var within6 = 0
        var sumAbs = 0.0
        var backwards = 0
        var last = 0
        var lastTruth = 0
        for (p in partials) {
            val truth = p["truth"]!!.jsonPrimitive.int
            val pos = tracker.update(p["text"]!!.jsonPrimitive.content).position
            val err = pos - truth
            if (abs(err) <= 3) within3++
            if (abs(err) <= 6) within6++
            sumAbs += abs(err)
            if (pos < last) backwards++
            last = pos
            lastTruth = truth
        }
        return Result(
            file.nameWithoutExtension, partials.size, within3, within6,
            sumAbs / partials.size, backwards, lastTruth - tracker.position,
        )
    }

    @Test
    fun `precision con parciales reales de Whisper`() {
        val dir = File(javaClass.getResource("/teleprompter")!!.toURI())
        val results = dir.listFiles { f -> f.extension == "json" }!!.sortedBy { it.name }.map(::run)
        assertTrue(results.size >= 10, "faltan datos de prueba: ${results.size}")

        println("%-40s %5s %7s %7s %6s %4s %5s".format("escenario", "parc.", "±3 pal", "±6 pal", "|err|", "atrás", "final"))
        for (r in results) {
            println(
                "%-40s %5d %6.0f%% %6.0f%% %6.1f %4d %5d".format(
                    r.name, r.partials, 100.0 * r.within3 / r.partials, 100.0 * r.within6 / r.partials,
                    r.meanAbs, r.backwards, r.finalGap,
                ),
            )
        }
        val total = results.sumOf { it.partials }
        val w3 = results.sumOf { it.within3 } * 100.0 / total
        val w6 = results.sumOf { it.within6 } * 100.0 / total
        println("TOTAL %d parciales: ±3 palabras %.1f %%, ±6 palabras %.1f %%".format(total, w3, w6))

        for (r in results) {
            // Llega al final del guion (como mucho a 3 palabras) y nunca retrocede.
            assertTrue(r.finalGap <= 3, "${r.name}: acabó a ${r.finalGap} palabras del final")
            assertTrue(r.backwards == 0, "${r.name}: retrocedió ${r.backwards} veces")
            assertTrue(r.within6 * 100.0 / r.partials >= 85, "${r.name}: solo ${r.within6} de ${r.partials} a ±6")
        }
        assertTrue(w3 >= 85, "precisión ±3 global: $w3 %")
    }
}
