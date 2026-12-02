import Bridge from '@arkui-x.bridge';
class ClipboardData { text: string; constructor(text: string) { this.text = text; } }
class SystemClipboard {
  async setData(data: ClipboardData): Promise<void> {
    let ok = await Bridge.createBridge('ClawMatePlatform').callMethod('setClipboard', data.text) as boolean;
    if (!ok) { throw new Error('Android 剪贴板不可用'); }
  }
}
export class pasteboard {
  static MIMETYPE_TEXT_PLAIN: string = 'text/plain';
  static getSystemPasteboard(): SystemClipboard { return new SystemClipboard(); }
  static createData(mime: string, text: string): ClipboardData { return new ClipboardData(text); }
}
