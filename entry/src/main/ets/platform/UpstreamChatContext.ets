import { ChatMessage, ChatSessionRecord } from '../pages/chat/ChatSessionTypes';
import { CloudChatMessage } from '../utils/CloudModelClient';
import { ChatContextBudgetSettings, ChatContextCompressionSplit, messagesWithoutCurrentRequest,
  buildCloudContextMessagesWithCurrentRequest, estimateCloudContextTokens,
  messagesAfterKnownContextSummaryCoverage, messagesAfterExistingContextSummaryCoverage,
  buildCloudContextMessagesAfterExistingSummaryCoverage, nonRetreatingContextSummaryUntilMessageId,
  contextSummaryMessageCountForCoverage, splitChatMessagesForContextCompressionExact,
  shouldCompressCloudContext, buildLocalExtractiveChatSummary,
  shouldAppendContextCompressionNotice } from '../pages/chat/ChatContextBudget';
export type CloudChatContextCompressionAction = 'none' | 'created' | 'reused' | 'updated';

export interface CloudChatContextPreparation {
  messages: CloudChatMessage[];
  usingCompressedContext: boolean;
  summaryUpdated: boolean;
  noticeNeeded: boolean;
  compressionAction: CloudChatContextCompressionAction;
  summary: string;
  summaryUntilMessageId: string;
  summaryMessageCount: number;
  estimatedTokens: number;
  originalEstimatedTokens: number;
  retainedRounds: number;
  currentRequestAtTail: boolean;
  overBudgetAfterCompression: boolean;
}
export class UpstreamChatContext {
  usedLocalFallback: boolean = false;
  private settings: ChatContextBudgetSettings;
  private systemMessage: CloudChatMessage;
  private summarize: (messages: CloudChatMessage[]) => Promise<string>;
  private ensureActive: () => void;
  constructor(settings: ChatContextBudgetSettings, systemMessage: CloudChatMessage,
    summarize: (messages: CloudChatMessage[]) => Promise<string>, ensureActive: () => void) {
    this.settings = settings; this.systemMessage = systemMessage;
    this.summarize = summarize; this.ensureActive = ensureActive;
  }
  private isCurrentRequestAtCloudContextTail(messages: CloudChatMessage[], currentUserMessage: ChatMessage): boolean {
    if (messages.length === 0) {
      return false;
    }
    let tailMessage = messages[messages.length - 1];
    if (tailMessage.role !== 'user' || typeof tailMessage.content !== 'string') {
      return false;
    }
    return tailMessage.content === currentUserMessage.content.trim();
  }

  private compactContextSummarySource(text: string, maxLength: number = 1600): string {
    let compact = text.trim().replace(/\s+/g, ' ');
    if (compact.length <= maxLength) {
      return compact;
    }
    let headLength = Math.floor(maxLength * 0.62);
    let tailLength = maxLength - headLength - 8;
    return compact.substring(0, headLength) + ' ... ' + compact.substring(compact.length - tailLength);
  }

  private roleNameForContextSummary(message: ChatMessage): string {
    if (message.role === 'user') {
      return '用户';
    }
    if (message.role === 'assistant') {
      return '助手';
    }
    if (message.role === 'system') {
      return '系统';
    }
    return '工具结果';
  }

  private formatChatMessagesForContextSummary(messages: ChatMessage[]): string {
    let lines: string[] = [];
    for (let i = 0; i < messages.length; i++) {
      let message = messages[i];
      lines.push('[' + this.roleNameForContextSummary(message) + '] ' +
        this.compactContextSummarySource(message.content));
    }
    let text = lines.join('\n\n');
    if (text.length <= 120000) {
      return text;
    }
    return text.substring(text.length - 120000);
  }

  private olderMessagesAfterSummaryCoverage(split: ChatContextCompressionSplit, untilMessageId: string): ChatMessage[] {
    return messagesAfterKnownContextSummaryCoverage(split.olderMessages, untilMessageId);
  }

  private olderMessagesAfterTailSummaryCoverage(split: ChatContextCompressionSplit, summaryCoverageMessageId: string,
    previousCoverageMessageId: string): ChatMessage[] {
    if (split.olderMessages.length === 0) {
      return [];
    }
    if (summaryCoverageMessageId === previousCoverageMessageId && previousCoverageMessageId.length > 0) {
      // 既有摘要覆盖点位于 tail 之前；tail 内新滑入 older 区的消息都属于本次增量摘要。
      return split.olderMessages;
    }
    return this.olderMessagesAfterSummaryCoverage(split, summaryCoverageMessageId);
  }

