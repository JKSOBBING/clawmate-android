package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.VisibleTextLine
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** Classifies a popup from the current target window. A dismissal still needs a fresh observation. */
internal object WorkflowPopup {
    sealed interface Decision
    data object None : Decision
    data object Wait : Decision
    data object NeedsUser : Decision
    data class Dismiss(val label: String, val bounds: List<Int>, val fingerprint: Int) : Decision

    private val adCloseLabels = setOf("关闭广告", "跳过广告", "closead", "skipad")
    private val closeLabels = adCloseLabels + setOf("关闭", "关闭弹窗", "关闭提示", "close", "dismiss")
    private val dismissLabels = closeLabels + setOf(
        "知道了", "我知道了", "明白了", "稍后", "稍后再说", "以后再说", "下次再说", "暂不", "暂不更新", "暂不使用",
        "不用了", "跳过", "取消", "gotit", "notnow", "maybelater", "later", "skip", "cancel",
    )
    private val otherChoices = setOf(
        "确定", "确认", "继续", "立即体验", "开始使用", "去看看", "查看详情", "查看", "了解详情", "了解更多",
        "开启", "立即开启", "开启青少年模式", "立即更新", "立即升级", "更新", "同意", "允许", "拒绝", "不允许",
        "登录", "提交", "保存", "ok", "continue", "learnmore", "updatenow", "enable", "allow", "deny", "confirm",
    )
    private val noticeTitle = Regex(
        "(?:青少年(?:保护)?模式|未成年人(?:保护)?模式|青少年守护|防沉迷|版本更新|版本升级|应用更新|应用升级|发现新版本|新版本可用|更新提示|欢迎使用|" +
            "新手引导|功能介绍|功能引导|新功能|使用提示|操作提示|活动公告|活动提醒|活动推荐|系统公告|限时活动|推广活动|赞助推广)" +
            "(?:提醒|提示|须知|介绍|公告)?|(?:updateavailable|newversionavailable|whatsnew|welcome|quickstart|tutorial)",
    )
    private val adTitles = setOf("广告", "ad")
    private val commonTitles = adTitles + setOf("提示", "温馨提示", "温馨提醒", "友情提示", "提醒", "notice", "reminder", "information")
    private val contextDependentLabels = setOf("取消", "跳过", "cancel", "skip")
    private val acknowledgments = setOf("我知道了", "知道了", "明白了", "稍后再说", "下次再说", "gotit", "notnow", "maybelater")
    private val userAction = Regex(
        "密码|验证码|人机验证|安全验证|实名认证|身份验证|请(?:先)?登录|登录后|登录(?:账号|帐号|账户)|手机号登录|" +
            "请(?:输入|填写|选择|上传)|(?:输入|填写)(?:姓名|手机号码?|身份证|地址|邮箱|账号)|" +
            "权限|是否允许|允许访问|允许发送通知|想要访问|访问(?:您的|你的)|系统设置|隐私政策|用户协议|条款|授权|" +
            "支付|付款|转账|扣款|充值|续费|订阅|确认订单|提交订单|立即购买|确认收货|退款|取消订单|" +
            "删除|清空|永久移除|清除数据|注销|退出登录|放弃修改|未保存|草稿|恢复出厂|安装未知|" +
            "password|passcode|captcha|verificationcode|signinto|loginto|loginrequired|permission|accessyour|" +
            "privacypolicy|terms(?:ofuse|ofservice)|authorize|payment|checkout|purchase|subscription|delete|" +
            "unsaved|discardchanges|factoryreset",
    )
    private val userChoices = setOf("登录", "注册", "同意", "允许", "提交", "保存", "signin", "signup", "allow", "agree", "submit", "save")

