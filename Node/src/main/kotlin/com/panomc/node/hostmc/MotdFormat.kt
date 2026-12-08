package com.panomc.node.hostmc

import java.io.File

/**
 * The MOTD a customer types, written the way each software reads it.
 *
 * The customer's format is legacy `&` codes (`&a`, `&l`, `&r`, `&#rrggbb`), MiniMessage tags (`<green>`, `<bold>`, `<#09add3>`,
 * `<newline>`) are accepted too and turned into codes, and quotes around the whole text are dropped (a value copied from a
 * config file). Then:
 *
 * - `server.properties` (Paper, Spigot, Fabric, …): `§` codes written as `\u00A7` (the file is read as ISO-8859-1 by some
 *   versions), a hex colour becomes the nearest of the 16 colours (the vanilla MOTD has no hex);
 * - Velocity: `motd` in `velocity.toml` as MiniMessage, in a TOML string (Velocity parses MiniMessage, not codes);
 * - BungeeCord: the first listener's `motd` in `config.yml`, `&` codes in a single-quoted YAML string.
 *
 * Reading goes back to the customer's format, so the settings field shows `&a Hello`, never `\u00A7a` or raw tags.
 */
object MotdFormat {
    private const val SECTION = '\u00A7'
    private const val PROPERTIES_SECTION = "\\u00A7"

    private val COLORS = linkedMapOf(
        "black" to '0', "dark_blue" to '1', "dark_green" to '2', "dark_aqua" to '3', "dark_red" to '4', "dark_purple" to '5',
        "gold" to '6', "gray" to '7', "dark_gray" to '8', "blue" to '9', "green" to 'a', "aqua" to 'b', "red" to 'c',
        "light_purple" to 'd', "yellow" to 'e', "white" to 'f'
    )

    private val ALIASES = mapOf("grey" to "gray", "dark_grey" to "dark_gray")

    private val DECORATIONS = mapOf(
        "obfuscated" to 'k', "obf" to 'k', "bold" to 'l', "b" to 'l', "strikethrough" to 'm', "st" to 'm',
        "underlined" to 'n', "u" to 'n', "italic" to 'o', "i" to 'o', "em" to 'o', "reset" to 'r'
    )

    /** The RGB of the 16 legacy colours, for the nearest one to a hex colour. */
    private val RGB = mapOf(
        '0' to 0x000000, '1' to 0x0000AA, '2' to 0x00AA00, '3' to 0x00AAAA, '4' to 0xAA0000, '5' to 0xAA00AA, '6' to 0xFFAA00,
        '7' to 0xAAAAAA, '8' to 0x555555, '9' to 0x5555FF, 'a' to 0x55FF55, 'b' to 0x55FFFF, 'c' to 0xFF5555, 'd' to 0xFF55FF,
        'e' to 0xFFFF55, 'f' to 0xFFFFFF
    )

    private val TAG = Regex("<(/?)([A-Za-z_#0-9:!]+)(?::[^>]*)?>")
    private val LEGACY = Regex("[&$SECTION](#[0-9A-Fa-f]{6}|[0-9A-Fa-fK-Ok-oRr])")
    private val HEX_CODE = Regex("&#([0-9A-Fa-f]{6})")

    /** The customer's text in `&` codes: quotes around it dropped, MiniMessage tags turned into codes, `§` into `&`. */
    fun normalize(text: String): String {
        var value = text.trim()

        if (value.length >= 2 && (value.first() == '"' || value.first() == '\'') && value.last() == value.first()) {
            value = value.substring(1, value.length - 1)
        }

        value = value.replace(PROPERTIES_SECTION, "&").replace(SECTION, '&')

        return TAG.replace(value) { match ->
            val closing = match.groupValues[1] == "/"
            val name = match.groupValues[2].lowercase().let { ALIASES[it] ?: it }.removePrefix("color:").removePrefix("c:")

            when {
                name == "newline" || name == "br" -> if (closing) "" else "\\n"
                name in COLORS || name in DECORATIONS || HEX.matches(name) -> if (closing) "&r" else code(name)
                // Gradients, hover, click, …: no legacy form, the text inside stays.
                else -> ""
            }
        }
    }

