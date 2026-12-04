package com.clawmate.platform.gui

import com.wangzan101.mika.core.uistate.VisibleTextLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowPopupTest {
    @Test fun youthModeNoticeUsesTheAcknowledgmentRatherThanTheEnableButton() {
        val acknowledgment = row("我知道了", 215, 577, 355, 615)
        val rows = listOf(
            row("首页", 25, 35, 85, 70),
            row("青少年模式", 392, 325, 608, 372),
            row("为了呵护未成年人健康成长，我们推出了青少年模式。", 167, 421, 835, 453),
            acknowledgment,
            row("开启青少年模式", 580, 575, 778, 617),
            row("我的", 816, 940, 913, 975),
        )

        val decision = WorkflowPopup.classify(rows) as WorkflowPopup.Dismiss
        assertEquals("我知道了", decision.label)
        assertEquals(acknowledgment.bounds, decision.bounds)

        val moved = acknowledgment.copy(bounds = listOf(218, 578, 358, 617))
        val next = WorkflowPopup.classify(rows - acknowledgment + moved) as WorkflowPopup.Dismiss
        assertEquals(decision.fingerprint, next.fingerprint)
        assertEquals(moved.bounds, next.bounds)

        val sparse = listOf(rows[1], row("我知道了", 426, 578, 572, 617))
        assertTrue(WorkflowPopup.classify(sparse) is WorkflowPopup.Dismiss)
    }

    @Test fun optOutTextWorksForUpdateAndPromotionInTheSameActivity() {
        val later = row("暂不更新", 220, 610, 365, 635)
        val update = listOf(
            row("发现新版本", 370, 336, 630, 378),
            row("新版本改进了页面体验", 289, 426, 700, 454),
            later,
            row("立即更新", 630, 609, 780, 637),
        )
        val close = row("跳过广告", 431, 646, 571, 681)
        val promotion = listOf(
            row("广告", 404, 306, 596, 346),
            row("本周活动新内容上线", 300, 453, 700, 480),
            close,
        )

        assertEquals(later.bounds, (WorkflowPopup.classify(update) as WorkflowPopup.Dismiss).bounds)
        assertEquals(close.bounds, (WorkflowPopup.classify(promotion) as WorkflowPopup.Dismiss).bounds)
    }

    @Test fun anUnlabeledDismissalOrUnknownConfirmationIsNeverGuessed() {
        val labeledDialogWithoutClose = listOf(
            row("版本更新", 375, 345, 625, 390),
            row("新版本增加了不少功能", 210, 447, 790, 488),
            row("立即更新", 420, 613, 580, 655),
        )
        val unknownDialog = listOf(
            row("是否继续当前操作？", 255, 437, 746, 470),
            row("取消", 244, 560, 372, 601),
            row("确认", 640, 557, 756, 599),
        )

        assertEquals(WorkflowPopup.Wait, WorkflowPopup.classify(labeledDialogWithoutClose))
        assertEquals(WorkflowPopup.Wait, WorkflowPopup.classify(unknownDialog))
        assertEquals(WorkflowPopup.Wait, WorkflowPopup.classify(unknownDialog + row("提示", 440, 320, 560, 360)))
        assertEquals(WorkflowPopup.Wait, WorkflowPopup.classify(emptyList(), separateWindow = true))
    }

    @Test fun ordinaryPageWordsAndOnlyCloseTextAreInsufficientEvidence() {
        val rows = listOf(
            row("青少年模式", 400, 54, 602, 92),
            row("关闭", 830, 100, 900, 130),
            row("保护未成年人权益", 92, 280, 489, 315),
            row("设置", 72, 906, 150, 940),
            row("活动推荐", 78, 526, 217, 575),
        )
        assertEquals(WorkflowPopup.None, WorkflowPopup.classify(rows))
        assertEquals(WorkflowPopup.None, WorkflowPopup.classify(listOf(row("关闭", 450, 560, 550, 595))))
    }

    @Test fun protectedModalsStopEvenWhenTheyContainAnExplicitDismissal() {
        val actions = listOf(
            "请先登录账号后继续", "是否允许应用访问您的定位？", "请填写手机号码", "确认支付这笔订单",
            "删除后不可恢复", "您还有未保存的修改", "请阅读并同意隐私政策", "请输入青少年模式管理密码",
        )
        for (message in actions) {
            val rows = listOf(
                row("温馨提示", 405, 327, 595, 376),
                row(message, 235, 451, 766, 489),
                row("关闭", 427, 617, 573, 653),
            )
            assertEquals(message, WorkflowPopup.NeedsUser, WorkflowPopup.classify(rows))
            assertEquals(message, WorkflowPopup.NeedsUser, WorkflowPopup.classify(rows, separateWindow = true))
        }
    }

    @Test fun dismissalRequiresAUniqueAndUnobstructedTextBox() {
        val close = row("关 闭", 420, 610, 580, 647)
        val rows = listOf(
            row("操作提示", 408, 325, 592, 374),
            row("功能说明可在帮助中心查看", 234, 450, 769, 489),
            close,
        )
        assertTrue(WorkflowPopup.classify(rows) is WorkflowPopup.Dismiss)
        assertEquals(WorkflowPopup.Wait, WorkflowPopup.classify(rows + row("稍后", 683, 612, 755, 646)))
        assertEquals(WorkflowPopup.Wait, WorkflowPopup.classify(rows + row("其他文字", 407, 601, 592, 656)))
        assertEquals(WorkflowPopup.Wait, WorkflowPopup.classify(rows - close + row("关闭", 530, 645, 420, 610)))
    }

    @Test fun separateWindowEvidenceCanSupportAnExplicitCloseButNotConsent() {
        val body = row("有新的展示内容", 55, 65, 770, 128)
        val close = row("关闭", 416, 148, 584, 185)
        assertEquals(WorkflowPopup.None, WorkflowPopup.classify(listOf(body, close)))
        assertTrue(WorkflowPopup.classify(listOf(body, close), separateWindow = true) is WorkflowPopup.Dismiss)
        assertEquals(WorkflowPopup.NeedsUser,
            WorkflowPopup.classify(listOf(body, close.copy(text = "同意")), separateWindow = true))
    }

    private fun row(text: String, left: Int, top: Int, right: Int, bottom: Int) =
        VisibleTextLine(text, listOf(left, top, right, bottom))
}