  private async requestCloudChatContextSummary(previousSummary: string,
    newOlderMessages: ChatMessage[]): Promise<string> {
    if (previousSummary.trim().length === 0 && newOlderMessages.length === 0) {
      return '';
    }
    let userPrompt = '请压缩下面的聊天历史，输出中文摘要。要求：保留用户目标、已经确认的事实、重要结论、工具结果和待办状态；不要加入新事实；不要输出思考过程。\n\n' +
      '【已有摘要】\n' + (previousSummary.trim().length > 0 ? previousSummary.trim() : '无') +
      '\n\n【新增较早历史】\n' + this.formatChatMessagesForContextSummary(newOlderMessages);
    let messages: CloudChatMessage[] = [
      {
        role: 'system',
        content: '你是会话历史压缩器，只输出可用于后续对话续接的简洁摘要。'
      },
      {
        role: 'user',
        content: userPrompt
      }
    ];
    this.ensureActive();
    let summary = await this.summarize(messages);
    this.ensureActive();
    return summary.trim().slice(0, 16000);
  }

  private async buildCloudChatContextSummaryFromMessages(previousSummary: string,
    newOlderMessages: ChatMessage[]): Promise<string> {
    if (newOlderMessages.length === 0 && previousSummary.trim().length > 0) {
      return previousSummary.trim();
    }
    try {
      let summary = await this.requestCloudChatContextSummary(previousSummary, newOlderMessages);
      if (summary.length > 0) {
        return summary;
      }
    } catch (e) {
      this.ensureActive();

    }
    this.ensureActive();
    this.usedLocalFallback = true;
    return buildLocalExtractiveChatSummary(previousSummary, newOlderMessages);
  }

  private async buildCloudChatContextSummary(activeSession: ChatSessionRecord,
    split: ChatContextCompressionSplit): Promise<string> {
    let previousSummary = activeSession.contextSummary === undefined ? '' : activeSession.contextSummary;
    let previousUntilMessageId = previousSummary.trim().length === 0 ||
      activeSession.contextSummaryUntilMessageId === undefined ? '' : activeSession.contextSummaryUntilMessageId;
    let newOlderMessages = this.olderMessagesAfterSummaryCoverage(split, previousUntilMessageId);
    return this.buildCloudChatContextSummaryFromMessages(previousSummary, newOlderMessages);
  }

