package com.klischa.llmnotes.security

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * Единые правила для URL, которые приложение открывает или загружает.
 *
 * Блокируются loopback, link-local, частные диапазоны, CGNAT, multicast,
 * IPv6 ULA и служебные имена (`localhost`, `*.local`, `*.internal`).
 * Это защищает встроенный браузер и загрузчики от SSRF к локальным сервисам.
 */
object NetworkPolicy {
    private val NUMERIC_HOST = Regex("^[0-9.]+$")
    private val HEX_IPV4 = Regex("^0x[0-9a-f]+$")

    fun isBlockedHost(host: String?): Boolean {
        val normalized = host
            ?.trim()
            ?.lowercase(Locale.US)
            ?.trimEnd('.')
            .orEmpty()
        if (normalized.isEmpty()) return true
        if (normalized == "localhost" ||
            normalized.endsWith(".localhost") ||
            normalized.endsWith(".local") ||
            normalized.endsWith(".internal") ||
            normalized.endsWith(".localdomain")
        ) {
            return true
        }
        val literal = normalized.removeSurrounding("[", "]")
        if (looksLikeIpLiteral(literal)) {
            val address = try {
                InetAddress.getByName(literal)
            } catch (_: Exception) {
                return true
            }
            return isPrivateOrLocalAddress(address)
        }
        return false
    }

    fun isPrivateOrLocalAddress(address: InetAddress): Boolean {
        if (address.isLoopbackAddress ||
            address.isAnyLocalAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return true
        }
        val bytes = address.address
        if (address is Inet4Address && bytes.size == 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // 100.64.0.0/10 (CGNAT), 198.18.0.0/15 (benchmark), 240.0.0.0/4 (reserved)
            if (b0 == 100 && b1 in 64..127) return true
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
            if (b0 >= 240) return true
        }
        if (address is Inet6Address && bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            // fc00::/7 unique local addresses
            if ((b0 and 0xFE) == 0xFC) return true
            val zeroPrefix = (0..9).all { bytes[it].toInt() == 0 }
            val mapped = zeroPrefix &&
                (bytes[10].toInt() and 0xFF) == 0xFF &&
                (bytes[11].toInt() and 0xFF) == 0xFF
            val nat64 = (bytes[0].toInt() and 0xFF) == 0x00 &&
                (bytes[1].toInt() and 0xFF) == 0x64 &&
                (bytes[2].toInt() and 0xFF) == 0xFF &&
                (bytes[3].toInt() and 0xFF) == 0x9B
            if (mapped || nat64) {
                val ipv4 = byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
                return isPrivateOrLocalAddress(InetAddress.getByAddress(ipv4))
            }
        }
        return false
    }

    private fun looksLikeIpLiteral(host: String): Boolean =
        host.contains(':') || NUMERIC_HOST.matches(host) || HEX_IPV4.matches(host)

    /** Синтаксическая проверка http/https URL без DNS-запроса. */
    fun isPublicHttpUrl(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        if (uri.userInfo != null) return false
        return !isBlockedHost(host)
    }

    /** Строгая проверка пользовательских https-ссылок (только public host, без credentials). */
    fun isHttpsPublicUrl(url: String): Boolean {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host ?: return false
        if (uri.userInfo != null) return false
        return !isBlockedHost(host)
    }

    /**
     * Резолвит hostname и отклоняет любой ответ DNS, указывающий на локальный/частный адрес.
     * Вызывается непосредственно перед сетевым запросом для снижения риска DNS rebinding.
     */
    fun resolvesToPublicAddress(host: String): Boolean {
        val normalized = host.trim().lowercase(Locale.US).trimEnd('.').removeSurrounding("[", "]")
        if (normalized.isEmpty() || isBlockedHost(normalized)) return false
        if (looksLikeIpLiteral(normalized)) return true
        return try {
            val addresses = InetAddress.getAllByName(normalized)
            addresses.isNotEmpty() && addresses.none { isPrivateOrLocalAddress(it) }
        } catch (_: Exception) {
            false
        }
    }
}
