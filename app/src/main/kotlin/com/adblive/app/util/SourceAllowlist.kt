package com.adblive.app.util

import java.net.Inet6Address
import java.net.InetAddress

/** 解析并校验来源白名单（IP 或 CIDR，一行或多空格分隔一条），并规范化为网络地址。 */
object SourceAllowlist {
    fun normalize(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (raw in text.lineSequence()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            for (token in line.split(Regex("\\s+"))) {
                val entry = token.trim()
                if (entry.isEmpty()) continue
                val canon = canonicalize(entry) ?: throw IllegalArgumentException(entry)
                out.add(canon)
            }
        }
        return out.toList()
    }

    private fun isDigits(s: String): Boolean = s.isNotEmpty() && s.all { it in '0'..'9' }

    /** 返回规范化后的地址（CIDR 主机位清零，拒绝前导零/混合格式）；非法返回 null。 */
    private fun canonicalize(entry: String): String? {
        val slash = entry.indexOf('/')
        if (slash >= 0 && entry.indexOf('/', slash + 1) >= 0) return null
        val addr = if (slash >= 0) entry.substring(0, slash) else entry
        if (addr.isEmpty()) return null
        val prefix: Int?
        if (slash >= 0) {
            val p = entry.substring(slash + 1)
            if (!isDigits(p) || p.length > 3) return null
            prefix = p.toIntOrNull() ?: return null
        } else {
            prefix = null
        }

        if (addr.contains(':')) {
            // 只接受纯十六进制/冒号的 IPv6 文本；拒绝 IPv4-mapped 等混合写法，避免与 ip6tables 归类不一致
            if (!addr.matches(Regex("[0-9A-Fa-f:]+"))) return null
            if (prefix != null && prefix !in 0..128) return null
            val parsed = try { InetAddress.getByName(addr) } catch (_: Exception) { return null }
            if (parsed !is Inet6Address) return null
            val bits = prefix ?: 128
            val masked = maskBytes(parsed.address, bits)
            val canon = try { InetAddress.getByAddress(masked).hostAddress } catch (_: Exception) { return null }
            return if (slash >= 0) canon + "/" + bits else canon
        }

        val parts = addr.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (!isDigits(p) || p.length > 3) return null
            if (p.length > 1 && p[0] == '0') return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        val bits = prefix ?: 32
        if (bits !in 0..32) return null
        val masked = maskBytes(bytes, bits)
        val canon = try { InetAddress.getByAddress(masked).hostAddress } catch (_: Exception) { return null }
        return if (slash >= 0) canon + "/" + bits else canon
    }

    private fun maskBytes(src: ByteArray, prefix: Int): ByteArray {
        val out = src.copyOf()
        for (i in out.indices) {
            val start = i * 8
            when {
                prefix >= start + 8 -> {}
                prefix <= start -> out[i] = 0
                else -> {
                    val keep = prefix - start
                    val mask = (0xFF shl (8 - keep)) and 0xFF
                    out[i] = (out[i].toInt() and mask).toByte()
                }
            }
        }
        return out
    }

    /** 判断 ip 是否被 entries（规范化后的 IP/CIDR 列表）中的某一条覆盖。 */
    fun isCovered(entries: List<String>, ip: String): Boolean {
        val target = parse(ip) ?: return false
        for (entry in entries) {
            val rule = parse(entry) ?: continue
            if (rule.first.size != target.first.size) continue
            if (prefixMatches(target.first, rule.first, rule.second)) return true
        }
        return false
    }

    private fun parse(entry: String): Pair<ByteArray, Int>? {
        val canon = canonicalize(entry) ?: return null
        val slash = canon.indexOf('/')
        val addrStr = if (slash >= 0) canon.substring(0, slash) else canon
        val prefix = if (slash >= 0) canon.substring(slash + 1).toIntOrNull() ?: return null else null
        val bytes = try { InetAddress.getByName(addrStr).address } catch (_: Exception) { return null }
        return bytes to (prefix ?: (bytes.size * 8))
    }

    private fun prefixMatches(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        var bits = prefix
        for (i in a.indices) {
            if (bits <= 0) return true
            val full = if (bits >= 8) 8 else bits
            val mask = (0xFF shl (8 - full)) and 0xFF
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
            bits -= 8
        }
        return true
    }
}
