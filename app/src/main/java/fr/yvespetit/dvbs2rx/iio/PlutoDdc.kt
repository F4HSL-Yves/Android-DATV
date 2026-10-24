package fr.yvespetit.dvbs2rx.iio

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/** Décimation RX réalisée dans le FPGA du Pluto (firmware Tezuka F5OEO, DDC Maia). */
data class FpgaDdcSetup(
    val decimation: Int,
    val inputRateHz: Long,
    val outputRateHz: Double,
    /** Owner number of the DDC→DMA route: only the latest session may clear it. */
    val routeSession: Long = 0,
)

/**
 * Calculs et formats du DDC Maia : conception du filtre par l'API HTTP du Pluto,
 * puis aiguillage DDC→DMA par le registre AXI 0x800000BC de cf-ad9361-lpc.
 */
object PlutoDdc {
    const val HTTP_PORT = 80
    const val DESIGN_PATH = "/api/ddc/design"
    const val CONFIG_PATH = "/api/ddc/config"
    const val DIRECT_REG_ACCESS = "direct_reg_access"

    /** Bit 31 : registre du cœur AXI ADC ; sans lui iiod écrirait un registre SPI de l'AD9361. */
    const val AXI_REGISTER_FLAG = 0x8000_0000L
    const val ROUTE_REGISTER = 0x8000_00BCL
    const val ROUTE_ENABLE_BIT = 1L

    const val MAX_DECIMATION = 1_000

    /**
     * direct_reg_access is one shared "address then value" register per device: a closing session
     * clearing bit 0 must never interleave with the next session setting it (seen 21/10 18:00).
     */
    internal val routeLock = Any()
    internal val routeOwner = java.util.concurrent.atomic.AtomicLong()

    /** Whether a closing session still owns the route and may clear it. */
    internal fun mayClearRoute(session: Long, currentOwner: Long): Boolean = session != 0L && session == currentOwner
    /** zynqrx refuse un débit inférieur, même avec porteuse et débit symbole imposés. */
    const val MIN_OUTPUT_RATE_HZ = 100_000.0
    /** Fout ≈ SAMPLES_PER_SYMBOL × SR : room for zynqrx's own carrier search around the centre. */
    const val SAMPLES_PER_SYMBOL = 4.0
    /**
     * Above this, 4 samples per symbol is not worth the IQ throughput: at 6 MS/s (12 MS/s ÷ 2,
     * balise 1500 kS/s) only about 4,4 MS/s arrived through IIOD over Wi-Fi.
     */
    const val MAX_COMFORTABLE_OUTPUT_RATE_HZ = 3_000_000.0
    /** Fallback when the TX clock is too low for 4 samples per symbol. */
    const val MIN_SAMPLES_PER_SYMBOL = 2.0
    /** En dessous, CS16 garde la dynamique gagnée par la décimation. */
    const val CS16_BELOW_OUTPUT_RATE_HZ = 1_000_000.0
    private const val MIN_BUFFER_SAMPLES = 4_096
    private const val BUFFER_SECONDS = 0.02
    private const val HIGH_RATE_HZ = 1_000_000.0
    private const val HIGH_RATE_BUFFER_SECONDS = 0.1
    private const val MAX_HTTP_RESPONSE_BYTES = 256 * 1024

    /**
     * D = ⌊Fin / (4·SR)⌋ : Fout ≈ 4×SR laisse à zynqrx une marge de recherche de la
     * porteuse (±1,5×SR) ; repli sur 2×SR quand l'horloge TX est trop basse pour 4.
     * Limité à 1000 et à Fout ≥ 100 kS/s ; null quand D < 2 même à 2×SR : le DDC ne
     * peut pas servir et la RX reprend l'ancien comportement (ou se suspend pendant la TX).
     */
    fun decimation(inputRateHz: Long, symbolRateHz: Double): Int? {
        require(inputRateHz > 0) { "Débit d’entrée DDC invalide." }
        require(symbolRateHz > 0 && symbolRateHz.isFinite()) { "Débit symbole invalide." }
        val floorLimit = floor(inputRateHz / MIN_OUTPUT_RATE_HZ).toLong()
        fun at(samplesPerSymbol: Double): Int? =
            floor(inputRateHz / (samplesPerSymbol * symbolRateHz)).toLong()
                .coerceAtMost(MAX_DECIMATION.toLong()).coerceAtMost(floorLimit)
                .takeIf { it >= 2 }?.toInt()
        // 4 samples per symbol only while the IQ stream stays within what IIOD over Wi-Fi delivers.
        return at(SAMPLES_PER_SYMBOL)?.takeIf { inputRateHz / it <= MAX_COMFORTABLE_OUTPUT_RATE_HZ }
            ?: at(MIN_SAMPLES_PER_SYMBOL)
    }

    /** Horloge laissée par le zynqrx du Pluto ; plancher de la nouvelle horloge quand le DDC échoue hors émission. */
    const val DDC_RETRY_MIN_CLOCK_HZ = 12_000_000L
    /** Horloge maximale de l'AD9361. */
    const val MAX_CLOCK_HZ = 61_440_000L

