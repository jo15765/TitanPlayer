package com.titanplayer.core

import java.net.URI

object SourceValidator {
    data class Result(
        val normalizedUrl: String = "",
        val normalizedMac: String = "",
        val error: String? = null,
        val errorField: Field? = null
    ) {
        val isValid: Boolean get() = error == null
    }

    enum class Field { Url, Username, Password, Mac }

    fun validate(
        kind: SourceKind,
        rawUrl: String,
        rawUsername: String,
        rawPassword: String,
        rawMac: String
    ): Result {
        val trimmedUrl = rawUrl.trim()
        if (trimmedUrl.isEmpty()) {
            val label = when (kind) {
                SourceKind.M3uUrl -> "playlist URL"
                SourceKind.Stalker -> "portal URL"
                else -> "server URL"
            }
            return Result(error = "Enter a $label.", errorField = Field.Url)
        }

        val withScheme = if (trimmedUrl.startsWith("http://", true) || trimmedUrl.startsWith("https://", true)) {
            trimmedUrl
        } else {
            "http://$trimmedUrl"
        }

        val uri = try {
            URI(withScheme)
        } catch (_: Exception) {
            return Result(error = "Enter a valid http:// or https:// URL.", errorField = Field.Url)
        }

        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host.orEmpty()
        if ((scheme != "http" && scheme != "https") || host.isBlank() || host.contains(' ')) {
            return Result(error = "Enter a valid server address (e.g. http://example.com:8080).", errorField = Field.Url)
        }
        if (uri.port != -1 && uri.port !in 1..65535) {
            return Result(error = "Port number must be between 1 and 65535.", errorField = Field.Url)
        }

        val user = rawUsername.trim()
        val pass = rawPassword
        when (kind) {
            SourceKind.Xtream -> {
                if (user.isEmpty()) {
                    return Result(error = "Enter your Xtream username.", errorField = Field.Username)
                }
                if (pass.isEmpty()) {
                    return Result(error = "Enter your Xtream password.", errorField = Field.Password)
                }
                return Result(normalizedUrl = withScheme)
            }
            SourceKind.M3uUrl -> {
                if (user.isNotEmpty() && pass.isEmpty()) {
                    return Result(error = "Enter a password for this username (or clear username).", errorField = Field.Password)
                }
                if (pass.isNotEmpty() && user.isEmpty()) {
                    return Result(error = "Enter a username for this password (or clear password).", errorField = Field.Username)
                }
                return Result(normalizedUrl = withScheme)
            }
            SourceKind.Stalker -> {
                val hex = rawMac.filter { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
                if (hex.length != 12) {
                    return Result(error = "Enter a valid 12-character MAC address (e.g. 00:1A:79:12:34:56).", errorField = Field.Mac)
                }
                if (user.isNotEmpty() && pass.isEmpty()) {
                    return Result(error = "Enter a password for this username (or clear username).", errorField = Field.Password)
                }
                if (pass.isNotEmpty() && user.isEmpty()) {
                    return Result(error = "Enter a username for this password (or clear password).", errorField = Field.Username)
                }
                return Result(
                    normalizedUrl = withScheme,
                    normalizedMac = StalkerClient.normalizeMac(rawMac)
                )
            }
            SourceKind.M3uFile -> {
                return Result(error = "Choose a playlist URL, Xtream, or Stalker login.", errorField = Field.Url)
            }
        }
    }

    fun defaultNameFor(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) trimmed else "http://$trimmed"
        val host = runCatching { URI(withScheme).host }.getOrNull().orEmpty()
        return host.removePrefix("www.").ifBlank { "My Playlist" }
    }
}
