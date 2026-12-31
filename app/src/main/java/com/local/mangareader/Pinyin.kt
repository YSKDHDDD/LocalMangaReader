package com.local.mangareader

import java.nio.charset.Charset

/**
 * 取汉字拼音首字母，纯本地实现、不依赖任何第三方库。
 * 原理：GB2312 一级汉字（常用字）按拼音顺序排列，只要记下每个声母的起始编码做区间判断即可；
 * 二级生僻字和符号无法判断时退化为原字符，搜索仍然可以按书名本身命中。
 */
object Pinyin {
    private val LETTERS = "abcdefghjklmnopqrstwxyz"
    /** 各声母第一个字在 GB2312 里的编码：啊 芭 擦 搭 蛾 发 噶 哈 击 喀 垃 妈 拿 哦 啪 期 然 撒 塌 挖 昔 压 匝 */
    private val BOUNDS = intArrayOf(
        0xB0A1, 0xB0C5, 0xB2C1, 0xB4EE, 0xB6EA, 0xB7A2, 0xB8C1, 0xB9FE,
        0xBBF7, 0xBFA6, 0xC0AC, 0xC2E8, 0xC4C3, 0xC5B6, 0xC5BE, 0xC6DA,
        0xC8BB, 0xC8F6, 0xCBFA, 0xCDDA, 0xCEF4, 0xD1B9, 0xD4D1
    )
    private const val FIRST = 0xB0A1
    private const val LAST = 0xD7F9
    private val gbk: Charset? = runCatching { Charset.forName("GBK") }.getOrNull()

    private fun initial(ch: Char): Char {
        if (ch.code < 128) return ch.lowercaseChar()
        val cs = gbk ?: return ch
        val bytes = runCatching { ch.toString().toByteArray(cs) }.getOrNull() ?: return ch
        if (bytes.size != 2) return ch
        val code = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        if (code < FIRST || code > LAST) return ch
        var idx = 0
        for (i in BOUNDS.indices) {
            if (code >= BOUNDS[i]) idx = i else break
        }
        return LETTERS[idx]
    }

    /** 标题首字母串，例如「阿凡达」→「afd」；空格去掉，英文数字保留为小写 */
    fun initials(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch.isWhitespace()) continue
            sb.append(initial(ch))
        }
        return sb.toString()
    }
}