    /**
     * Horloge à écrire hors émission quand le DDC ne tient pas sur l'horloge actuelle (D < 2, par exemple
     * 2,112 MS/s laissés par une TX à 66 kS/s et une RX à 1500 kS/s) : au moins 2 × 4 échantillons par symbole.
     */
    fun ddcRetryClockHz(symbolRateHz: Double): Long =
        kotlin.math.ceil(2 * SAMPLES_PER_SYMBOL * symbolRateHz).toLong()
            .coerceIn(DDC_RETRY_MIN_CLOCK_HZ, MAX_CLOCK_HZ)

    /** Horloge AD9361 choisie par le firmware F5OEO pour la TX : 32 × SR (8 MS/s à 250 kS/s, 2,112 MS/s à 66 kS/s). */
    fun expectedTxClockHz(txSymbolRateHz: Int): Long = 32L * txSymbolRateHz

    /** Tolérance de 0,1 % : l'AD9361 arrondit parfois (2199999 pour 2,2 MS/s). */
    fun clockMatches(actualHz: Long, expectedHz: Long): Boolean =
        kotlin.math.abs(actualHz - expectedHz) <= expectedHz / 1_000

    fun outputRateHz(inputRateHz: Long, decimation: Int): Double = inputRateHz.toDouble() / decimation

    /**
     * Tampon IIOD : environ 20 ms d'échantillons décimés, 100 ms à partir de 1 MS/s. À 4 MS/s, une requête
     * READBUF toutes les 20 ms plafonnait le Wi-Fi vers 3,5–3,7 MS/s ; l'ancien mode lisait par ~120 ms.
     */
    fun bufferSamples(outputRateHz: Double): Int = alignBufferSamples(
        (outputRateHz * if (outputRateHz >= HIGH_RATE_HZ) HIGH_RATE_BUFFER_SECONDS else BUFFER_SECONDS)
            .roundToInt().coerceAtLeast(MIN_BUFFER_SAMPLES))

    /**
     * Tezuka : le DMA renvoie des zéros pour une taille de buffer non alignée (mesuré côté iOS,
     * 6 667 échantillons à 333 kS/s). 307 200 et 204 800 (multiples de 1024, 30,72 MS/s D=10/15)
     * et 5 280 (multiple de 32, 8PSK D=8) ont pourtant marché : l'alignement exact reste inconnu,
     * 4096 est sûr pour tous ces cas.
     */
    const val BUFFER_ALIGN_SAMPLES = 4_096

    /** Arrondi au multiple de [BUFFER_ALIGN_SAMPLES] supérieur. */
    fun alignBufferSamples(samples: Int): Int =
        (samples + BUFFER_ALIGN_SAMPLES - 1) / BUFFER_ALIGN_SAMPLES * BUFFER_ALIGN_SAMPLES

    fun sampleFormat(outputRateHz: Double, default: IqSampleFormat): IqSampleFormat =
        if (outputRateHz < CS16_BELOW_OUTPUT_RATE_HZ) IqSampleFormat.CS16 else default

    fun designRequestJson(decimation: Int): String =
        "{\"frequency\":0.0,\"decimation\":$decimation,\"transition_bandwidth\":0.1," +
            "\"passband_ripple\":0.01,\"stopband_attenuation_db\":60.0,\"stopband_one_over_f\":true}"

    data class Config(val decimation: Int?, val outputSamplingFrequencyHz: Double?)

    fun parseConfig(json: String): Config {
        fun number(key: String) = Regex("\"" + key + "\"\\s*:\\s*(-?[0-9]+(?:\\.[0-9]*)?(?:[eE][+-]?[0-9]+)?)")
            .find(json)?.groupValues?.get(1)?.toDoubleOrNull()
        return Config(
            decimation = number("decimation")?.takeIf { it == floor(it) }?.toInt(),
            outputSamplingFrequencyHz = number("output_sampling_frequency")?.takeIf { it > 0 && it.isFinite() },
        )
    }

    /** Écriture de l'adresse seule, comme iio_device_reg_read() de libiio. */
    fun registerAddressCommand(address: Long): String {
        requireAxiRegister(address)
        return hex(address)
    }

    /** « adresse valeur », comme iio_device_reg_write() de libiio. */
    fun registerWriteCommand(address: Long, value: Long): String {
        requireAxiRegister(address)
        require(value in 0..0xFFFF_FFFFL) { "Valeur de registre hors 32 bits." }
        return hex(address) + " " + hex(value)
    }

    /** Ne modifie que le bit 0 (aiguillage DDC→DMA) en conservant les autres bits. */
    fun routeValue(current: Long, enabled: Boolean): Long =
        if (enabled) current or ROUTE_ENABLE_BIT else current and ROUTE_ENABLE_BIT.inv()

