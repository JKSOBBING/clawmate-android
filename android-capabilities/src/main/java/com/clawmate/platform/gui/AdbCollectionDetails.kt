package com.clawmate.platform.gui

import kotlinx.coroutines.CancellationException

/** Reads an order list and its details through the same target-bound visual session. */
internal class AdbCollectionDetails(
    private val decider: AdbCollectionDecider,
    private val port: AdbWorkflowScreenPort,
    private val label: String,
    listPage: String,
    private val review: DailyReview?,
) {
    data class Page(
        val matches: Boolean,
        val rows: List<String>,
        val end: Boolean,
        val partial: Boolean,
        val detailsRead: Int,
    )

    private val expectedList = "$listPage。当前必须是订单列表，不能是单笔订单详情、价格弹层、支付或重新下单的页面。"
    private val seenIds = mutableSetOf<String>()
    private val seenFallbackRows = mutableSetOf<String>()
    val reviewIds = mutableMapOf<String, String>()

    suspend fun page(limit: Int, frame: WorkflowVisualObservation): Page {
        val listed = decider.inspect(port, label, expectedList,
            "每张可见订单卡片一项，按屏幕顺序抄录能唯一定位它的商家、状态、商品摘要、件数及其他可见区别。" +
                "text 保留订单原文，用「｜」分隔，第一段是商家，第二段是状态；看不到状态则留空。" +
                "不要抄录导航、推荐或再次购买按钮。不要根据列表价格推断实付金额。", frame)
        if (!listed.matches) return Page(false, emptyList(), false, true, 0)

        val rows = mutableListOf<String>()
        var partial = listed.entries.size > limit
        var detailsRead = 0
        val repeatedLabels = listed.entries.groupingBy(CollectionEntry::text).eachCount()
        for (entry in listed.entries.take(limit)) {
            val card = entry.text
            val detail = if (repeatedLabels[card] == 1) visit(card) else null
            if (detail == null) {
                partial = true
                if (review == null && seenFallbackRows.add(card)) rows += "$card · 详情未核验"
                continue
            }
            detailsRead++
            if (review != null && !review.matches(detail.orderTime, review.now())) {
                partial = partial || detail.orderTime.isEmpty()
                continue
            }
            val id = detail.orderId
            if (id.isNotEmpty() && !seenIds.add(id)) continue
            val text = detail.summary(card, includeDate = review != null)
            if (id.isEmpty() && !seenFallbackRows.add(text)) continue
            partial = partial || !detail.complete
            if (id.isNotEmpty()) reviewIds[text] = id
            rows += text
        }
        return Page(true, rows, listed.end, partial, detailsRead)
    }

    private suspend fun visit(card: String): OrderDetail? {
        val expectedDetail = "当前是列表原文为「$card」的单笔订单详情，含订单信息或订单编号。" +
            "商家及其他可见证据须一致，价格弹层遮挡详情或无法唯一核对时返回不匹配。"
        val detail = try {
            decider.navigate(port, label, "只打开订单列表中原文为「$card」的这笔订单详情。" +
                "仅在同一屏中能唯一识别该卡片时点击，找不到时停止，不翻动订单列表。" +
                "不要点击支付、再次购买、评价、退款或其他业务操作。", limit = 5)
            inspectDetail(expectedDetail)?.let { readAdditionalFields(expectedDetail, it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (declined: CollectionDeclined) {
            throw declined
        } catch (_: IllegalStateException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        // Do not continue to another card until the order list is visible again.
        restoreList()
        return detail
    }

    private suspend fun readAdditionalFields(expectedDetail: String, initial: OrderDetail): OrderDetail {
        var detail = initial
        if (initial.disclosureVisible && !initial.complete) {
            decider.navigate(port, label, "在这笔已核实的订单详情内只展开可见的「价格明细」或「费用明细」。" +
                "核实已看到展开后的费用项。不要切换订单或点击支付、下单等业务按钮。", limit = 4)
            val price = inspectDetail("这笔订单刚打开的价格明细区域或弹层，画面必须清楚显示费用标签。")
            if (price != null) detail = detail.merge(price)
            val expanded = inspectDetail(expectedDetail)
            if (expanded != null) {
                detail = detail.merge(expanded)
            } else {
                requireAccepted(port.back())
                val restored = inspectDetail(expectedDetail) ?: return detail
                detail = detail.merge(restored)
            }
        }
        for (attempt in 1..2) {
            if (detail.orderId.isNotEmpty() && (review == null || detail.orderTime.isNotEmpty())) break
            val frame = awaitCollectionFrame(port, includePng = false).screen
            requireAccepted(port.swipe(frame.width / 2, frame.height * 4 / 5, frame.width / 2, frame.height / 3, 600))
            val lower = inspectDetail(expectedDetail) ?: break
            detail = detail.merge(lower)
        }
        return detail
    }

    private suspend fun inspectDetail(expectedPage: String): OrderDetail? {
        port.waitStable(1_200)
        val result = decider.inspect(port, label, expectedPage,
            "每个看清的字段单独返回一个条目，text 写「字段名：可见原文」。字段名只允许：商家、状态、商品、件数、实付、订单号、下单时间、明细入口。" +
                "商品逐项返回；件数只取注明总件数的文字。实付只取紧邻「实付」「实付款」「实付金额」的金额，绝不使用原价、优惠、配送费、退款或商品小计。" +
                "订单号必须紧邻「订单号」或「订单编号」。下单时间必须紧邻「下单时间」或「订单创建时间」，不返回支付时间或送达时间。" +
                "能看到可展开的「价格明细」或「费用明细」时，补一项「明细入口：价格明细」或「明细入口：费用明细」。没有看到的字段省略。")
        if (!result.matches) return null
        return OrderDetail.from(result.entries.map(CollectionEntry::text))
    }

    private suspend fun restoreList() {
        repeat(3) { attempt ->
            port.waitStable(1_200)
            val screen = decider.inspect(port, label, expectedList, "只核实已返回订单列表。items 为空数组。")
            if (screen.matches) return
            if (attempt < 2) requireAccepted(port.back())
        }
        error("返回后未核实到订单列表，已停止采集")
    }
}

private data class OrderDetail(
    val merchant: String,
    val state: String,
    val products: List<String>,
    val count: String,
    val paid: String,
    val orderId: String,
    val orderTime: String,
    val disclosureVisible: Boolean,
) {
    private val productsComplete get() = products.isNotEmpty() &&
        products.sumOf { quantitySuffix.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: 1 } == count.toIntOrNull()
    val complete get() = productsComplete && paid.isNotEmpty()

    fun merge(other: OrderDetail): OrderDetail {
        check(orderId.isEmpty() || other.orderId.isEmpty() || orderId == other.orderId) { "订单号发生变化，未合并详情" }
        check(orderTime.isEmpty() || other.orderTime.isEmpty() || orderTime == other.orderTime) { "下单时间发生变化，未合并详情" }
        check(count.isEmpty() || other.count.isEmpty() || count == other.count) { "商品件数读数不一致，未合并详情" }
        check(paid.isEmpty() || other.paid.isEmpty() || paid.toBigDecimal().compareTo(other.paid.toBigDecimal()) == 0) {
            "实付金额读数不一致，未合并详情"
        }
        return copy(
            merchant = merchant.ifEmpty { other.merchant },
            state = state.ifEmpty { other.state },
            products = (products + other.products).distinct(),
            count = count.ifEmpty { other.count },
            paid = paid.ifEmpty { other.paid },
            orderId = orderId.ifEmpty { other.orderId },
            orderTime = orderTime.ifEmpty { other.orderTime },
        )
    }

    fun summary(card: String, includeDate: Boolean): String {
        val listFields = card.split('｜', '|').map(String::trim)
        return listOfNotNull(
            orderTime.takeIf { includeDate && it.isNotEmpty() }?.let { "下单时间 $it" },
            merchant.ifEmpty { listFields.first() },
            state.ifEmpty { listFields.getOrNull(1).orEmpty().ifEmpty { "状态未核验" } },
            products.joinToString("、").let { names ->
                when {
                    names.isEmpty() -> "商品名未核验"
                    productsComplete -> names
                    else -> "$names（商品明细未读全）"
                }
            },
            count.takeIf(String::isNotEmpty)?.let { "共${it}件" } ?: "件数未核验",
            paid.takeIf(String::isNotEmpty)?.let { "实付 ¥$it" } ?: "实付金额未核验",
            orderId.takeIf(String::isNotEmpty)?.let { "单号尾号 ${it.takeLast(6)}" },
        ).joinToString(" · ")
    }

    companion object {
        private val count = Regex("""^(?:共\s*)?([1-9]\d{0,2})\s*(?:件|份|个)?$""")
        private val quantitySuffix = Regex("""[×xX✕]\s*([1-9]\d{0,2})\s*$""")
        private val amount = Regex("""^[¥￥]?\s*(\d{1,8}(?:\.\d{1,2})?)\s*(?:元)?$""")
        private val orderId = Regex("""^[A-Za-z0-9_-]{8,40}$""")

        fun from(lines: List<String>): OrderDetail {
            val values = lines.mapNotNull { line ->
                val separator = line.indexOfAny(charArrayOf('：', ':'))
                if (separator < 0) return@mapNotNull null
                val value = line.substring(separator + 1).trim()
                if (value.isEmpty() || value in setOf("未显示", "看不清", "无法识别", "未核验")) return@mapNotNull null
                line.substring(0, separator).trim() to value
            }.groupBy({ it.first }, { it.second })
            fun value(field: String) = values[field].orEmpty().distinct().singleOrNull().orEmpty()
            return OrderDetail(
                merchant = value("商家"),
                state = value("状态"),
                products = values["商品"].orEmpty().distinct(),
                count = count.matchEntire(value("件数"))?.groupValues?.get(1).orEmpty(),
                paid = amount.matchEntire(value("实付"))?.groupValues?.get(1).orEmpty(),
                orderId = value("订单号").takeIf { orderId.matches(it) && it.any(Char::isDigit) }.orEmpty(),
                orderTime = value("下单时间"),
                disclosureVisible = value("明细入口") in setOf("价格明细", "费用明细"),
            )
        }
    }
}