    private val HEX = Regex("^#[0-9a-f]{6}$")

    private fun code(name: String): String = when {
        HEX.matches(name) -> "&$name"
        name in COLORS -> "&${COLORS.getValue(name)}"
        else -> "&${DECORATIONS.getValue(name)}"
    }

    /** `&#rrggbb` → the nearest of the 16 colours (`&a`, …). */
    private fun withoutHex(text: String): String = HEX_CODE.replace(text) { match ->
        val rgb = match.groupValues[1].toInt(16)

        "&" + RGB.minBy { (_, color) -> distance(rgb, color) }.key
    }

    private fun distance(a: Int, b: Int): Int {
        val r = (a shr 16 and 0xFF) - (b shr 16 and 0xFF)
        val g = (a shr 8 and 0xFF) - (b shr 8 and 0xFF)
        val bl = (a and 0xFF) - (b and 0xFF)

        return r * r + g * g + bl * bl
    }

    /** The `motd=` value of `server.properties`. */
    fun forProperties(text: String): String =
        LEGACY.replace(withoutHex(normalize(text))) { "$PROPERTIES_SECTION${it.groupValues[1].lowercase()}" }

    /** A `server.properties` MOTD in the customer's format. */
    fun fromProperties(value: String): String = normalize(value)

    /** MiniMessage for Velocity. */
    fun toMiniMessage(text: String): String {
        val legacy = normalize(text)
        val out = StringBuilder()
        var index = 0

        LEGACY.findAll(legacy).forEach { match ->
            out.append(escapeMini(legacy.substring(index, match.range.first)))

            val code = match.groupValues[1].lowercase()

            out.append(
                when {
                    code.startsWith("#") -> "<$code>"
                    else -> COLORS.entries.firstOrNull { it.value == code[0] }?.let { "<${it.key}>" }
                        ?: DECORATIONS.entries.first { it.value == code[0] }.let { "<${it.key}>" }
                }
            )
            index = match.range.last + 1
        }

        out.append(escapeMini(legacy.substring(index)))

        return out.toString().replace("\\n", "<newline>")
    }

    /** A `<` the customer typed as text stays text in MiniMessage. */
    private fun escapeMini(text: String) = text.replace("<", "\\<")

    /** Velocity's MOTD (MiniMessage) in the customer's format. */
    fun fromMiniMessage(value: String): String = normalize(value.replace("\\<", "\u0000")).replace("\u0000", "<")

    // velocity.toml ---------------------------------------------------------------------------------------------------------

    private val VELOCITY_MOTD = Regex("^motd\\s*=\\s*(\"(?:[^\"\\\\]|\\\\.)*\"|'[^']*')\\s*(#.*)?$")

    /** The MOTD of a `velocity.toml` (null = none set). */
    fun readVelocity(text: String?): String? = text?.lines()?.firstNotNullOfOrNull { line ->
        VELOCITY_MOTD.find(line.trim())?.groupValues?.get(1)?.let(::tomlString)
    }

    /** [text] with its top-level `motd` set to [motd] (the customer's text), every other line kept. */
    fun velocityWithMotd(text: String?, motd: String): String {
        val line = "motd = " + toml(toMiniMessage(motd))
        val lines = text?.lines()?.toMutableList() ?: mutableListOf()
        val firstSection = lines.indexOfFirst { it.trim().startsWith("[") }.let { if (it < 0) lines.size else it }
        val existing = (0 until firstSection).firstOrNull { lines[it].trim().startsWith("motd") && lines[it].contains('=') }

        if (existing != null) lines[existing] = line else lines.add(firstSection, line)

        return lines.joinToString("\n").let { if (it.endsWith("\n")) it else "$it\n" }
    }

