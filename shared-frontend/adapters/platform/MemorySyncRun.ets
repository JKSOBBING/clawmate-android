import Bridge from '@arkui-x.bridge';
import { DataManagerFacade } from '../datamanager/DataManagerFacade';
import { DataManagerModelConfig, DataManagerProgressCallback, RefreshSummary } from '../datamanager/DataManagerTypes';
import { DataPipelineModelClient } from '../datamanager/DataPipelineModelClient';
import { CloudModelClient } from '../utils/CloudModelClient';

interface MemorySyncState { ready: boolean; interruptions: number; }

export class MemorySyncRun {
  private bridge = Bridge.createBridge('ClawMatePlatform');
  private client: CloudModelClient = new CloudModelClient();
  private id: string = '';
  private cancelled: boolean = false;
  private version: number = 0;
  private waiting: Promise<void> | null = null;
  private wake: (() => void) | null = null;
  private timer: number = -1;
  private static cloudRun: MemorySyncRun | null = null;

  static revokeCloud(): void { MemorySyncRun.cloudRun?.cancel(); }

  private changed(): void {
    this.version++;
    if (this.timer !== -1) { clearTimeout(this.timer); this.timer = -1; }
    this.wake?.();
    this.waiting = null;
    this.wake = null;
  }

  private waitForChange(): Promise<void> {
    if (this.waiting === null) {
      this.waiting = new Promise<void>((resolve): void => {
        this.wake = resolve;
        // A foreground transition also wakes this immediately. Recover if its bridge event was delayed.
        this.timer = setTimeout((): void => { this.changed(); }, 30000);
      });
    }
    return this.waiting;
  }

  cancel(): void {
    this.cancelled = true;
    this.changed();
    this.client.cancelActiveRequests();
    if (this.id.length > 0) { this.bridge.callMethod('memorySyncFinish', this.id).catch(() => {}); }
  }

  async refresh(filesDir: string, config: DataManagerModelConfig, progress?: DataManagerProgressCallback,
    collectionOnly: boolean = false): Promise<RefreshSummary> {
    const ensure = (): void => {
      if (this.cancelled) { throw new Error('记忆同步已停止，已完成的批次保留'); }
      config.ensureActive?.();
    };
    const checkpoint = async (): Promise<number> => {
      while (true) {
        ensure();
        let version = this.version;
        let raw: string;
        try { raw = await this.bridge.callMethod('memorySyncState', this.id) as string; }
        catch (error) { ensure(); throw error as Error; }
        ensure();
        let state = JSON.parse(raw) as MemorySyncState;
        if (version !== this.version) { continue; }
        if (state.ready) { return state.interruptions; }
        await this.waitForChange();
      }
    };
    ensure();
    if (config.enabled) { MemorySyncRun.cloudRun = this; }
    let registered = false;
    try {
      await this.bridge.registerMethod({ name: 'memorySyncWindowChanged', method: (): boolean => { this.changed(); return true; } });
      registered = true;
      ensure();
      this.id = await this.bridge.callMethod('memorySyncBegin') as string;
      let before = await checkpoint();
      let guarded: DataManagerModelConfig = { enabled: config.enabled, baseUrl: config.baseUrl,
        model: config.model, apiKey: config.apiKey, ensureActive: ensure,
        checkpoint: async (): Promise<void> => { await checkpoint(); } };
      let facade = new DataManagerFacade(filesDir, new DataPipelineModelClient(this.client));
      try {
        return await facade.refresh(guarded, progress, undefined, collectionOnly);
      } catch (error) {
        // Resume from the facade's persisted receipts only if this run lost its background window.
        if (await checkpoint() <= before) { throw error as Error; }
        return await facade.refresh(guarded, progress, undefined, collectionOnly);
      }
    } finally {
      this.changed();
      if (MemorySyncRun.cloudRun === this) { MemorySyncRun.cloudRun = null; }
      try {
        if (this.id.length > 0) { await this.bridge.callMethod('memorySyncFinish', this.id); }
      } finally {
        this.id = '';
        if (registered) { await this.bridge.unRegisterMethod('memorySyncWindowChanged'); }
      }
    }
  }
}
