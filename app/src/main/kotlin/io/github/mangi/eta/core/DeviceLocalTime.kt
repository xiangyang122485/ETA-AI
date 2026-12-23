package io.github.mangi.eta.core

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale
import org.json.JSONObject

/**
 * 设备时间列的成品本地值。
 *
 * 只把 13 位毫秒或 10 位秒交给模型，等于让它自己心算时区——算错就把时间讲错，而且它无从知道自己算错。
 * 这里按设备时区一次算好，口径与日历、通话记录、便签已有的 `*_local` 一致。
 * 原始列一律保留：本地值是为了让它开口说话，不是为了替它做筛选和排序。
 */
internal object DeviceLocalTime {
    enum class Unit {
        MILLISECONDS,
        SECONDS,
    }

    const val SUFFIX = "_local"

    /** 报错文案与工具说明都引这一句：教模型怎么写的时候，四处各写一套就会互相漂移。 */
    const val EXAMPLE = "2026-10-05 08:00:00 +08:00"

    /**
     * 写与读都按 ROOT 的数字来：跟随默认区域的话，机器换成用东阿拉伯数字的区域，
     * 我们发出去的那一列就成了另一种字形，模型照抄回来会被自己的时间判非法参数。
     */
    private val FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX", Locale.ROOT)

    fun of(
        value: Long,
        unit: Unit,
    ): String = of(
        if (unit == Unit.SECONDS) Instant.ofEpochSecond(value) else Instant.ofEpochMilli(value),
        ZoneId.systemDefault(),
    )

    /** 时刻要落在指定时区（便签按来源声明的 zone 读，日历按设备时区读）时走这条，写法仍然是同一份。 */
    fun of(
        instant: Instant,
        zone: ZoneId,
    ): String = instant.atZone(zone).toOffsetDateTime().format(FORMAT)

    /** 已经是 `Instant` 的出口走这条：省得每个调用点自己声明单位，格式仍然是同一份。 */
    fun of(instant: Instant): String = of(instant.toEpochMilli(), Unit.MILLISECONDS)

    /**
     * 时刻自带时区（按注入 clock 取出的本地时间）时走这条：偏移照它自己写，不换设备时区。
     *
     * `get_current_context` 在同一份结果里还给了 `timezone`——datetime 的偏移若按 JVM 默认时区算，
     * 两者会在模型眼前对不上，而它没有第二条路可核对。
     */
    fun of(time: ZonedDateTime): String = time.toOffsetDateTime().format(FORMAT)

    /**
     * 就地补 `<key>_local`；值缺失、非数字或不大于零都不补。
     *
     * MediaStore 用 0 表示"没有这个时间"（例如非相机图片的 `datetaken`），补出来会是一个 1970 的假时刻，
     * 比让模型自己换算更糟。
     *
     * 来源把单位登记错时这层不做"看起来更像"的纠正：换算结果会明显落到 1970 年或几万年之后，
     * 让它在结果里就荒谬，比悄悄圆回来好查。
     */
    fun attach(
        row: JSONObject,
        key: String,
        unit: Unit,
    ): JSONObject {
        val raw = row.opt(key)
        val value: Long? = (raw as? Number)?.toLong() ?: (raw as? String)?.toLongOrNull()
        if (value == null || value <= 0L) return row
        return row.put("$key$SUFFIX", of(value, unit))
    }

    fun attachMillis(row: JSONObject, key: String): JSONObject = attach(row, key, Unit.MILLISECONDS)

    fun attachSeconds(row: JSONObject, key: String): JSONObject = attach(row, key, Unit.SECONDS)

    /**
     * 读回模型写回来的时刻；读不回来等于让它把同一句话换个写法再试一遍。
     *
     * 必须认本家写法：`of` 发出去的就是这个样子，全树的 `*_local` 列也是（#145–#147）。模型照着结果里
     * 看到的那一列填 `start_time`/`end_time`，而各条站点原先只认带 `T` 的 ISO——那等于我们自己发的
     * 输出被判成非法参数，报错看起来还像模型写错了。
     *
     * 偏移一律要写：省掉偏移再按设备时区补，等于让同一串在不同站点是两个时刻——
     * `search_personal_data` 一直拒没写偏移的时间，日历若改成"默认设备时区"，模型看到的合法输入就只剩
     * 一半。三种收法都自带时区：`Z`、`+08:00`，以及本家那一列跟在空格后面的偏移。
     * 只给日期（`2026-10-28`）不接：当作 00:00 看着无害，但同一串落在窗口终点上就把那一天整段抹掉，
     * 空结果会被讲成"那天没有日程"——比报参数无效难查得多，宁缺勿假。
     * 裸 epoch 数字同样不接：10 位秒和 13 位毫秒混在各来源里，位数猜错就换成另一个时刻。
     */
    fun parse(value: String): Instant? {
        val text = value.trim()
        if (text.isEmpty()) return null
        // 已经承诺过的 ISO 一律先按原样认：Z、带冒号偏移、亚秒都走这条路。
        runCatching { return OffsetDateTime.parse(text).toInstant() }
        return readHouse(text)?.toInstant()
    }

    /**
     * 按本家写法读回时刻，连偏移一起带回来；读不到返回 null。
     *
     * 结果里的 `*_local`、会话库里已经存着的那一列都是这个样子。写这一头的 pattern 只许留在这里：
     * 别处再手抄一份 `"yyyy-MM-dd HH:mm:ss XXX"`，改的时候就会只改一边——发出去的和读回来的悄悄对不上。
     * 分隔符认空格与 `T` 两种：模型会把它们混着用，而偏移紧贴秒的那种紧凑 ISO 不归这一头（`parse` 先按 ISO 认掉）。
     */
    fun readHouse(value: String): OffsetDateTime? =
        sequenceOf(HOUSE, HOUSE_T)
            .mapNotNull { runCatching { OffsetDateTime.from(it.parse(value.trim())) }.getOrNull() }
            .firstOrNull()

    private fun house(separator: Char) = DateTimeFormatterBuilder()
        .appendPattern("yyyy-MM-dd")
        .appendLiteral(separator)
        .appendPattern("HH:mm[:ss]")
        .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).optionalEnd()
        .appendLiteral(' ')
        .appendPattern("XXX")
        .toFormatter(Locale.ROOT)

    private val HOUSE = house(' ')

    private val HOUSE_T = house('T')
}
