package com.fujilink.data.diag

object RedactionGuard {
    private const val MASK = "[REDACTED]"
    private val sensitiveField = Regex(
        """(?i)(?<![\w-])["']?(?:mac(?:[ _-]?address)?|ble[ _-]?address|bssid|ssid(?:[ _-]?suffix)?|""" +
            """password|passphrase|psk|(?:device[ _-]?)?serial(?:[ _-]?(?:number|no))?|s/n|sn|""" +
            """gps(?:[ _-]?(?:position|coordinates))?|(?:exif[ _-]?)?latitude|lat|longitude|lon|lng|""" +
            """location|coordinates)["']?\s*[:=]\s*(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^\r\n;}]+)""",
    )
    private val mac = Regex(
        """(?i)(?<![0-9a-f])(?:(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}|(?:[0-9a-f]{4}\.){2}[0-9a-f]{4}|[0-9a-f]{12})(?![0-9a-f])""",
    )
    private val fujiSsid = Regex("""(?i)\bFUJIFILM[-_][\p{L}0-9 _-]+""")
    private val gpsPair = Regex("""(?<![\d.])[-+]?\d{1,2}\.\d{3,}\s*[,/]\s*[-+]?\d{1,3}\.\d{3,}(?![\d.])""")
    private val token = Regex("""(?<![\p{L}\p{N}])[!-~]{20}(?![\p{L}\p{N}])""")
    private val serial = Regex("""(?i)(?<![a-z0-9])(?=[a-z0-9]{8,}(?![a-z0-9]))(?=[a-z0-9]*\d)[a-z0-9]+""")

    /** Free text may be shown after redaction. Persisted events only accept typed diagnostic fields. */
    fun redact(text: String, knownSecrets: Collection<String> = emptyList()): String {
        var redacted = text
        for (value in knownSecrets.filter { it.isNotEmpty() }.sortedByDescending { it.length }) {
            redacted = redacted.replace(value, MASK, ignoreCase = true)
        }
        for (pattern in listOf(sensitiveField, mac, fujiSsid, gpsPair, token, serial)) {
            redacted = pattern.replace(redacted, MASK)
        }
        return redacted
    }

    internal fun model(text: String): String? = safeLabel(text, cameraModel)
    internal fun firmware(text: String): String? = safeLabel(text, firmwareVersion)
    internal fun rom(text: String): String? = safeLabel(text, romName)

    private fun safeLabel(text: String, allowed: Regex): String? = redact(text).trim().takeIf(allowed::matches)

    private val cameraModel = Regex(
        """(?i)(?:FUJIFILM )?(?:X-?[A-Z]{1,3}\d{1,3}[A-Z]?|GFX ?\d{2,3}[A-Z]?)(?: ?(?:II|III|IV|V|VI))?""",
    )
    private val firmwareVersion = Regex("""\d{1,2}(?:\.\d{1,3}){1,3}""")
    private val romName = Regex("""(?i)(?:Android|ColorOS|OxygenOS|HyperOS|MIUI|OriginOS|HarmonyOS)(?: \d{1,2}(?:\.\d{1,3}){0,3})?""")
}