    /** Le noyau répond « 0x%X » ; la base 10 est aussi acceptée, comme strtoul(…, 0). */
    fun parseRegisterValue(text: String): Long {
        val value = cleanAttribute(text)
        val parsed = if (value.startsWith("0x", ignoreCase = true)) value.substring(2).toLongOrNull(16)
        else value.toLongOrNull()
        if (parsed == null || parsed !in 0..0xFFFF_FFFFL) throw IOException("Valeur de registre invalide : $value")
        return parsed
    }

    /** iiod renvoie les attributs terminés par un octet NUL, que trim() ne retire pas. */
    fun cleanAttribute(text: String): String = text.trim { it.isWhitespace() || it == '\u0000' }

    fun parseSampleRate(text: String): Long? = cleanAttribute(text).toLongOrNull()

    private fun requireAxiRegister(address: Long) {
        require(address in 0..0xFFFF_FFFFL && address and AXI_REGISTER_FLAG != 0L) {
            "Adresse " + hex(address) + " sans le bit 0x80000000 : registre SPI AD9361 refusé."
        }
    }

    private fun hex(value: Long) = "0x" + String.format(Locale.US, "%X", value)

    /** Configure puis vérifie le DDC ; retourne le débit de sortie annoncé par le Pluto. */
    fun design(host: String, decimation: Int, inputRateHz: Long, timeoutMs: Int = 5_000): FpgaDdcSetup {
        val put = httpRequest(host, "PUT", DESIGN_PATH, designRequestJson(decimation), timeoutMs)
        if (put.status !in 200..299) throw IOException("PUT $DESIGN_PATH : HTTP ${put.status} ${put.body.take(200)}")
        val get = httpRequest(host, "GET", CONFIG_PATH, null, timeoutMs)
        if (get.status !in 200..299) throw IOException("GET $CONFIG_PATH : HTTP ${get.status}")
        val config = parseConfig(get.body)
        if (config.decimation != decimation) {
            throw IOException("DDC : décimation ${config.decimation ?: "absente"} au lieu de $decimation")
        }
        return FpgaDdcSetup(decimation, inputRateHz,
            config.outputSamplingFrequencyHz ?: outputRateHz(inputRateHz, decimation))
    }

    data class HttpResponse(val status: Int, val body: String)

    /**
     * HTTP/1.1 minimal sur socket : la politique « cleartext » d'Android
     * bloquerait HttpURLConnection vers http://pluto sans changer le manifeste.
     */
    private fun httpRequest(host: String, method: String, path: String, body: String?, timeoutMs: Int): HttpResponse {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host.trim(), HTTP_PORT), timeoutMs)
            socket.soTimeout = timeoutMs
            val payload = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val request = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host.trim()).append("\r\n")
                append("Accept: application/json\r\n")
                if (body != null) append("Content-Type: application/json\r\n")
                append("Content-Length: ").append(payload.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            val output = socket.getOutputStream()
            output.write(request.toByteArray(Charsets.US_ASCII))
            output.write(payload)
            output.flush()
            val input = BufferedInputStream(socket.getInputStream())
            val raw = ByteArrayOutputStream()
            val chunk = ByteArray(4_096)
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                raw.write(chunk, 0, read)
                if (raw.size() > MAX_HTTP_RESPONSE_BYTES) throw IOException("Réponse HTTP DDC trop volumineuse.")
            }
            return parseHttpResponse(raw.toByteArray())
        }
    }

    internal fun parseHttpResponse(raw: ByteArray): HttpResponse {
        val text = raw.toString(Charsets.ISO_8859_1)
        val headerEnd = text.indexOf("\r\n\r\n")
        if (headerEnd < 0) throw IOException("Réponse HTTP DDC incomplète.")
        val lines = text.substring(0, headerEnd).split("\r\n")
        val status = Regex("^HTTP/\\d(?:\\.\\d)?\\s+(\\d{3})").find(lines.first())?.groupValues?.get(1)?.toInt()
            ?: throw IOException("Ligne d’état HTTP invalide : ${lines.first()}")
        val headers = lines.drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim().lowercase(Locale.ROOT) to line.substring(colon + 1).trim()
        }.toMap()
        var body = text.substring(headerEnd + 4)
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) body = dechunk(body)
        else headers["content-length"]?.toIntOrNull()?.let { if (it <= body.length) body = body.substring(0, it) }
        return HttpResponse(status, String(body.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8))
    }

    private fun dechunk(body: String): String {
        val result = StringBuilder()
        var offset = 0
        while (offset < body.length) {
            val lineEnd = body.indexOf("\r\n", offset)
            if (lineEnd < 0) break
            val size = body.substring(offset, lineEnd).substringBefore(';').trim().toIntOrNull(16)
                ?: throw IOException("Bloc HTTP « chunked » invalide.")
            if (size == 0) break
            val start = lineEnd + 2
            if (start + size > body.length) throw IOException("Bloc HTTP « chunked » tronqué.")
            result.append(body, start, start + size)
            offset = start + size + 2
        }
        return result.toString()
    }
}
