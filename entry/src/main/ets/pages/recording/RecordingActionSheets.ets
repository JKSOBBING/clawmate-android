import { AppTheme } from '../../utils/AppTheme';

export interface RecordingSpeakerEdit {
  id: string;
  name: string;
  canCompare?: boolean;
}

@Component
export struct RecordingRenameSheet {
  @Prop titleValue: string = '';
  @Prop busy: boolean = false;
  onInput: (value: string) => void = (_value: string): void => {};
  onSave: () => void = (): void => {};
  onClose: () => void = (): void => {};

  private readyToSave(): boolean { return !this.busy && !!this.titleValue.trim(); }

  build() {
    Column({ space: 24 }) {
      Text('重命名').fontSize(24).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#172033')).width('100%')
      TextInput({ text: this.titleValue, placeholder: '录音名称' }).fontSize(19).height(54).maxLength(80)
        .enabled(!this.busy).enterKeyType(EnterKeyType.Done).accessibilityText('录音名称')
        .onChange(this.onInput).onSubmit((): void => { if (this.readyToSave()) { this.onSave(); } })
      Button('完成', { type: ButtonType.Normal }).fontSize(18).height(46).padding({ left: 12, right: 12 })
        .backgroundColor(Color.Transparent).fontColor(AppTheme.text('#5260ED'))
        .enabled(this.readyToSave()).onClick(this.onSave)
    }.padding(26).width('100%')
  }
}

@Component
export struct RecordingSpeakersSheet {
  @Prop entries: RecordingSpeakerEdit[] = [];
  @Prop busy: boolean = false;
  @Prop canCompare: boolean = true;
  @Prop referenceLabel: string = '';
  @Prop status: string = '';
  onNameChange: (index: number, value: string) => void = (_index: number, _value: string): void => {};
  onSaveNames: () => void = (): void => {};
  onFilter: (id: string) => void = (_id: string): void => {};
  onVoiceprint: (id: string) => void = (_id: string): void => {};
  onClearReference: () => void = (): void => {};
  onClose: () => void = (): void => {};

  private mayCompare(entry: RecordingSpeakerEdit): boolean {
    return !this.busy && this.canCompare && entry.canCompare !== false;
  }

  @Builder private SpeakerRow(entry: RecordingSpeakerEdit, index: number) {
    Column({ space: 12 }) {
      TextInput({ text: entry.name, placeholder: '说话人称呼' }).fontSize(18).height(48).maxLength(32)
        .enabled(!this.busy).accessibilityText('说话人称呼')
        .onChange((value: string): void => { this.onNameChange(index, value); })
        .onBlur(this.onSaveNames)
      Row() {
        Button('只看此人的对话', { type: ButtonType.Normal }).fontSize(16).height(42).padding(0)
          .fontColor(AppTheme.text('#5260ED')).backgroundColor(Color.Transparent).enabled(!this.busy)
          .onClick((): void => { this.onFilter(entry.id); this.onClose(); })
        Blank()
        Button(this.referenceLabel ? '比较声纹' : '选作参考', { type: ButtonType.Normal }).fontSize(16).height(42).padding(0)
          .fontColor(AppTheme.text(this.mayCompare(entry) ? '#5260ED' : '#A3A9B4'))
          .backgroundColor(Color.Transparent).enabled(this.mayCompare(entry))
          .onClick((): void => { this.onVoiceprint(entry.id); })
      }.width('100%')
      if (this.canCompare && entry.canCompare === false) {
        Text('独立语音较短，尚未提取可用声纹。').fontSize(15).fontColor(AppTheme.text('#8E8E93')).width('100%')
      }
      Divider().color(AppTheme.border('#EDF0F5'))
    }.width('100%')
  }

  build() {
    Scroll() {
      Column({ space: 20 }) {
        Text('说话人与声纹').fontSize(25).fontWeight(FontWeight.Bold).fontColor(AppTheme.text('#172033')).width('100%')
        Text('修改称呼，或选取另一段清晰声音作比较。').fontSize(16).lineHeight(26)
          .fontColor(AppTheme.text('#737D90')).width('100%')
        if (this.entries.length === 0) {
          Text('暂无已区分的说话人。').fontSize(15).fontColor(AppTheme.text('#737D90')).width('100%')
        }
        ForEach(this.entries, (entry: RecordingSpeakerEdit, index: number): void => {
          this.SpeakerRow(entry, index)
        }, (entry: RecordingSpeakerEdit): string => entry.id)
        if (this.referenceLabel || this.status) {
          Text(this.status || this.referenceLabel).fontSize(16).lineHeight(26).fontColor(AppTheme.text('#737D90')).width('100%')
        }
        if (this.referenceLabel) {
          Button('清除参考声纹', { type: ButtonType.Normal }).fontSize(16).height(42).padding({ left: 12, right: 12 })
            .fontColor(AppTheme.text('#5260ED')).backgroundColor(Color.Transparent)
            .enabled(!this.busy).onClick(this.onClearReference)
        }
      }.padding(26).width('100%').alignItems(HorizontalAlign.Start)
    }.height('100%').width('100%').scrollBar(BarState.Off)
  }
}