    private fun toml(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun tomlString(raw: String): String = if (raw.startsWith("'")) raw.substring(1, raw.length - 1) else buildString {
        var i = 1

        while (i < raw.length - 1) {
            val c = raw[i]

            if (c == '\\' && i + 1 < raw.length - 1) {
                append(
                    when (val next = raw[i + 1]) {
                        'n' -> '\n'
                        't' -> '\t'
                        else -> next
                    }
                )
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }

    // BungeeCord config.yml ------------------------------------------------------------------------------------------------

    private val BUNGEE_MOTD = Regex("^([\\s-]*)motd:\\s*(.*)$")

    /** The range of the `listeners:` block (its first line after the key up to the next top-level key). */
    private fun listeners(lines: List<String>): IntRange? {
        val start = lines.indexOfFirst { it.trimEnd() == "listeners:" }.takeIf { it >= 0 } ?: return null
        val end = (start + 1 until lines.size).firstOrNull { lines[it].isNotBlank() && !lines[it].startsWith(" ") && !lines[it].startsWith("-") } ?: lines.size

        return start + 1 until end
    }

    /** The first listener's MOTD of a BungeeCord `config.yml` (null = none set). */
    fun readBungee(text: String?): String? {
        val lines = text?.lines() ?: return null
        val range = listeners(lines) ?: return null

        return range.firstNotNullOfOrNull { BUNGEE_MOTD.find(lines[it])?.groupValues?.get(2) }?.let(::yamlScalar)?.let(::normalize)
    }

    /** [text] with the first listener's `motd` set to [motd], every other line kept. */
    fun bungeeWithMotd(text: String?, motd: String): String {
        val value = "'" + withoutHex(normalize(motd)).replace("'", "''") + "'"
        val lines = text?.lines()?.toMutableList()
            ?: return "listeners:\n- host: 0.0.0.0:${HostInstall.GAME_PORT}\n  query_port: ${HostInstall.GAME_PORT}\n  motd: $value\n"
        val range = listeners(lines)

        if (range == null) {
            return text.trimEnd() + "\nlisteners:\n- host: 0.0.0.0:${HostInstall.GAME_PORT}\n  motd: $value\n"
        }

        val existing = range.firstOrNull { BUNGEE_MOTD.matches(lines[it]) }

        if (existing != null) {
            lines[existing] = BUNGEE_MOTD.find(lines[existing])!!.groupValues[1] + "motd: $value"
        } else {
            val first = range.firstOrNull { lines[it].trimStart().startsWith("- ") } ?: range.first
            val indent = lines.getOrElse(first) { "- " }.takeWhile { it == ' ' || it == '-' }.replace('-', ' ')

            lines.add(first + 1, "${indent}motd: $value")
        }

        return lines.joinToString("\n")
    }

    private fun yamlScalar(raw: String): String {
        val value = raw.trim()

        return when {
            value.length >= 2 && value.startsWith("'") && value.endsWith("'") -> value.substring(1, value.length - 1).replace("''", "'")
            value.length >= 2 && value.startsWith("\"") && value.endsWith("\"") -> tomlString(value)
            else -> value
        }
    }

    // Per software ----------------------------------------------------------------------------------------------------------

    /** The MOTD of the server in [directory] in the customer's format (null = none / Bedrock). */
    fun read(directory: File, software: String?, properties: Map<String, String>): String? = when (software?.uppercase()) {
        HostSoftwareResolver.VELOCITY -> readVelocity(File(directory, "velocity.toml").takeIf { it.isFile }?.readText())?.let(::fromMiniMessage)
        HostSoftwareResolver.BUNGEECORD -> readBungee(File(directory, "config.yml").takeIf { it.isFile }?.readText())
        else -> properties["motd"]?.let(::fromProperties)
    }

    /** Writes [motd] where the server in [directory] reads it; false = `server.properties` (the caller merges it). */
    fun writeProxy(directory: File, software: String?, motd: String): Boolean = when (software?.uppercase()) {
        HostSoftwareResolver.VELOCITY -> File(directory, "velocity.toml").let { file ->
            file.writeText(velocityWithMotd(file.takeIf { it.isFile }?.readText(), motd))
            true
        }

        HostSoftwareResolver.BUNGEECORD -> File(directory, "config.yml").let { file ->
            file.writeText(bungeeWithMotd(file.takeIf { it.isFile }?.readText(), motd))
            true
        }

        else -> false
    }
}
