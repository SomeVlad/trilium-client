package ru.vlad.triliumnotes.data

import java.security.MessageDigest
import java.util.HexFormat

internal fun sha256Hex(value: String): String = HexFormat.of().formatHex(
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
)
