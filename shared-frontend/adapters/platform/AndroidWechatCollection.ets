import { DataManagerStorage } from '../datamanager/DataManagerStorage';
import { nowIsoLocal } from '../datamanager/DataManagerUtils';
import { WechatAutoSummaryConversation, WechatAutoSummaryMessage, WechatAutoSummaryRequest, WechatAutoSummaryResponse, validateWechatAutoSummaryRequest } from '../utils/wechat/WechatAutoSummaryTypes';
import { WechatAutoSummaryStorage, wechatAutoSummaryDailyEntries, renderWechatAutoSummaryMarkdown } from '../utils/wechat/WechatAutoSummaryStorage';

interface PhoneReceipt { status: string; message: string; }
type RunPhone = (goal: string, checkActive: () => void, trace: (message: string) => void) => Promise<string>;

export class AndroidWechatCollection {
  private token: string = 'wechat-' + Date.now() + '-' + Math.floor(Math.random() * 1000000000);
  private stopped: boolean = false;
  private date: string = nowIsoLocal().slice(0, 10);
  saved: number = 0;

  static lastSummary(filesDir: string): string {
    const storage = new DataManagerStorage();
    return storage.readText(storage.join(filesDir, 'workflows', 'wechat-collection', 'latest-summary.txt'), '');
  }

  private check(): void { if (this.stopped) { throw new Error('微信采集已停止'); } }
  async stop(): Promise<void> {
    this.stopped = true;
  }

  private async collectPhone(request: WechatAutoSummaryRequest, runPhone: RunPhone,
    progress: (message: string) => void): Promise<WechatAutoSummaryResponse> {
    const scope = request.mode === 'target_contact' ? '仅进入会话「' + request.target_contact + '」' :
      '按微信会话列表的顺序读取最近最多 ' + request.max_contacts + ' 个会话';
    const goal = '打开微信，' + scope + '。采集最近 ' + request.days + ' 天的聊天原文和可见时间。' +
      '按需上滑，列表最多翻 ' + (request.max_list_swipes === undefined ? 20 : request.max_list_swipes) + ' 页，每个会话最多翻 ' + request.max_history_swipes + ' 页。' +
      '每次按屏高的 ' + request.history_swipe_ratio + ' 翻页，滑动速度 ' + request.swipe_speed + '，等待 ' + request.wait + ' 秒；连续 ' + request.stable_swipes + ' 次无新消息后停止。' +
      '如未到日期边界，请标明覆盖范围。只输出 JSON，结构为 {"status":"ok","conversations":[{"title":"会话原名",' +
      '"messages":[{"kind":"text","text":"原文或可见时间"}],"coverage_complete":false,"collection_stop_reason":"覆盖范围"}]}。';
    const receipt = JSON.parse(await runPhone(goal, (): void => { this.check(); }, progress)) as PhoneReceipt;
    this.check();
    if (receipt.status !== 'success') {
      throw new Error('手机采集任务未完成核实' + (receipt.message ? '：' + receipt.message : ''));
    }
    const raw = receipt.message.trim().replace(/^```(?:json)?\s*/i, '').replace(/\s*```$/, '');
    const result = JSON.parse(raw) as WechatAutoSummaryResponse;
    if (result.status === 'ok') {
      const conversations = result.conversations || [];
      const limit = request.mode === 'target_contact' ? 1 : request.max_contacts;
      if ((result.days !== undefined && result.days !== request.days) || (result.mode && result.mode !== request.mode) ||
        !Array.isArray(conversations) || !conversations.length || conversations.length > limit || conversations.some((item: WechatAutoSummaryConversation): boolean =>
        !item || typeof item.title !== 'string' || !item.title.trim() || !Array.isArray(item.messages) ||
        item.messages.some((message: WechatAutoSummaryMessage): boolean => !message || typeof message.kind !== 'string' ||
          (message.text !== null && typeof message.text !== 'string')) ||
        (request.mode === 'target_contact' && item.title.trim() !== request.target_contact.trim()))) {
        throw new Error('手机任务返回的会话与本次采集范围不一致');
      }
      // Derive entries from the validated conversations, even if a bridge also supplies free-form logs.
      result.daily_log_entries = [];
    }
    return result;
  }

  async collect(filesDir: string, request: WechatAutoSummaryRequest, runPhone: RunPhone,
    progress: (message: string) => void): Promise<void> {
    this.check();
    const error = validateWechatAutoSummaryRequest(request);
    if (error) { throw new Error(error); }
    const rawStore = new WechatAutoSummaryStorage(filesDir);
    const storage = new DataManagerStorage();
    const save = (response: WechatAutoSummaryResponse): void => {
      // Use our own run ID for file paths. A remote response is untrusted data.
      rawStore.writeRawArtifact(this.token, 'wechat_collect.json', JSON.stringify(response));
      rawStore.writeRawArtifact(this.token, 'wechat_collect.md', renderWechatAutoSummaryMarkdown(response));
      const entries = wechatAutoSummaryDailyEntries(response);
      let count = 0;
      for (let i = 0; i < entries.length; i++) {
        const conversation = response.conversations?.[i];
        const entry = entries[i].trim();
        if (!entry) { continue; }
        const source = conversation?.title?.trim() || entry.split('\n')[0];
        const key = 'contact-' + storage.sha256Text(source);
        const path = storage.join(filesDir, 'workflows', 'daily-log', this.date, 'com.tencent.mm__wechat_auto_summary__' + key + '.md');
        // Interrupted reads keep their raw checkpoint; never replace a previous daily record with a partial one.
        if (response.status === 'ok' || !storage.exists(path)) {
          rawStore.writeDailyLog(key, request.mode, request.days, this.date, [entry]);
        }
        count++;
      }
      this.saved = count;
    };
    const result = await this.collectPhone(request, runPhone, progress);
    this.check();
    if (result.status !== 'ok') { throw new Error(result.message || '微信采集未完成'); }
    save(result);
    if (!this.saved) { throw new Error('本次未取得可入库的微信会话记录'); }
    const lines: string[] = [this.date + ' · ' + this.saved + ' 个会话 · 请求最近 ' + request.days + ' 天'];
    for (const conversation of result.conversations || []) {
      const messages = conversation.messages.filter((m: WechatAutoSummaryMessage): boolean => m.kind !== 'time' && !!m.text);
      const latest = messages[messages.length - 1];
      lines.push(conversation.title + ' · ' + messages.length + ' 条消息' +
        (latest?.text ? '\n最近一条：' + latest.text.slice(0, 140) : '') +
        (conversation.collection_stop_reason ? '\n' + conversation.collection_stop_reason : ''));
    }
    storage.writeTextAtomic(storage.join(filesDir, 'workflows', 'wechat-collection', 'latest-summary.txt'), lines.join('\n\n'));
  }
}
