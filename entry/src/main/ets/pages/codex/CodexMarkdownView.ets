import { webview } from '@kit.ArkWeb';
import { MarkdownView } from '../../components/MarkdownView';
import { buildCodexMathDocument } from '../../utils/markdown/CodexMathDocument';
import { APP_DARK_MODE_KEY } from '../../utils/AppTheme';
import { codexMathRenderScript } from './CodexMathRender';

class CodexMathLinkProxy {
  onOpen: (index: number, revision: number) => void = () => {};

  onResize: (height: number, revision: number) => void = () => {};

  resize(height: number, revision: number): void { this.onResize(height, revision); }

  open(index: number, revision: number): void {
    this.onOpen(index, revision);
  }
}

@Component
export struct CodexMarkdownView {
  @Prop @Watch('refreshContent') text: string = '';
  @StorageProp(APP_DARK_MODE_KEY) @Watch('updatePage') private dark: boolean = false;
  onLinkClick: (target: string) => void = (_target: string): void => {};
  @State private mathHtml: string = '';
  @State private mathFailed: boolean = false;
  @State private mathHeight: number = 24;
  private mounted: boolean = false;
  private loadTimer: number = -1;
  private controller: webview.WebviewController = new webview.WebviewController();
  private linkProxy: CodexMathLinkProxy = new CodexMathLinkProxy();
  private linkTargets: string[] = [];
  private pageReady: boolean = false;
  private revision: number = 0;

  aboutToAppear(): void {
    this.linkProxy.onOpen = (index: number, revision: number): void => {
      if (this.pageReady && revision === this.revision && Number.isInteger(index) &&
        index >= 0 && index < this.linkTargets.length) {
        this.onLinkClick(this.linkTargets[index]);
      }
    };
    this.linkProxy.onResize = (height: number, revision: number): void => {
      if (!this.mounted || !this.pageReady || revision !== this.revision || !Number.isFinite(height) || height < 1) { return; }
      this.clearLoadTimer();
      this.mathHeight = Math.ceil(height) + 1;
    };
    this.mounted = true;
    this.refreshContent();
  }

  aboutToDisappear(): void {
    this.mounted = false;
    this.clearLoadTimer();
    this.pageReady = false;
    this.revision++;
  }

  private refreshContent(): void {
    const doc = buildCodexMathDocument(this.text);
    this.linkTargets = doc?.links ?? [];
    this.mathHtml = doc?.html ?? '';
    if (!this.mathHtml) { this.pageReady = false; }
    this.updatePage();
  }

  private clearLoadTimer(): void {
    if (this.loadTimer !== -1) { clearTimeout(this.loadTimer); this.loadTimer = -1; }
  }

  private updatePage(): void {
    const revision = ++this.revision;
    this.clearLoadTimer();
    if (!this.mounted || !this.mathHtml || this.mathFailed) { return; }
    this.loadTimer = setTimeout((): void => {
      if (this.mounted && revision === this.revision) { this.useNativeFallback(); }
    }, 5000);
    if (!this.pageReady) { return; }
    this.controller.runJavaScript(codexMathRenderScript(this.mathHtml, revision, this.dark)).catch((): void => {
      if (this.mounted && revision === this.revision) { this.useNativeFallback(); }
    });
  }

  private useNativeFallback(): void {
    this.clearLoadTimer();
    this.pageReady = false;
    this.mathFailed = true;
  }

  build() {
    if (this.mathHtml && !this.mathFailed) {
      Web({ src: $rawfile('codex_math/index.html'), controller: this.controller })
        .width('100%').height(this.mathHeight).backgroundColor(Color.Transparent)
        .javaScriptAccess(true).blockNetwork(true)
        .javaScriptProxy({ object: this.linkProxy, name: 'codexMathLinks', methodList: ['open', 'resize'], controller: this.controller })
        .onPageEnd((): void => { this.pageReady = true; this.updatePage(); })
        .onErrorReceive((event): void => {
          if (event.request.isMainFrame()) { this.useNativeFallback(); }
        })
    } else {
      MarkdownView({ text: this.text, variant: 'chat_assistant', onLinkClick: this.onLinkClick })
    }
  }
}