    private data class Row(val raw: VisibleTextLine, val key: String) {
        val top get() = raw.bounds[1]
        val right get() = raw.bounds[2]
        val bottom get() = raw.bounds[3]
        val left get() = raw.bounds[0]
        val x get() = (left + right) / 2
        val y get() = (top + bottom) / 2
        val buttonSize get() = right - left <= 440 && bottom - top <= 105
        val dismiss get() = buttonSize && key in dismissLabels
        val option get() = buttonSize && key in otherChoices
        val notice get() = noticeTitle.matches(key)
        val genericNotice get() = key in commonTitles
        val sensitive get() = userAction.containsMatchIn(key) || key in userChoices
    }

    fun classify(rows: List<VisibleTextLine>, separateWindow: Boolean = false): Decision {
        val observed = rows.mapNotNull(::validRow)
        val panel = if (separateWindow) observed else modalRows(observed)
        if (panel.isEmpty()) return if (separateWindow) Wait else None
        if (panel.any { it.sensitive }) return NeedsUser
        val button = panel.singleOrNull { it.dismiss } ?: return Wait
        val titles = panel.filter { it.notice || it.genericNotice }.map { it.key }.distinct().sorted()
        val strongNotice = panel.any { it.notice }
        val genericNotice = titles.isNotEmpty() && button.key !in contextDependentLabels &&
            (titles.any { it !in adTitles } || button.key in adCloseLabels)
        // A known separate modal can also have an explicit close button alongside its message.
        val explicitClose = separateWindow && button.key in closeLabels && panel.any { it !== button && message(it) }
        if (!strongNotice && !genericNotice && !explicitClose) return Wait
        if (observed.any { it !== button && button.x in it.left..it.right && button.y in it.top..it.bottom }) return Wait
        val context = if (strongNotice) titles else titles + panel.firstOrNull(::message)?.key.orEmpty()
        val fingerprint = (context + button.key).hashCode()
        return Dismiss(button.raw.text.trim(), button.raw.bounds.toList(), fingerprint)
    }

    private fun validRow(raw: VisibleTextLine): Row? {
        if (raw.bounds.size != 4 || raw.bounds.any { it !in 0..999 } ||
            raw.bounds[0] >= raw.bounds[2] || raw.bounds[1] >= raw.bounds[3]) return null
        val key = Normalizer.normalize(raw.text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
            .filterNot(Char::isWhitespace).trim('：', ':', '。', '！', '!', '？', '?')
        return if (key.isEmpty()) null else Row(raw, key)
    }

    private fun modalRows(rows: List<Row>): List<Row> {
        val center = rows.filter { it.x in 105..895 && it.y in 180..935 }
        val panels = center.filter { it.y >= 240 && it.x in 245..755 && (it.notice || it.genericNotice || it.sensitive) }
            .mapNotNull { title ->
                val body = center.filter { it.top >= title.bottom && it.y - title.bottom <= 395 }
                val action = body.any { it.option || it.dismiss || it.sensitive && it.buttonSize }
                val paired = body.any { choice -> body.any { paired(choice, it) } }
                val hasMessage = body.any(::message)
                val centeredAcknowledgment = title.notice && body.any {
                    it.dismiss && it.key in acknowledgments && abs(it.x - title.x) <= 110 && it.y - title.bottom >= 65
                }
                if (paired || centeredAcknowledgment || hasMessage && (action || title.notice)) listOf(title) + body else null
            }
        if (panels.isNotEmpty()) return panels.flatten().distinct()
        // A compact confirm/cancel group can be a modal without a recognized title. Observe it without acting.
        return center.firstNotNullOfOrNull { button ->
            if (!button.dismiss || center.none { paired(button, it) }) return@firstNotNullOfOrNull null
            val above = center.filter { it.bottom <= button.top && button.y - it.bottom <= 235 }
            (above + button + center.filter { paired(button, it) }).takeIf { above.any(::message) }
        }.orEmpty()
    }

    private fun message(row: Row): Boolean = row.key.length >= 4 && !row.option && !row.dismiss && !row.notice && !row.genericNotice

    private fun paired(a: Row, b: Row): Boolean = a.dismiss && b.option && abs(a.y - b.y) <= 26 &&
        abs(a.x - b.x) in 85..650 && (a.right < b.left || b.right < a.left)
}