  async prepare(activeSession: ChatSessionRecord,
    currentUserMessage: ChatMessage): Promise<CloudChatContextPreparation> {
    let settings = this.settings;
    let dateSystemMessage = this.systemMessage;
    let historyMessages = messagesWithoutCurrentRequest(activeSession.messages, currentUserMessage.id);
    let fullContextMessages = buildCloudContextMessagesWithCurrentRequest(dateSystemMessage, '', historyMessages,
      currentUserMessage);
    let originalEstimatedTokens = estimateCloudContextTokens(fullContextMessages);
    let previousSummary = activeSession.contextSummary === undefined ? '' : activeSession.contextSummary.trim();
    let previousCoverageMessageId = previousSummary.length === 0 ||
      activeSession.contextSummaryUntilMessageId === undefined ? '' : activeSession.contextSummaryUntilMessageId;
    let previousSummaryMessageCount = activeSession.contextSummaryMessageCount === undefined ?
      contextSummaryMessageCountForCoverage(historyMessages, previousCoverageMessageId, 0) :
      activeSession.contextSummaryMessageCount;
    if (previousSummary.length > 0) {
      let reusedMessages = buildCloudContextMessagesAfterExistingSummaryCoverage(dateSystemMessage, previousSummary,
        historyMessages, previousCoverageMessageId, currentUserMessage);
      let reusedEstimatedTokens = estimateCloudContextTokens(reusedMessages);
      if (!shouldCompressCloudContext(reusedMessages, settings)) {
        return {
          messages: reusedMessages,
          usingCompressedContext: true,
          summaryUpdated: false,
          noticeNeeded: false,
          compressionAction: 'reused',
          summary: previousSummary,
          summaryUntilMessageId: previousCoverageMessageId,
          summaryMessageCount: previousSummaryMessageCount,
          estimatedTokens: reusedEstimatedTokens,
          originalEstimatedTokens: originalEstimatedTokens,
          retainedRounds: 0,
          currentRequestAtTail: this.isCurrentRequestAtCloudContextTail(reusedMessages, currentUserMessage),
          overBudgetAfterCompression: false
        };
      }

      let tailMessages = messagesAfterExistingContextSummaryCoverage(historyMessages, previousCoverageMessageId);
      let split = splitChatMessagesForContextCompressionExact(tailMessages, settings.keepRecentTurns);
      let summary = previousSummary;
      let summaryCoverageMessageId = previousCoverageMessageId;
      if (split.olderMessages.length > 0) {
        summary = await this.buildCloudChatContextSummaryFromMessages(previousSummary, split.olderMessages);
        summaryCoverageMessageId = nonRetreatingContextSummaryUntilMessageId(historyMessages,
          previousCoverageMessageId, split.summaryUntilMessageId);
      }
      let compressedMessages = buildCloudContextMessagesWithCurrentRequest(dateSystemMessage, summary,
        split.retainedMessages, currentUserMessage);
      let retainedRounds = split.retainedRoundCount;
      let finalSplit = split;
      while (shouldCompressCloudContext(compressedMessages, settings) && retainedRounds > 0) {
        retainedRounds -= 1;
        finalSplit = splitChatMessagesForContextCompressionExact(tailMessages, retainedRounds);
        let deltaOlderMessages = this.olderMessagesAfterTailSummaryCoverage(finalSplit, summaryCoverageMessageId,
          previousCoverageMessageId);
        if (deltaOlderMessages.length > 0) {
          this.usedLocalFallback = true;
          summary = buildLocalExtractiveChatSummary(summary, deltaOlderMessages);
        }
        summaryCoverageMessageId = nonRetreatingContextSummaryUntilMessageId(historyMessages, summaryCoverageMessageId,
          finalSplit.summaryUntilMessageId);
        compressedMessages = buildCloudContextMessagesWithCurrentRequest(dateSystemMessage, summary,
          finalSplit.retainedMessages, currentUserMessage);
      }
      if (shouldCompressCloudContext(compressedMessages, settings) && retainedRounds === 0 &&
        finalSplit.retainedMessages.length > 0) {
        finalSplit = splitChatMessagesForContextCompressionExact(tailMessages, 0);
        let deltaOlderMessages = this.olderMessagesAfterTailSummaryCoverage(finalSplit, summaryCoverageMessageId,
          previousCoverageMessageId);
        if (deltaOlderMessages.length > 0) {
          this.usedLocalFallback = true;
          summary = buildLocalExtractiveChatSummary(summary, deltaOlderMessages);
        }
        summaryCoverageMessageId = nonRetreatingContextSummaryUntilMessageId(historyMessages, summaryCoverageMessageId,
          finalSplit.summaryUntilMessageId);
        compressedMessages = buildCloudContextMessagesWithCurrentRequest(dateSystemMessage, summary,
          finalSplit.retainedMessages, currentUserMessage);
      }
      let estimatedTokens = estimateCloudContextTokens(compressedMessages);
      let overBudgetAfterCompression = shouldCompressCloudContext(compressedMessages, settings);
      let summaryUpdated = summaryCoverageMessageId !== previousCoverageMessageId || summary !== previousSummary;
      let summaryMessageCount = contextSummaryMessageCountForCoverage(historyMessages, summaryCoverageMessageId,
        previousSummaryMessageCount);
      return {
        messages: compressedMessages,
        usingCompressedContext: true,
        summaryUpdated: summaryUpdated,
        noticeNeeded: false,
        compressionAction: summaryUpdated ? 'updated' : 'reused',
        summary: summary,
        summaryUntilMessageId: summaryCoverageMessageId,
        summaryMessageCount: summaryMessageCount,
        estimatedTokens: estimatedTokens,
        originalEstimatedTokens: originalEstimatedTokens,
        retainedRounds: finalSplit.retainedRoundCount,
        currentRequestAtTail: this.isCurrentRequestAtCloudContextTail(compressedMessages, currentUserMessage),
        overBudgetAfterCompression: overBudgetAfterCompression
      };
    }

    if (!shouldCompressCloudContext(fullContextMessages, settings)) {
      return {
        messages: fullContextMessages,
        usingCompressedContext: false,
        summaryUpdated: false,
        noticeNeeded: false,
        compressionAction: 'none',
        summary: '',
        summaryUntilMessageId: '',
        summaryMessageCount: 0,
        estimatedTokens: originalEstimatedTokens,
        originalEstimatedTokens: originalEstimatedTokens,
        retainedRounds: 0,
        currentRequestAtTail: this.isCurrentRequestAtCloudContextTail(fullContextMessages, currentUserMessage),
        overBudgetAfterCompression: false
      };
    }

    let split = splitChatMessagesForContextCompressionExact(historyMessages, settings.keepRecentTurns);
    let summary = split.olderMessages.length > 0 ? await this.buildCloudChatContextSummary(activeSession, split) :
      previousSummary;
    let compressedMessages = buildCloudContextMessagesWithCurrentRequest(dateSystemMessage, summary,
      split.retainedMessages, currentUserMessage);
    let retainedRounds = split.retainedRoundCount;
    let finalSplit = split;
    let summaryCoverageMessageId = nonRetreatingContextSummaryUntilMessageId(historyMessages,
      previousCoverageMessageId, split.summaryUntilMessageId);
    let compressedHistory = split.olderMessages.length > 0 || summary.length > 0;
    while (shouldCompressCloudContext(compressedMessages, settings) && retainedRounds > 0) {
      retainedRounds -= 1;
      finalSplit = splitChatMessagesForContextCompressionExact(historyMessages, retainedRounds);
      let deltaOlderMessages = this.olderMessagesAfterSummaryCoverage(finalSplit, summaryCoverageMessageId);
      if (deltaOlderMessages.length > 0) {
        // 进一步降轮数时只把新转入较早历史的消息补进摘要，当前请求始终不参与。
        this.usedLocalFallback = true;
          summary = buildLocalExtractiveChatSummary(summary, deltaOlderMessages);
      }
      summaryCoverageMessageId = nonRetreatingContextSummaryUntilMessageId(historyMessages, summaryCoverageMessageId,
        finalSplit.summaryUntilMessageId);
      compressedMessages = buildCloudContextMessagesWithCurrentRequest(dateSystemMessage, summary,
        finalSplit.retainedMessages, currentUserMessage);
      compressedHistory = true;
    }
    if (shouldCompressCloudContext(compressedMessages, settings) && retainedRounds === 0 &&
      finalSplit.retainedMessages.length > 0) {
      finalSplit = splitChatMessagesForContextCompressionExact(historyMessages, 0);
      let deltaOlderMessages = this.olderMessagesAfterSummaryCoverage(finalSplit, summaryCoverageMessageId);
      if (deltaOlderMessages.length > 0) {
        this.usedLocalFallback = true;
          summary = buildLocalExtractiveChatSummary(summary, deltaOlderMessages);
      }
      summaryCoverageMessageId = nonRetreatingContextSummaryUntilMessageId(historyMessages, summaryCoverageMessageId,
        finalSplit.summaryUntilMessageId);
      compressedMessages = buildCloudContextMessagesWithCurrentRequest(dateSystemMessage, summary,
        finalSplit.retainedMessages, currentUserMessage);
      compressedHistory = true;
    }
    let estimatedTokens = estimateCloudContextTokens(compressedMessages);
    let overBudgetAfterCompression = shouldCompressCloudContext(compressedMessages, settings);
    let summaryMessageCount = contextSummaryMessageCountForCoverage(historyMessages, summaryCoverageMessageId,
      finalSplit.olderMessageCount);
    return {
      messages: compressedMessages,
      usingCompressedContext: compressedHistory,
      summaryUpdated: compressedHistory,
      noticeNeeded: shouldAppendContextCompressionNotice(activeSession.messages, compressedHistory),
      compressionAction: compressedHistory ? 'created' : 'none',
      summary: summary,
      summaryUntilMessageId: summaryCoverageMessageId,
      summaryMessageCount: summaryMessageCount,
      estimatedTokens: estimatedTokens,
      originalEstimatedTokens: originalEstimatedTokens,
      retainedRounds: finalSplit.retainedRoundCount,
      currentRequestAtTail: this.isCurrentRequestAtCloudContextTail(compressedMessages, currentUserMessage),
      overBudgetAfterCompression: overBudgetAfterCompression
    };
  }
}
